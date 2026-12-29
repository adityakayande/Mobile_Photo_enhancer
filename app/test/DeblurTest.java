import com.adi.brassbox.Denoise;
import com.adi.brassbox.Deblur;
import com.adi.brassbox.Finish;
import java.lang.reflect.Field;

public class DeblurTest {
    static float get(String n) throws Exception { Field f = Deblur.class.getDeclaredField(n); f.setAccessible(true); return f.getFloat(null); }
    static void set(String n, float v) throws Exception { Field f = Deblur.class.getDeclaredField(n); f.setAccessible(true); if (f.getType() == int.class) f.setInt(null, (int) v); else f.setFloat(null, v); }

    public static void main(String[] a) throws Exception {
        int W = DenoiseTest.W, H = DenoiseTest.H;
        int[] truth = DenoiseTest.scene(0);
        for (double sb : new double[]{0.3, 0.5, 0.7, 1.0, 1.4}) {
            for (double noise : new double[]{0, 4}) {
                int[] soft = DenoiseTest.blur(truth, W, H, sb);
                int[] deg = noise > 0 ? DenoiseTest.noisy(soft, noise, 0, 9) : soft.clone();
                int[] dn = deg.clone();
                float sig = Denoise.apply(new DenoiseTest.Pic(W, H, dn));
                int[] db = dn.clone();
                float est = Deblur.apply(new DenoiseTest.Pic(W, H, db), sig);
                System.out.printf("true blur %.1f noise %.0f | measured blur %.2f | degraded %.2f dB, denoised %.2f dB, deblurred %.2f dB%n",
                        sb, noise, est, DenoiseTest.psnr(truth, deg), DenoiseTest.psnr(truth, dn), DenoiseTest.psnr(truth, db));
                if (sb == 1.0 && noise == 4) { DenoiseTest.save(deg, W, H, "db_degraded.png"); DenoiseTest.save(dn, W, H, "db_denoised.png"); DenoiseTest.save(db, W, H, "db_out.png"); DenoiseTest.save(truth, W, H, "db_truth.png"); }
            }
        }
        if (a.length > 0) {   // sweeps, noise 4
            for (double sb : new double[]{0.5, 0.7, 1.0}) {
                int[] soft = DenoiseTest.blur(truth, W, H, sb);
                int[] deg = DenoiseTest.noisy(soft, 4, 0, 9);
                int[] dn = deg.clone(); float sig = Denoise.apply(new DenoiseTest.Pic(W, H, dn));
                for (float ps : new float[]{1.0f, 1.3f, 1.6f}) for (int it : new int[]{6, 12}) {
                    set("psfScale", ps); set("iterations", it);
                    int[] db = dn.clone(); Deblur.apply(new DenoiseTest.Pic(W, H, db), sig);
                    System.out.printf("true blur %.1f psfScale %.1f iterations %d -> %.2f dB (denoised only %.2f)%n", sb, ps, it, DenoiseTest.psnr(truth, db), DenoiseTest.psnr(truth, dn));
                }
            }
        }
    }
}
