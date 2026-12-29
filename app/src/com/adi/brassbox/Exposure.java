package com.adi.brassbox;

/**
 * Chooses shutter time and ISO for each frame. No Android classes, so it can be tested.
 *
 * Brightness is roughly (shutter time x ISO). The viewfinder's auto exposure tells us a
 * product that looks right; we are free to split it differently. A longer shutter collects
 * more light (less noise) but blurs if anything moves. So: use the longest shutter that is
 * safe for how the phone is being held, and only then raise ISO.
 */
public final class Exposure {
    public static final int BURST = 1, HDR = 2, NIGHT = 3;

    static final long HAND = 33000000L;         // 1/30 s
    static final long HAND_NIGHT = 50000000L;   // 1/20 s, merging tolerates a few soft frames
    static final long RESTING = 400000000L;     // 0.4 s

    public static final class Shot {
        public final long ns;
        public final int iso;
        Shot(long ns, int iso) { this.ns = ns; this.iso = iso; }
    }

    private final long minNs, maxNs;
    private final int minIso, maxIso;

    public Exposure(long minNs, long maxNs, int minIso, int maxIso) {
        this.minNs = minNs;
        this.maxNs = maxNs;
        this.minIso = minIso;
        this.maxIso = maxIso;
    }

    private Shot split(double total, long cap) {
        cap = Math.max(minNs, Math.min(cap, maxNs));
        long ns = (long) (total / minIso);
        int iso = minIso;
        if (ns > cap) {
            ns = cap;
            iso = (int) Math.round(total / ns);
        }
        return new Shot(Math.max(minNs, ns), Math.max(minIso, Math.min(maxIso, iso)));
    }

    private static Shot[] repeat(Shot s, int n) {
        Shot[] all = new Shot[n];
        for (int i = 0; i < n; i++) all[i] = s;
        return all;
    }

    /** One entry per frame, or null to let the camera's auto exposure handle it. */
    public Shot[] plan(int mode, boolean resting, long meteredNs, int meteredIso) {
        if (meteredNs <= 0 || meteredIso <= 0) return null;
        double total = (double) meteredNs * meteredIso;
        if (mode == NIGHT) {
            if (meteredIso > 1500) total *= 1.5;   // auto exposure is near its limit and likely dark
            return resting ? repeat(split(total, RESTING), 8) : repeat(split(total, HAND_NIGHT), 8);
        }
        if (mode == HDR) {
            long cap = resting ? RESTING : HAND;
            return new Shot[]{split(total / 4, cap), split(total, cap), split(total * 4, cap)};
        }
        if (resting && meteredIso > 150) return repeat(split(total, RESTING), 8);
        if (!resting && meteredNs > HAND) return repeat(split(total, HAND), 8);
        return null;
    }
}
