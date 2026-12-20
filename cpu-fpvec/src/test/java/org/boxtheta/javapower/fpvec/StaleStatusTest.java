package org.boxtheta.javapower.fpvec;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.Map;
import java.util.TreeMap;
import org.boxtheta.javapower.core.CpuState;
import org.boxtheta.javapower.core.DecodeTable;
import org.boxtheta.javapower.core.Msr;
import org.junit.jupiter.api.Test;

/**
 * The soft-float object is shared by every instruction on a thread, so no instruction may depend
 * on the status a previous one left in it. Each golden case is replayed right after a VMX float
 * operation under VSCR[NJ]=1, which leaves flush-to-zero set; the result must still be QEMU's,
 * whose scalar FP and VSX instructions never flush (only vec_status does).
 */
class StaleStatusTest {
    /** vaddfp v0,v1,v2. */
    private static final int VADDFP = (4 << 26) | (1 << 16) | (2 << 11) | 10;

    private static void vmxUnderNj(DecodeTable t) {
        CpuState s = new CpuState();
        s.msr = Msr.SF | Msr.LE | Msr.VEC | Msr.PR;
        s.vscr = 0x10000;
        t.lookup(VADDFP).op().exec(s, VADDFP);
    }

    @Test
    void goldenCasesAfterVmxWithNj() throws IOException {
        DecodeTable t = GoldenTest.table();
        vmxUnderNj(t);
        assertTrue(SoftFloat.get().ftz, "the VMX operation did not leave flush-to-zero set");
        Map<String, int[]> bad = new TreeMap<>();
        int n = 0;
        for (String g : GoldenTest.GROUPS) {
            for (Golden.Case c : Golden.load(g)) {
                vmxUnderNj(t);
                n++;
                if (Golden.run(t, c, g.endsWith("_be")) != null) {
                    bad.computeIfAbsent(c.mnemonic(), k -> new int[1])[0]++;
                }
            }
        }
        assertTrue(n > 10000, "only " + n + " cases");
        StringBuilder sb = new StringBuilder();
        bad.forEach((mn, k) -> sb.append(String.format("%n  %s: %d", mn, k[0])));
        assertEquals("", sb.toString());
    }
}
