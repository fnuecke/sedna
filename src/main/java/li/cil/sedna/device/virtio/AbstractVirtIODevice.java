package li.cil.sedna.device.virtio;

import li.cil.ceres.api.Serialized;
import li.cil.sedna.api.Interrupt;
import li.cil.sedna.api.Sizes;
import li.cil.sedna.api.device.InterruptSource;
import li.cil.sedna.api.device.MemoryMappedDevice;
import li.cil.sedna.api.device.Resettable;
import li.cil.sedna.api.memory.MemoryAccessException;
import li.cil.sedna.api.memory.MemoryMap;
import li.cil.sedna.utils.FixedSizeByteBuffer;

import javax.annotation.Nullable;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;

import static java.util.Collections.singletonList;

/**
 * Base class for VirtIO devices taking care of common functionality.
 * <p>
 * For setting up the configuration space of a device, consider using these utility functions:
 * <ul>
 *     <li>{@link #setConfigValue(int, byte)}</li>
 *     <li>{@link #setConfigValue(int, short)}</li>
 *     <li>{@link #setConfigValue(int, int)}</li>
 * </ul>
 * <p>
 * For config fields which act as triggers, {@link #loadConfig(int, int)} and {@link #storeConfig(int, long, int)}
 * may be overridden to intercept such writes and respond to them accordingly.
 * <p>
 * This class abstracts the underlying virtqueue system and provides an iterator that virtually
 * concatenates all descriptors provided by the driver, the {@link VirtqueueIterator}. It can
 * be used to easily read from and write to the virtqueue as well as advance it. Use {@link #getQueueIterator(int)}
 * to obtain the iterator for a virtqueue.
 * <p>
 * Queue notifications are forwarded to {@link #handleQueueNotification(int)}, except for virtqueues
 * where this has been explicitly disabled by calling {@link #setQueueNotifications(int, boolean)}.
 * <p>
 * Specification: https://docs.oasis-open.org/virtio/virtio/v1.1/csprd01/virtio-v1.1-csprd01.html
 */
@Serialized
public abstract class AbstractVirtIODevice implements MemoryMappedDevice, InterruptSource, Resettable {
    protected static final int VIRTIO_VENDOR_ID_GENERIC = 0xFFFF;

    protected static final long VIRTIO_F_RING_INDIRECT_DESC = (1L << 28); // Support for VIRTQ_DESC_F_INDIRECT.
    protected static final long VIRTIO_F_RING_EVENT_IDX = (1L << 29); // Enables 'used_event', 'avail_event'.
    protected static final long VIRTIO_F_VERSION_1 = (1L << 32); // Compliance with v1.1 spec.
    protected static final long VIRTIO_F_ACCESS_PLATFORM = (1L << 33); // Behind IOMMU.
    protected static final long VIRTIO_F_RING_PACKED = (1L << 34); // Support for packed layout.
    protected static final long VIRTIO_F_IN_ORDER = (1L << 35); // Queues are used in order.
    protected static final long VIRTIO_F_ORDER_PLATFORM = (1L << 36); // Need barriers.
    protected static final long VIRTIO_F_SR_IOV = (1L << 37); // Single root I/O virtualization.
    protected static final long VIRTIO_F_NOTIFICATION_DATA = (1L << 38); // Extra info in queue notifications.

    protected static final int VIRTIO_STATUS_ACKNOWLEDGE = 1;
    protected static final int VIRTIO_STATUS_DRIVER = 2;
    protected static final int VIRTIO_STATUS_DRIVER_OK = 4;
    protected static final int VIRTIO_STATUS_FEATURES_OK = 8;
    protected static final int VIRTIO_STATUS_DEVICE_NEEDS_RESET = 64;
    protected static final int VIRTIO_STATUS_FAILED = 128;

    private static final int VIRTIO_IRQ_USED_BUFFER_MASK = 0b01;
    private static final int VIRTIO_IRQ_CONFIGURATION_CHANGE_MASK = 0b10;

    private static final int VIRTIO_MAGIC = 0x74726976; // "virt"
    private static final int VIRTIO_VERSION = 0x2;

