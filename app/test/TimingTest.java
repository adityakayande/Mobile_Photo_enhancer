package com.adi.brassbox;

/** Times the merges at the phone's real frame size (4160 x 3120). */
public class TimingTest {
    public static void main(String[] a) {
        SuperResTest.LW = 4160; SuperResTest.LH = 3120;
        SuperResTest.makeScene(0.8f);
        Stacker.Frame[] frames = SuperResTest.shoot(6);
        System.out.println("frames ready, " + Runtime.getRuntime().availableProcessors() + " cores here");
        int[] out = new int[4160 * 3120];
        long t = System.currentTimeMillis();
        int used = SuperRes.merge(frames, 0, 0, 0, 4160, 3120, 1, SuperResTest.into(out, 4160), 1.0);
        System.out.printf("full frame, 6 frames, same size: %.1f s (used %d)%n", (System.currentTimeMillis() - t) / 1000.0, used);
        SuperRes.sigma = 0.6f;
        t = System.currentTimeMillis();
        used = SuperRes.merge(frames, 0, 1040, 780, 2080, 1560, 2, SuperResTest.into(out, 4160), 1.0);
        System.out.printf("centre crop, 6 frames, 2x zoom:  %.1f s (used %d)%n", (System.currentTimeMillis() - t) / 1000.0, used);
        SuperRes.sigma = 0.4f;
        int[] old = new int[4160 * 3120];
        t = System.currentTimeMillis();
        Stacker.merge(frames, SuperResTest.into(old, 4160), 1.0);
        System.out.printf("old merge, for comparison:       %.1f s%n", (System.currentTimeMillis() - t) / 1000.0);
    }
}
