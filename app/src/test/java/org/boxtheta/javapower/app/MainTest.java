package org.boxtheta.javapower.app;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The command line front end. */
class MainTest {
    /** One record of a saved state. */
    record Rec(String tag, byte[] payload) {}

    /**
     * The records of a saved state, with the domain's wall-clock guest time in "CPUS" (host
     * time, which no deterministic CPU uses) zeroed.
     */
    static List<Rec> records(Path p) throws Exception {
        ByteBuffer b = ByteBuffer.wrap(Files.readAllBytes(p));
        b.position(12);
        List<Rec> out = new ArrayList<>();
        while (b.hasRemaining()) {
            byte[] tag = new byte[4];
            b.get(tag);
            byte[] payload = new byte[b.getInt()];
            b.get(payload);
            b.getInt();
            String t = new String(tag, StandardCharsets.US_ASCII);
            if (t.equals("CPUS")) {
                Arrays.fill(payload, 4, 12, (byte) 0);
            }
            out.add(new Rec(t, payload));
        }
        return out;
    }

    /**
     * {@code --icount-shift} applies to a loaded state too: the guest's timebase continues from
     * its saved value. Loading a state and saving it again without running an instruction gives
     * the same state back.
     */
    @Test
    void aStateLoadedWithAnIcountShiftKeepsItsTime(@TempDir Path dir) throws Exception {
        Path a = dir.resolve("a.state");
        Path b = dir.resolve("b.state");
        PrintStream out = System.out;
        ByteArrayOutputStream console = new ByteArrayOutputStream();
        System.setOut(new PrintStream(console, true));
        try {
            Main.main(new String[] {"--ram", "256", "--deterministic", "--icount-shift", "8", "--max-insns", "3000000",
                "--save-state", a.toString()});
            Main.main(new String[] {"--ram", "256", "--deterministic", "--icount-shift", "8", "--load-state", a.toString(),
                "--max-insns", "0", "--save-state", b.toString()});
        } finally {
            System.setOut(out);
        }
        assertTrue(Files.exists(a) && Files.exists(b));
        List<Rec> ra = records(a);
        List<Rec> rb = records(b);
        assertEquals(ra.size(), rb.size());
        List<String> differ = new ArrayList<>();
        for (int i = 0; i < ra.size(); i++) {
            if (!ra.get(i).tag().equals(rb.get(i).tag()) || !Arrays.equals(ra.get(i).payload(), rb.get(i).payload())) {
                differ.add(i + " " + ra.get(i).tag());
            }
        }
        assertEquals(List.of(), differ);
    }
}