    private static final int VIRTIO_MMIO_MAGIC = 0x000; // R
    private static final int VIRTIO_MMIO_VERSION = 0x004; // R
    private static final int VIRTIO_MMIO_DEVICE_ID = 0x008; // R
    private static final int VIRTIO_MMIO_VENDOR_ID = 0x00C; // R
    private static final int VIRTIO_MMIO_DEVICE_FEATURES = 0x010; // R
    private static final int VIRTIO_MMIO_DEVICE_FEATURES_SEL = 0x014; // W
    private static final int VIRTIO_MMIO_DRIVER_FEATURES = 0x020; // W
    private static final int VIRTIO_MMIO_DRIVER_FEATURES_SEL = 0x024; // W
    private static final int VIRTIO_MMIO_QUEUE_SEL = 0x030; // W
    private static final int VIRTIO_MMIO_QUEUE_SIZE_MAX = 0x034; // R
    private static final int VIRTIO_MMIO_QUEUE_NUM = 0x038; // W
    private static final int VIRTIO_MMIO_QUEUE_READY = 0x044; // RW
    private static final int VIRTIO_MMIO_QUEUE_NOTIFY = 0x050; // W
    private static final int VIRTIO_MMIO_INTERRUPT_STATUS = 0x060; // R
    private static final int VIRTIO_MMIO_INTERRUPT_ACK = 0x064; // W
    private static final int VIRTIO_MMIO_STATUS = 0x070; // RW
    private static final int VIRTIO_MMIO_QUEUE_DESC_LOW = 0x080; // W
    private static final int VIRTIO_MMIO_QUEUE_DESC_HIGH = 0x084; // W
    private static final int VIRTIO_MMIO_QUEUE_DRIVER_LOW = 0x090; // W
    private static final int VIRTIO_MMIO_QUEUE_DRIVER_HIGH = 0x094; // W
    private static final int VIRTIO_MMIO_QUEUE_DEVICE_LOW = 0x0A0; // W
    private static final int VIRTIO_MMIO_QUEUE_DEVICE_HIGH = 0x0A4; // W
    private static final int VIRTIO_MMIO_SHM_LEN_LOW = 0x0B0; // R
    private static final int VIRTIO_MMIO_SHM_LEN_HIGH = 0x0B4; // R
    private static final int VIRTIO_MMIO_CONFIG_GENERATION = 0x0FC; // R
    private static final int VIRTIO_MMIO_CONFIG = 0x100; // RW

    private final transient MemoryMap memoryMap;
    private final transient VirtIODeviceSpec spec;
    private final transient Interrupt interrupt = new Interrupt();
    private final transient VirtqueueContext queueContext = new QueueContext();
    private final FixedSizeByteBuffer configuration;
    private final SplitVirtqueue[] queues;

    private int status = 0;
    private int interruptStatus = 0;
    private int deviceFeaturesSel;
    private long driverFeatures;
    private int driverFeaturesSel;
    private int queueSel;
    private int configGeneration;

    protected AbstractVirtIODevice(final MemoryMap memoryMap, final VirtIODeviceSpec spec) {
        this.memoryMap = memoryMap;
        this.spec = spec;
        this.configuration = new FixedSizeByteBuffer(spec.configSpaceSizeInBytes, ByteOrder.LITTLE_ENDIAN);
        queues = new SplitVirtqueue[spec.virtQueueCount];
        for (int i = 0; i < queues.length; i++) {
            queues[i] = new SplitVirtqueue(memoryMap, queueContext);
            queues[i].maxSize = spec.virtQueueSizeMax;
            queues[i].num = spec.virtQueueSizeMax;
        }
    }

    public Interrupt getInterrupt() {
        return interrupt;
    }

    // ------------------------------------------------------------- //
    // Configuration

    /**
     * This is called upon construction of an instance to request initialization of the config space.
     * <p>
     * The provided buffer will have the length specified in the {@link VirtIODeviceSpec} used when
     * constructing this instance.
     * <p>
     * Future changes to the config space must be signalled by calling {@link #notifyConfigChanged()}.
     * <p>
     * Use {@link #getConfiguration()} to access the raw config space, or use the utility methods to
     * initialize configuration values.
     *
     * @see #getConfiguration()
     */
    protected void initializeConfig() {
    }

