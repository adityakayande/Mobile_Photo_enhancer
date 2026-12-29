import com.adi.brassbox.Exposure;

/** Prints the plans for the Tecno KE6's limits and checks they stay inside them. */
public class ExposureTest {
    public static void main(String[] args) {
        Exposure e = new Exposure(100000L, 400000000L, 100, 6400);
        long[][] scenes = {{1000000L, 100}, {33000000L, 400}, {66000000L, 2000}};
        String[] names = {"daylight", "indoors", "dim room"};
        String[] modes = {"", "burst", "hdr", "night"};
        for (int s = 0; s < 3; s++) for (int m = 1; m <= 3; m++) for (boolean rest : new boolean[]{false, true}) {
            Exposure.Shot[] p = e.plan(m, rest, scenes[s][0], (int) scenes[s][1]);
            StringBuilder out = new StringBuilder(String.format("%-9s %-6s %-8s", names[s], modes[m], rest ? "resting" : "handheld"));
            if (p == null) out.append(" auto");
            else for (int i = 0; i < p.length; i += m == 2 ? 1 : p.length) {
                Exposure.Shot f = p[i];
                if (f.ns < 100000L || f.ns > 400000000L || f.iso < 100 || f.iso > 6400) throw new AssertionError("out of range");
                if (!rest && f.ns > 50000000L) throw new AssertionError("too slow for a hand");
                out.append(String.format(" %d x %.1f ms ISO %d", m == 2 ? 1 : p.length, f.ns / 1e6, f.iso));
            }
            System.out.println(out);
        }
    }
}
