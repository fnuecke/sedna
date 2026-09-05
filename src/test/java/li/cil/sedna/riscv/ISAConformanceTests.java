package li.cil.sedna.riscv;

import org.junit.jupiter.api.Test;

import static li.cil.sedna.riscv.R5Assembler.amoswapW;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Corners of individual instructions that the riscv-tests suite run by {@link ISATests} does not reach.
 */
public final class ISAConformanceTests {
    private static final long TRAP_VECTOR = Vm.RAM_START + 0x800;

    // x8, which the compressed rd'/rs1' field encodes as 0.
    private static final int C_RD = 8;

    @Test
    public void amoOnAnInaccessiblePageReportsAStoreFaultNotALoadFault() {
        final int megapage = 2 * 1024 * 1024;
        final long code = Vm.RAM_START;
        final long data = Vm.RAM_START + megapage;
        final long rootTable = Vm.RAM_START + 2 * megapage;
        final long level1Table = rootTable + 0x1000;

        final Vm vm = Vm.create(16 * 1024 * 1024);
        vm.store64(rootTable + Vm.pageTableIndex(code, 2) * 8L, Vm.pointerPTE(level1Table));
        vm.store64(level1Table + Vm.pageTableIndex(code, 1) * 8L, Vm.leafPTE(code));
        // Execute-only, so neither half of the read-modify-write may access it: r=0,w=1 is reserved,
        // and a read-only page would let the load half succeed and hide the wrong fault type.
        vm.store64(level1Table + Vm.pageTableIndex(data, 1) * 8L,
                Vm.leafPTE(data, R5.PTE_V_MASK | R5.PTE_X_MASK | R5.PTE_A_MASK | R5.PTE_D_MASK));
        vm.writeCSR(R5CSR.MTVEC, code);
        vm.enterSupervisor(Vm.satpSv39(rootTable), code);

        vm.registers()[2] = data;
        vm.execute(amoswapW(1, 2, 3));

        assertEquals(R5.EXCEPTION_STORE_PAGE_FAULT, vm.readCSR(R5CSR.MCAUSE));
    }

    // On RV32C, C.SRLI/C.SRAI's shift amount is 5 bits; bit 12 (nzuimm[5]) is reserved.

    @Test
    public void rv32cSrliWithBit12ClearShiftsByTheFiveBitAmount() {
        final Vm vm = rv32Vm();
        vm.registers()[C_RD] = 0xFFFFFFFFL;
        executeCompressed(vm, cShift(/* SRLI */ 0b00, 0, 5));

        assertEquals(0xFFFFFFFFL >>> 5, vm.registers()[C_RD] & 0xFFFFFFFFL);
    }

    @Test
    public void rv32cSraiWithBit12ClearShiftsByTheFiveBitAmount() {
        final Vm vm = rv32Vm();
        vm.registers()[C_RD] = 0xFFFFFFFFL;
        executeCompressed(vm, cShift(/* SRAI */ 0b01, 0, 5));

        assertEquals(0xFFFFFFFFL, vm.registers()[C_RD] & 0xFFFFFFFFL);
    }

    @Test
    public void rv32cSrliWithBit12SetIsIllegal() {
        final Vm vm = rv32Vm();
        assertEquals(TRAP_VECTOR, executeCompressed(vm, cShift(/* SRLI */ 0b00, 1, 5)));
    }

    @Test
    public void rv32cSraiWithBit12SetIsIllegal() {
        final Vm vm = rv32Vm();
        assertEquals(TRAP_VECTOR, executeCompressed(vm, cShift(/* SRAI */ 0b01, 1, 5)));
    }

    // --------------------------------------------------------------------- //

    private static Vm rv32Vm() {
        final Vm vm = Vm.create(4 * 1024);
        vm.cpu().setXLEN(R5.XLEN_32);
        vm.writeCSR(R5CSR.MTVEC, TRAP_VECTOR);
        return vm;
    }

    // C.SRLI/C.SRAI: 100 <bit12> <funct2> <rd'/rs1'> <shamt[4:0]> 01
    private static int cShift(final int funct2, final int bit12, final int shamt) {
        return (0b100 << 13) | (bit12 << 12) | (funct2 << 10) | (shamt << 2) | 0b01;
    }

    private static long executeCompressed(final Vm vm, final int instruction) {
        // A C.NOP fills the upper halfword; a single step never reaches it.
        final int cNop = 0b01;
        return vm.execute((cNop << 16) | (instruction & 0xFFFF));
    }
}