    /**
     * Get the buffer storing device configuration.
     *
     * @return the buffer with device configuration.
     */
    protected final ByteBuffer getConfiguration() {
        return configuration.buffer();
    }

    /**
     * Sets an 8 bit value in the config space at the specified offset to the specified value.
     * <p>
     * This will automatically call {@link #notifyConfigChanged()}.
     *
     * @param offset the offset into the config space to write at.
     * @param value  the value to write.
     */
    protected final void setConfigValue(final int offset, final byte value) {
        getConfiguration().put(offset, value);
        notifyConfigChanged();
    }

    /**
     * Sets a 16 bit value in the config space at the specified offset to the specified value.
     * <p>
     * This will automatically call {@link #notifyConfigChanged()}.
     *
     * @param offset the offset into the config space to write at.
     * @param value  the value to write.
     */
    protected final void setConfigValue(final int offset, final short value) {
        getConfiguration().putShort(offset, value);
        notifyConfigChanged();
    }

    /**
     * Sets a 32 bit value in the config space at the specified offset to the specified value.
     * <p>
     * This will automatically call {@link #notifyConfigChanged()}.
     *
     * @param offset the offset into the config space to write at.
     * @param value  the value to write.
     */
    protected final void setConfigValue(final int offset, final int value) {
        getConfiguration().putInt(offset, value);
        notifyConfigChanged();
    }

    /**
     * Sets a list byte values in the config space at the specified offset to the specified value.
     * <p>
     * This will automatically call {@link #notifyConfigChanged()}.
     *
     * @param offset the offset into the config space to write at.
     * @param value  the value to write.
     */
    protected final void setConfigValue(final int offset, final byte[] value) {
        for (int i = 0; i < value.length; i++) {
            getConfiguration().put(offset + i, value[i]);
        }
        notifyConfigChanged();
    }

    /**
     * Reads a value from the config space of this device.
     * <p>
     * Override this for computed/dynamic config space values.
     *
     * @param offset   the offset into the config space the load happens at.
     * @param sizeLog2 the width of the value to read in bytes, log2. See {@link Sizes}.
     * @return the value in the config space at the specified offset.
     * @see Sizes
     */
    protected int loadConfig(final int offset, final int sizeLog2) {
        switch (sizeLog2) {
            case Sizes.SIZE_8_LOG2 -> {
                if (offset >= 0 && offset < configuration.capacity()) {
                    return getConfiguration().get(offset);
                }
            }
            case Sizes.SIZE_16_LOG2 -> {
                if (offset >= 0 && offset < configuration.capacity() - 1) {
                    return getConfiguration().getShort(offset);
                }
            }
            case Sizes.SIZE_32_LOG2 -> {
                if (offset >= 0 && offset < configuration.capacity() - 3) {
                    return getConfiguration().getInt(offset);
                }
            }
        }
        return 0;
    }

    /**
     * Writes a value to the config space of this device.
     * <p>
     * Override this for config space fields that should act as triggers.
     *
     * @param offset   the offset into the config space the load happens at.
     * @param value    the value to write to the config space.
     * @param sizeLog2 the width of the value to write in bytes, log2. See {@link Sizes}.
     * @see Sizes
     */
    protected void storeConfig(final int offset, final long value, final int sizeLog2) {
        switch (sizeLog2) {
            case Sizes.SIZE_8_LOG2 -> {
                if (offset >= 0 && offset < configuration.capacity()) {
                    getConfiguration().put(offset, (byte) value);
                }
            }
            case Sizes.SIZE_16_LOG2 -> {
                if (offset >= 0 && offset < configuration.capacity() - 1) {
                    getConfiguration().putShort(offset, (short) value);
                }
            }
            case Sizes.SIZE_32_LOG2 -> {
                if (offset >= 0 && offset < configuration.capacity() - 3) {
                    getConfiguration().putInt(offset, (int) value);
                }
            }
            case Sizes.SIZE_64_LOG2 -> {
                if (offset >= 0 && offset < configuration.capacity() - 7) {
                    getConfiguration().putLong(offset, value);
                }
            }
        }
    }

