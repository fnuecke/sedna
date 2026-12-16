package li.cil.sedna.riscv;

import li.cil.ceres.api.Serialized;
import li.cil.sedna.api.Board;
import li.cil.sedna.api.DeviceBus;
import li.cil.sedna.api.Sizes;
import li.cil.sedna.api.device.*;
import li.cil.sedna.api.device.rtc.RealTimeCounter;
import li.cil.sedna.api.devicetree.DeviceNames;
import li.cil.sedna.api.devicetree.DevicePropertyNames;
import li.cil.sedna.api.devicetree.DeviceTree;
import li.cil.sedna.api.memory.MappedMemoryRange;
import li.cil.sedna.api.memory.MemoryAccessException;
import li.cil.sedna.api.memory.MemoryMap;
import li.cil.sedna.api.memory.MemoryRangeAllocationStrategy;
import li.cil.sedna.device.flash.FlashMemoryDevice;
import li.cil.sedna.devicetree.DeviceTreeRegistry;
import li.cil.sedna.devicetree.FlattenedDeviceTree;
import li.cil.sedna.gdbstub.GDBStub;
import li.cil.sedna.memory.SimpleMemoryMap;
import li.cil.sedna.riscv.device.R5CoreLocalInterrupter;
import li.cil.sedna.riscv.device.R5PlatformLevelInterruptController;
import li.cil.sedna.riscv.device.R5SystemController;
import li.cil.sedna.riscv.exception.R5SystemPowerOffException;
import li.cil.sedna.riscv.exception.R5SystemResetException;

import javax.annotation.Nullable;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.security.SecureRandom;
import java.util.Collections;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.CopyOnWriteArrayList;

public final class R5Board implements Board {
    private final transient DeviceBus deviceBus = new MemoryBus();
    private static final long SYSCON_ADDRESS = 0x01000000L;
    private static final long CLINT_ADDRESS = 0x02000000L;
    private static final long PLIC_ADDRESS = 0x0C000000L;

    private static final long FLASH_ADDRESS = 0x1000L; // R5CPU starts executing at 0x1000.
    private static final int FLASH_SIZE = 0x100; // Just needs to fit "jump to firmware".

    // Room left after the device tree blob, since firmware may grow it in place: OpenSBI adds its
    // fixups and, from 1.8 on, 4 KiB of spare space for the kernel by default.
    private static final int DTB_HEADROOM = 64 * 1024;

    // Linux's COMMAND_LINE_SIZE on RISC-V; the kernel would truncate anything longer.
    private static final int MAX_BOOT_ARGUMENTS_LENGTH = 1024;

    // Seeds the guest's random number generator, which otherwise busy-waits for entropy on first use.
    private static final int RNG_SEED_SIZE = 64;
    private static final SecureRandom RNG_SEED_SOURCE = new SecureRandom();

    private final MemoryRangeAllocationStrategy allocationStrategy = new R5MemoryRangeAllocationStrategy();

    private final MemoryMap memoryMap;
    private final RealTimeCounter rtc;
    private final FlashMemoryDevice flash;
    private long firmwareSize;
    private final List<MemoryMappedDevice> devices = new CopyOnWriteArrayList<>();
    private final List<Steppable> steppableDevices = new CopyOnWriteArrayList<>();
    private MemoryMappedDevice standardOutputDevice;
    private GDBStub gdbStub;

    @Serialized
    private final R5CPU cpu;
    @Serialized
    private final R5CoreLocalInterrupter clint;
    @Serialized
    private final R5PlatformLevelInterruptController plic;
    @Serialized
    private final R5SystemController syscon;
    @Serialized
    private String bootargs;
    @Serialized
    private boolean isRunning;
    @Serialized
    private boolean isRestarting;

    public R5Board() {
        memoryMap = new SimpleMemoryMap();
        rtc = cpu = R5CPU.create(memoryMap);

        flash = new FlashMemoryDevice(FLASH_SIZE);
        clint = new R5CoreLocalInterrupter(rtc);
        plic = new R5PlatformLevelInterruptController();
        syscon = new R5SystemController();

        steppableDevices.add(cpu);

        // Wire up interrupts.
        clint.putHart(0, cpu);
        plic.setHart(cpu);

        // Map devices to memory.
        addDevice(SYSCON_ADDRESS, syscon);
        addDevice(CLINT_ADDRESS, clint);
        addDevice(PLIC_ADDRESS, plic);
        addDevice(FLASH_ADDRESS, flash);
    }

