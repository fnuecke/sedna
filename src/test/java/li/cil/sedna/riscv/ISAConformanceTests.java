package li.cil.sedna.riscv;

import org.junit.jupiter.api.Test;

import static li.cil.sedna.riscv.R5Assembler.amoswapW;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Corners of individual instructions that the riscv-tests suite run by {@link ISATests} does not reach.
 */
public final class ISAConformanceTests {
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
}
