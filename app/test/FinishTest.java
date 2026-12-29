import com.adi.brassbox.Finish;
import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;

/** Runs the finishing step on a photo and saves before | after side by side. */
public class FinishTest {
    public static void main(String[] args) throws Exception {
        BufferedImage in = ImageIO.read(new File(args[0]));
        final int w = in.getWidth(), h = in.getHeight();
        final BufferedImage im = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        im.getGraphics().drawImage(in, 0, 0, null);
        BufferedImage both = new BufferedImage(w * 2 + 8, h, BufferedImage.TYPE_INT_RGB);
        both.getGraphics().drawImage(im, 0, 0, null);
        Finish.apply(new Finish.Picture() {
            public int width() { return w; }
            public int height() { return h; }
            public int[] read(int l, int t, int rw, int rh) { return im.getRGB(l, t, rw, rh, null, 0, rw); }
            public void write(int t, int rows, int[] px) { im.setRGB(0, t, w, rows, px, 0, w); }
        });
        both.getGraphics().drawImage(im, w + 8, 0, null);
        ImageIO.write(both, "png", new File(args[1]));
    }
}