    public boolean isRunning() {
        return isRunning && !isRestarting;
    }

    public void setRunning(final boolean value) {
        isRunning = value;
    }

    public boolean isRestarting() {
        return isRestarting;
    }

    public R5CPU getCpu() {
        return cpu;
    }

    public R5SystemController getSystemController() {
        return syscon;
    }

    @Override
    public MemoryMap getMemoryMap() {
        return memoryMap;
    }

    @Override
    public DeviceBus getDeviceBus() {
        return deviceBus;
    }

    @Override
    public InterruptController getInterruptController() {
        return plic;
    }

    @Override
    public int getInterruptCount() {
        return R5PlatformLevelInterruptController.INTERRUPT_COUNT + 1; // Source 0 is reserved.
    }

    public MemoryRangeAllocationStrategy getAllocationStrategy() {
        return allocationStrategy;
    }

    public boolean addDevice(final long address, final MemoryMappedDevice device) {
        if (device.getLength() == 0) {
            return false;
        }

        if (devices.contains(device)) {
            // This prevents adding the same device at different addresses. However, that
            // could be circumvented by using a wrapper device, so we save ourselves the
            // additional bookkeeping needed for this here.
            return false;
        }

        if (!memoryMap.addDevice(address, device)) {
            return false;
        }

        final int index = Collections.binarySearch(devices, device, (o1, o2) -> {
            final MappedMemoryRange range1 = memoryMap.getMemoryRange(o1).orElseThrow(AssertionError::new);
            final MappedMemoryRange range2 = memoryMap.getMemoryRange(o2).orElseThrow(AssertionError::new);
            return Long.compareUnsigned(range1.address(), range2.address());
        });
        assert index < 0;

        devices.add(~index, device);

        if (device instanceof Steppable) {
            steppableDevices.add((Steppable) device);
        }

        cpu.invalidateCaches();

        return true;
    }

    public OptionalLong addDevice(final MemoryMappedDevice device) {
        final OptionalLong address = allocationStrategy.findMemoryRange(device, MemoryRangeAllocationStrategy.getMemoryMapIntersectionProvider(memoryMap));
        if (address.isPresent() && addDevice(address.getAsLong(), device)) {
            return address;
        }

        return OptionalLong.empty();
    }

    public void removeDevice(final MemoryMappedDevice device) {
        memoryMap.removeDevice(device);
        devices.remove(device);

        if (device instanceof Steppable) {
            steppableDevices.remove(device);
        }

        if (standardOutputDevice == device) {
            standardOutputDevice = null;
        }

        cpu.invalidateCaches();
    }

    public long getDefaultProgramStart() {
        return R5MemoryRangeAllocationStrategy.PHYSICAL_MEMORY_FIRST;
    }

    public void setBootArguments(final String value) {
        if (value != null && value.length() > MAX_BOOT_ARGUMENTS_LENGTH) {
            throw new IllegalArgumentException();
        }
        this.bootargs = value;
    }

    public void setFirmwareSize(final long value) {
        if (value < 0) {
            throw new IllegalArgumentException();
        }
        this.firmwareSize = value;
    }

    public void setStandardOutputDevice(@Nullable final MemoryMappedDevice device) {
        if (device != null && !devices.contains(device)) {
            throw new IllegalArgumentException();
        }
        standardOutputDevice = device;
    }

    public void enableGDB(final int port, final boolean waitForGdb) {
        GDBStub gdbStub;
        try {
            gdbStub = GDBStub.createDefault(cpu.getDebugInterface(), port);
            if (waitForGdb) {
                gdbStub.waitForAttach();
            }
        } catch (final IOException e) {
            e.printStackTrace();
            gdbStub = null;
        }
        this.gdbStub = gdbStub;
    }