    // ------------------------------------------------------------- //
    // Initialization hooks

    /**
     * Called when the device has been acknowledged by an OS.
     * <p>
     * <b>This is may be called from a worker thread</b>.
     */
    protected void handleDeviceAcknowledged() {
    }

    /**
     * Called when the device has been notified that the OS has a driver for it.
     * <p>
     * <b>This is may be called from a worker thread</b>.
     */
    protected void handleDeviceDriverPresent() {
    }

    /**
     * Called after feature set has been successfully negotiated with the driver.
     * <p>
     * <b>This is may be called from a worker thread</b>.
     */
    protected void handleFeaturesNegotiated() {
    }

    /**
     * Called when device setup has been completed and the driver assumes the device is ready to be used.
     * <p>
     * <b>This is may be called from a worker thread</b>.
     */
    protected void handleDeviceSetupComplete() {
    }

    /**
     * Called when device setup has failed for some reason.
     * <p>
     * <b>This is may be called from a worker thread</b>.
     */
    protected void handleDeviceSetupFailed() {
    }

    /**
     * Allows verification of feature set negotiated by the driver
     * <p>
     * Returning false here allows denying the feature configuration, marking the device as unusable.
     *
     * @param features the features to verify.
     * @return {@code true} if the feature set is valid; {@code false} otherwise.
     */
    protected boolean isFeatureSubsetSupported(final long features) {
        // 6.2: may fail if VIRTIO_F_VERSION_1 is not accepted. So we do.
        if ((features & VIRTIO_F_VERSION_1) == 0) {
            return false;
        }

        // Only the split virtqueue layout is implemented, so a driver asking for packed rings gets
        // the feature set refused.
        if ((features & VIRTIO_F_RING_PACKED) != 0) {
            return false;
        }

        return true;
    }

    // ------------------------------------------------------------- //
    // State and virtqueue access

    /**
     * Get the mask defining the current status of the device.
     * <p>
     * Check for specific status bits using these constants:
     * <ul>
     *     <li>{@link #VIRTIO_STATUS_ACKNOWLEDGE}</li>
     *     <li>{@link #VIRTIO_STATUS_DRIVER}</li>
     *     <li>{@link #VIRTIO_STATUS_DRIVER_OK}</li>
     *     <li>{@link #VIRTIO_STATUS_FEATURES_OK}</li>
     *     <li>{@link #VIRTIO_STATUS_DEVICE_NEEDS_RESET}</li>
     *     <li>{@link #VIRTIO_STATUS_FAILED}</li>
     * </ul>
     * <p>
     * Devices in a failed state should perform any more operations on their virtqueues
     * and internal state.
     *
     * @return the current status mask of the device.
     */
    protected final int getStatus() {
        return status;
    }

    /**
     * Gets the set of features negotiated with a driver.
     * <p>
     * This is only valid once {@link #handleFeaturesNegotiated()} is called and until the next reset.
     *
     * @return the currently negotiated feature set.
     */
    protected final long getNegotiatedFeatures() {
        return spec.features & driverFeatures;
    }

    /**
     * Whether a config change was signaled that the driver has not acknowledged yet.
     */
    protected final boolean isConfigChangePending() {
        return (interruptStatus & VIRTIO_IRQ_CONFIGURATION_CHANGE_MASK) != 0;
    }

    /**
     * Call this to signal that the config space of the device has changed.
     */
    protected final void notifyConfigChanged() {
        if ((status & VIRTIO_STATUS_ACKNOWLEDGE) == 0) {
            return; // Don't trigger updates when in reset state.
        }

        // 4.2.2.1: Change config generation when config changed.
        configGeneration++;
        interruptStatus |= VIRTIO_IRQ_CONFIGURATION_CHANGE_MASK;
        updateInterrupts();
    }