    @Override
    public void step(final int cycles) {
        if (!isRunning()) {
            return;
        }

        if (gdbStub != null) {
            gdbStub.poll();
            if (gdbStub.isHalted()) {
                return;
            }
        }

        try {
            for (final Steppable device : steppableDevices) {
                device.step(cycles);
            }
        } catch (final R5SystemResetException e) {
            reset();
            isRestarting = true;
        } catch (final R5SystemPowerOffException e) {
            reset();
            isRunning = false;
        }
    }

    @Override
    public void reset() {
        cpu.reset();

        for (final MemoryMappedDevice device : devices) {
            if (device instanceof Resettable) {
                ((Resettable) device).reset();
            }
        }
    }

    public void initialize() throws IllegalStateException, MemoryAccessException {
        initialize(getDefaultProgramStart());
    }

    public void initialize(final long programStart) throws IllegalStateException, MemoryAccessException {
        isRestarting = false;

        final FlattenedDeviceTree fdt = buildDeviceTree(programStart).flatten();
        final byte[] dtb = fdt.toDTB();

        OptionalLong fdtAddress = OptionalLong.empty();
        for (final MemoryMappedDevice device : devices) {
            if (device instanceof PhysicalMemory) {
                if (device.getLength() >= dtb.length + DTB_HEADROOM) {
                    final MappedMemoryRange memoryRange = memoryMap.getMemoryRange(device).orElseThrow(AssertionError::new);

                    // Page aligned, because some guests (NetBSD) reserve the blob in whole pages from its
                    // start and would otherwise hand out the page holding its tail.
                    final long address = (memoryRange.start + memoryRange.size() - dtb.length - DTB_HEADROOM) & ~R5.PAGE_ADDRESS_MASK;
                    if (Long.compareUnsigned(address, memoryRange.start) < 0) {
                        continue;
                    }

                    if (fdtAddress.isEmpty() || Long.compareUnsigned(address, fdtAddress.getAsLong()) > 0) {
                        fdtAddress = OptionalLong.of(address);
                    }
                }
            }
        }

        if (fdtAddress.isEmpty()) {
            throw new IllegalStateException("No memory device present that can fit device tree.");
        }

        for (int i = 0; i < dtb.length; i++) {
            memoryMap.store(fdtAddress.getAsLong() + i, dtb[i], Sizes.SIZE_8_LOG2);
        }

        final ByteBuffer data = flash.getData();
        data.clear();

        final int auipc = 0b0010111;
        final int ld = 0b011_00000_0000011;
        final int jalr = 0b1100111;

        final int rd_t0 = 5 << 7;
        final int rd_a1 = 11 << 7;
        final int rs1_t0 = 5 << 15;

        final int imm_fdtAddressOffset = 0x10 << 20;
        final int imm_programStartOffset = 0x18 << 20;

        // 0x0000  auipc t0, 0 ; x5 = pc
        data.putInt(auipc | rd_t0);

        // 0x0004  ld a1, 16(t0) ; a1 = *(t0 + 0x10) = fdtAddress
        data.putInt(ld | rd_a1 | rs1_t0 | imm_fdtAddressOffset);

        // 0x0008  ld t0, 24(t0) ; t0 = *(t0 + 0x18) = programStart
        data.putInt(ld | rd_t0 | rs1_t0 | imm_programStartOffset);

        // 0x000C  jalr t0 ; jump to firmware
        data.putInt(jalr | rs1_t0);

        // 0x0010  fdtAddress
        data.putLong(fdtAddress.getAsLong());
        // 0x0018  programStart
        data.putLong(programStart);
    }