    /**
     * Call this to signal that the device has entered an error state and needs a reset.
     */
    public final void error() {
        status |= VIRTIO_STATUS_DEVICE_NEEDS_RESET;

        // 2.1.2: After setting DEVICE_NEEDS_RESET must send config change notification.
        notifyConfigChanged();
    }

    // ------------------------------------------------------------- //
    // Virtqueues

    /**
     * Returns an iterator that allows iteration over the virtqueue at the specified index.
     * <p>
     * Use this to read from and write to virtqueues and consume descriptor chains in them.
     * <p>
     * The {@code queueIndex} in an index into the list of virtqueues allocated based on the number
     * of virtqueues requested in the device's {@link VirtIODeviceSpec}.
     * <p>
     * This may return {@code null} in case the device has been reset and not
     * yet reach {@code FEATURES_OK} state, signalled by {@link #handleFeaturesNegotiated()}
     * being called.
     *
     * @param queueIndex the index of the virtqueue to get.
     * @return the virtqueue at the specified index.
     */
    @Nullable
    protected final VirtqueueIterator getQueueIterator(final int queueIndex) {
        if ((status & VIRTIO_STATUS_FEATURES_OK) == 0) {
            return null;
        }
        return queues[queueIndex];
    }

    /**
     * Called when descriptors in the queue with the specified index become available.
     * <p>
     * The {@code queueIndex} in an index into the list of virtqueues allocated based on the number
     * of virtqueues requested in the device's {@link VirtIODeviceSpec}.
     * <p>
     * Read data from or write data to the queue using a {@link VirtqueueIterator}. Notification
     * handlers may opt to not process available descriptors immediately and process the queue at
     * a later point.
     * <p>
     * It is inadvisable to rely on this method getting called. It is up to the driver whether this
     * notification is sent or not. In particular, it is inadvisable to rely on this method getting
     * called <em>again</em> for this queue unless a {@link DescriptorChain} obtained from the queue's
     * {@link VirtqueueIterator} was marked as used by calling {@link DescriptorChain#use()}. The
     * driver may not send additional notifications if the queue is full, for example.
     * <p>
     * <b>This is may be called from a worker thread</b>.
     *
     * @param queueIndex the index of the queue for which a notification was received.
     * @throws VirtIODeviceException when the device enters an error state.
     * @throws MemoryAccessException when an exception is thrown while accessing physical memory.
     * @see #getQueueIterator(int)
     */
    protected void handleQueueNotification(final int queueIndex) throws VirtIODeviceException, MemoryAccessException {
    }

    /**
     * May be used to enable or disable queue notifications via {@link #handleQueueNotification(int)}.
     * <p>
     * Use this to disable notifications when they would always be ignored e.g. because this data will
     * be processed at some other time.
     * <p>
     * Since queues may be recreated after a device reset due to changes in the negotiated feature
     * set, it is recommended to call this method from {@link #handleFeaturesNegotiated()}.
     *
     * @param queueIndex the index of the queue to disable notifications for.
     * @param enabled    {@code true} to enable notifications; {@code false} otherwise.
     */
    protected final void setQueueNotifications(final int queueIndex, final boolean enabled) {
        if ((status & VIRTIO_STATUS_FEATURES_OK) == 0) {
            return;
        }
        queues[queueIndex].dispatchQueueNotifications = enabled;
    }

    /**
     * Ensures that either the passed {@code chain} is a valid read-only descriptor chain and
     * returns it, or tries to fetch the next read-only descriptor chain from the queue with
     * the specified index.
     * <p>
     * If the passed descriptor chain has no more readable bytes {@link DescriptorChain#use()}
     * will be called on the chain before trying to obtain the next read-only descriptor chain
     * from the queue with the specified index.
     * <p>
     * Use this when the specified queue is required to only contain read-only descriptor chains.
     * This method will throw a {@link VirtIODeviceException} if a descriptor chain with write-
     * only descriptors is encountered in the queue with the specified index.
     *
     * @param queueIndex the index to try to obtain a read-only descriptor chain from if the
     *                   passed descriptor chain has no readable bytes remaining.
     * @param chain      the descriptor chain to validate.
     * @return a read-only descriptor chain with readable bytes; {@code null} if none is available.
     * @throws VirtIODeviceException when the device enters an error state.
     * @throws MemoryAccessException when an exception is thrown while accessing physical memory.
     */
    @Nullable
    protected final DescriptorChain validateReadOnlyDescriptorChain(final int queueIndex, @Nullable final DescriptorChain chain) throws VirtIODeviceException, MemoryAccessException {
        if (chain != null) {
            if (chain.readableBytes() > 0) {
                return chain;
            } else {
                chain.use();
            }
        }

        final VirtqueueIterator queue = getQueueIterator(queueIndex);
        if (queue == null) {
            return null;
        }

        while (queue.hasNext()) {
            final DescriptorChain newChain = queue.next();

            if (newChain.writableBytes() > 0) {
                error();
                return null;
            }

            if (newChain.readableBytes() > 0) {
                return newChain;
            }

            newChain.use();
        }

        return null;
    }

    /**
     * Ensures that either the passed {@code chain} is a valid write-only descriptor chain and
     * returns it, or tries to fetch the next write-only descriptor chain from the queue with
     * the specified index.
     * <p>
     * If the passed descriptor chain has no more writable bytes {@link DescriptorChain#use()}
     * will be called on the chain before trying to obtain the next write-only descriptor chain
     * from the queue with the specified index.
     * <p>
     * Use this when the specified queue is required to only contain write-only descriptor chains.
     * This method will throw a {@link VirtIODeviceException} if a descriptor chain with read-
     * only descriptors is encountered in the queue with the specified index.
     *
     * @param queueIndex the index to try to obtain a write-only descriptor chain from if the
     *                   passed descriptor chain has no writable bytes remaining.
     * @param chain      the descriptor chain to validate.
     * @return a write-only descriptor chain with writable bytes; {@code null} if none is available.
     * @throws VirtIODeviceException when the device enters an error state.
     * @throws MemoryAccessException when an exception is thrown while accessing physical memory.
     */
    @Nullable
    protected final DescriptorChain validateWriteOnlyDescriptorChain(final int queueIndex, @Nullable final DescriptorChain chain) throws VirtIODeviceException, MemoryAccessException {
        if (chain != null) {
            if (chain.writableBytes() > 0) {
                return chain;
            } else {
                chain.use();
            }
        }

        final VirtqueueIterator queue = getQueueIterator(queueIndex);
        if (queue == null) {
            return null;
        }

        while (queue.hasNext()) {
            final DescriptorChain newChain = queue.next();

            if (newChain.readableBytes() > 0) {
                error();
                throw new VirtIODeviceException();
            }

            if (newChain.writableBytes() > 0) {
                return newChain;
            }

            newChain.use();
        }

        return null;
    }

    // ------------------------------------------------------------- //
    // MemoryMappedDevice

    @Override
    public final int getLength() {
        return 0x100 + configuration.capacity();
    }

    @Override
    public int getSupportedSizes() {
        return (1 << Sizes.SIZE_8_LOG2) |
            (1 << Sizes.SIZE_16_LOG2) |
            (1 << Sizes.SIZE_32_LOG2);
    }