    private DeviceTree buildDeviceTree(final long programStart) {
        final DeviceTree root = DeviceTreeRegistry.create(memoryMap);
        root
                .addProp(DevicePropertyNames.NUM_ADDRESS_CELLS, 2)
                .addProp(DevicePropertyNames.NUM_SIZE_CELLS, 2)
                .addProp(DevicePropertyNames.COMPATIBLE, "riscv-sedna", "riscv-virtio")
                .addProp(DevicePropertyNames.MODEL, "riscv-virtio,sedna");

        root.putChild(DeviceNames.CPUS, cpus -> cpus
                .addProp(DevicePropertyNames.NUM_ADDRESS_CELLS, 1)
                .addProp(DevicePropertyNames.NUM_SIZE_CELLS, 0)
                .addProp(DevicePropertyNames.TIMEBASE_FREQUENCY, rtc.getFrequency())

                .putChild("cpu-map", cpuMap -> cpuMap
                        .putChild("cluster0", cluster -> cluster
                                .addProp("core0", root.getPHandle(cpu))))

                .putChild(DeviceNames.CPU, 0, cpuNode -> cpuNode
                        .addProp(DevicePropertyNames.DEVICE_TYPE, DeviceNames.CPU)
                        .addProp(DevicePropertyNames.REG, 0)
                        .addProp(DevicePropertyNames.STATUS, "okay")
                        .addProp(DevicePropertyNames.COMPATIBLE, "riscv")
                        .addProp("riscv,isa", getISAString(cpu))

                        .addProp(DevicePropertyNames.MMU_TYPE, "riscv,sv48")
                        .addProp(DevicePropertyNames.CLOCK_FREQUENCY, cpu.getFrequency())

                        .putChild(DeviceNames.INTERRUPT_CONTROLLER, ic -> ic
                                .addProp(DevicePropertyNames.NUM_INTERRUPT_CELLS, 1)
                                .addProp(DevicePropertyNames.INTERRUPT_CONTROLLER)
                                .addProp(DevicePropertyNames.COMPATIBLE, "riscv,cpu-intc")
                                .addProp(DevicePropertyNames.PHANDLE, ic.getPHandle(cpu)))));

        root.putChild("soc", soc -> soc
                .addProp(DevicePropertyNames.NUM_ADDRESS_CELLS, 2)
                .addProp(DevicePropertyNames.NUM_SIZE_CELLS, 2)
                .addProp(DevicePropertyNames.COMPATIBLE, "simple-bus")
                .addProp(DevicePropertyNames.RANGES));

        for (final MemoryMappedDevice device : devices) {
            final DeviceTree node = DeviceTreeRegistry.visit(root, memoryMap, device);
            if (node != null && device == standardOutputDevice) {
                root.putChild("chosen", chosen -> chosen
                        .addProp("stdout-path", node.getPath()));
            }
        }

        if (bootargs != null) {
            root.putChild("chosen", chosen -> chosen
                    .addProp("bootargs", bootargs));
        }

        root.putChild("chosen", chosen -> chosen
                .addProp("rng-seed", RNG_SEED_SOURCE.longs(RNG_SEED_SIZE / Long.BYTES).boxed().toArray()));

        if (firmwareSize > 0) {
            root.putChild("reserved-memory", reserved -> reserved
                    .addProp(DevicePropertyNames.NUM_ADDRESS_CELLS, 2)
                    .addProp(DevicePropertyNames.NUM_SIZE_CELLS, 2)
                    .addProp(DevicePropertyNames.RANGES)
                    .putChild("firmware", programStart, firmware -> firmware
                            .addProp(DevicePropertyNames.REG, programStart, firmwareSize)));
        }

        return root;
    }

    private static String getISAString(final R5CPU cpu) {
        final StringBuilder isa = new StringBuilder("rv64");
        for (final char i : R5.CANONICAL_ISA_ORDER.toCharArray()) {
            if ((cpu.getISA() & (1L << (Character.toLowerCase(i) - 'a'))) != 0) {
                isa.append(Character.toLowerCase(i));
            }
        }
        return isa.toString();
    }

    private final class MemoryBus implements DeviceBus {
        @Override
        public MemoryMap getMemoryMap() {
            return R5Board.this.getMemoryMap();
        }

        @Override
        public MemoryRangeAllocationStrategy getAllocationStrategy() {
            return R5Board.this.getAllocationStrategy();
        }

        @Override
        public boolean addDevice(final long address, final MemoryMappedDevice device) {
            return R5Board.this.addDevice(address, device);
        }

        @Override
        public OptionalLong addDevice(final MemoryMappedDevice device) {
            return R5Board.this.addDevice(device);
        }

        @Override
        public void removeDevice(final MemoryMappedDevice device) {
            R5Board.this.removeDevice(device);
        }
    }
}