    public final long load(final int offset, final int sizeLog2) {
        if (offset >= VIRTIO_MMIO_CONFIG) {
            return loadConfig(offset - VIRTIO_MMIO_CONFIG, sizeLog2);
        }

        if (sizeLog2 != Sizes.SIZE_32_LOG2) {
            return 0;
        }

        switch (offset) {
            case VIRTIO_MMIO_MAGIC: {
                // 4.2.2.1: Must return magic value.
                return VIRTIO_MAGIC;
            }
            case VIRTIO_MMIO_VERSION: {
                // 4.2.2.1: Must return version 2.
                return VIRTIO_VERSION;
            }
            case VIRTIO_MMIO_DEVICE_ID: {
                return spec.deviceId;
            }
            case VIRTIO_MMIO_VENDOR_ID: {
                return spec.vendorId;
            }
            case VIRTIO_MMIO_DEVICE_FEATURES: {
                // We only support 64 feature bits.
                if (Long.compareUnsigned(deviceFeaturesSel, 1) <= 0) {
                    final int shift = deviceFeaturesSel * 32;
                    return (int) (spec.features >>> shift);
                }
            }
            case VIRTIO_MMIO_QUEUE_SIZE_MAX: {
                return spec.virtQueueSizeMax;
            }
            case VIRTIO_MMIO_QUEUE_READY: {
                return queues[getQueueSel()].ready;
            }
            case VIRTIO_MMIO_INTERRUPT_STATUS: {
                return interruptStatus;
            }
            case VIRTIO_MMIO_STATUS: {
                return status;
            }
            case VIRTIO_MMIO_CONFIG_GENERATION: {
                return configGeneration;
            }
            case VIRTIO_MMIO_SHM_LEN_LOW:
            case VIRTIO_MMIO_SHM_LEN_HIGH: {
                // No device has shared memory regions; all ones is how the spec says a region is absent,
                // where zero would describe an empty region at address zero.
                return -1;
            }
        }

        return 0;
    }

    @Override
    public final void store(final int offset, final long value, final int sizeLog2) {
        if (offset >= VIRTIO_MMIO_CONFIG) {
            storeConfig(offset - VIRTIO_MMIO_CONFIG, value, sizeLog2);
            return;
        }

        if (sizeLog2 != Sizes.SIZE_32_LOG2) {
            return;
        }

        final int intValue = (int) value;

        switch (offset) {
            case VIRTIO_MMIO_DEVICE_FEATURES_SEL -> deviceFeaturesSel = intValue;
            case VIRTIO_MMIO_DRIVER_FEATURES -> {
                // We only support 64 feature bits.
                if (Long.compareUnsigned(driverFeaturesSel, 1) <= 0) {
                    final int shift = driverFeaturesSel * 32;
                    final long mask = 0xFFFFFFFFL;
                    driverFeatures = (driverFeatures & ~(mask << shift)) | (((long) intValue & mask) << shift);
                }
            }
            case VIRTIO_MMIO_DRIVER_FEATURES_SEL -> driverFeaturesSel = intValue;
            case VIRTIO_MMIO_QUEUE_SEL -> {
                if (Integer.compareUnsigned(intValue, queues.length) < 0) {
                    queueSel = intValue;
                }
            }
            case VIRTIO_MMIO_QUEUE_NUM -> {
                // 2.6: Queue size is always a power of 2. 4.2.2.2: The driver MUST write a value
                // to QueueSize which is less than or equal to the value presented by the device
                // in QueueSizeMax.
                if (intValue <= queues[getQueueSel()].maxSize && Integer.bitCount(intValue) == 1) {
                    queues[getQueueSel()].num = intValue;
                }
            }
            case VIRTIO_MMIO_QUEUE_READY -> queues[getQueueSel()].ready = intValue != 0 ? 1 : 0;
            case VIRTIO_MMIO_QUEUE_NOTIFY -> {
                // 3.1.1: Driver must not send buffer available notifications before DRIVER_OK.
                if ((status & VIRTIO_STATUS_DRIVER_OK) == 0) {
                    error();
                    return;
                }

                if (Integer.compareUnsigned(intValue, queues.length) < 0) {
                    try {
                        queues[intValue].handleQueueNotification(intValue);
                    } catch (final VirtIODeviceException | MemoryAccessException e) {
                        error();
                    }
                }
            }
            case VIRTIO_MMIO_INTERRUPT_ACK -> {
                interruptStatus &= ~intValue;
                updateInterrupts();
            }
            case VIRTIO_MMIO_STATUS -> {
                final int change = status ^ intValue;
                status = intValue;

                // Initialization sequence:
                // 1. Reset.
                // 2. ACKNOWLEDGE bit set.
                if ((change & status & VIRTIO_STATUS_ACKNOWLEDGE) != 0) {
                    handleDeviceAcknowledged();
                }

                // 3. DRIVER bit set.
                if ((change & status & VIRTIO_STATUS_DRIVER) != 0) {
                    handleDeviceDriverPresent();
                }

                // 4. Feature bits read and written.
                // 5. FEATURES_OK bit set.
                if ((change & status & VIRTIO_STATUS_FEATURES_OK) != 0) {
                    // Driver set FEATURES_OK, validate negotiated features.
                    if (!isFeatureSubsetSupported(getNegotiatedFeatures())) {
                        status &= ~VIRTIO_STATUS_FEATURES_OK;
                    } else {
                        handleFeaturesNegotiated();
                    }
                }

                // 6. FEATURES_OK read back to verify.
                // 7. Queue setup and config writes.
                // 8. DRIVER_OK bit set.
                if ((change & status & VIRTIO_STATUS_DRIVER_OK) != 0) {
                    handleDeviceSetupComplete();
                }

                if ((change & status & VIRTIO_STATUS_FAILED) != 0) {
                    handleDeviceSetupFailed();
                }

                if (intValue == 0) {
                    reset();
                }
            }
            case VIRTIO_MMIO_QUEUE_DESC_LOW ->
                queues[getQueueSel()].desc = (queues[getQueueSel()].desc & ~0xFFFFFFFFL) | ((long) intValue & 0xFFFFFFFFL);
            case VIRTIO_MMIO_QUEUE_DESC_HIGH ->
                queues[getQueueSel()].desc = (queues[getQueueSel()].desc & 0xFFFFFFFFL) | ((long) intValue << 32);
            case VIRTIO_MMIO_QUEUE_DRIVER_LOW ->
                queues[getQueueSel()].driver = (queues[getQueueSel()].driver & ~0xFFFFFFFFL) | ((long) intValue & 0xFFFFFFFFL);
            case VIRTIO_MMIO_QUEUE_DRIVER_HIGH ->
                queues[getQueueSel()].driver = (queues[getQueueSel()].driver & 0xFFFFFFFFL) | ((long) intValue << 32);
            case VIRTIO_MMIO_QUEUE_DEVICE_LOW ->
                queues[getQueueSel()].device = (queues[getQueueSel()].device & ~0xFFFFFFFFL) | ((long) intValue & 0xFFFFFFFFL);
            case VIRTIO_MMIO_QUEUE_DEVICE_HIGH ->
                queues[getQueueSel()].device = (queues[getQueueSel()].device & 0xFFFFFFFFL) | ((long) intValue << 32);
        }
    }

    // ------------------------------------------------------------- //
    // InterruptSource

    @Override
    public final Iterable<Interrupt> getInterrupts() {
        return singletonList(interrupt);
    }

    // ------------------------------------------------------------- //
    // Resettable

    @Override
    public void reset() {
        status = 0;
        interruptStatus = 0; // 4.2.2.1: Must clear on reset.
        deviceFeaturesSel = 0;
        driverFeatures = 0;
        driverFeaturesSel = 0;
        queueSel = 0;
        configGeneration = 0;
        for (final SplitVirtqueue queue : queues) {
            queue.reset();
        }
        interrupt.lowerInterrupt();

        initializeConfig();
    }

    // ------------------------------------------------------------- //

    private int getQueueSel() {
        return queueSel >= 0 && queueSel < queues.length ? queueSel : 0;
    }

    private void updateInterrupts() {
        // 2.1.2: Do not send notifications before DRIVER_OK.
        if (interruptStatus == 0 || (status & VIRTIO_STATUS_DRIVER_OK) == 0) {
            interrupt.lowerInterrupt();
        } else {
            interrupt.raiseInterrupt();
        }
    }

    private final class QueueContext implements VirtqueueContext {
        @Override
        public void error() {
            AbstractVirtIODevice.this.error();
        }

        @Override
        public long getNegotiatedFeatures() {
            return AbstractVirtIODevice.this.getNegotiatedFeatures();
        }

        @Override
        public void raiseUsedBufferInterrupt() {
            interruptStatus |= VIRTIO_IRQ_USED_BUFFER_MASK;
            updateInterrupts();
        }

        @Override
        public void dispatchQueueNotification(final int queueIndex) throws VirtIODeviceException, MemoryAccessException {
            handleQueueNotification(queueIndex);
        }
    }
}
