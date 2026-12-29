import com.adi.brassbox.*;
import java.awt.image.BufferedImage;
import java.io.File;
import javax.imageio.ImageIO;
public class JavaPipe {
  static class Pic implements Finish.Picture { int w,h; int[] px; Pic(int w,int h,int[] px){this.w=w;this.h=h;this.px=px;}
    public int width(){return w;} public int height(){return h;}
    public int[] read(int l,int t,int ww,int hh){int[] o=new int[ww*hh];for(int y=0;y<hh;y++)System.arraycopy(px,(t+y)*w+l,o,y*ww,ww);return o;}
    public void write(int t,int rows,int[] q){System.arraycopy(q,0,px,t*w,rows*w);} }
  public static void main(String[] a) throws Exception {
    File in=new File(a[0]), out=new File(a[1]); out.mkdirs();
    double sn=0,sb=0; int n=0;
    for(File f: in.listFiles()){ if(!f.getName().endsWith(".png")) continue;
      BufferedImage im=ImageIO.read(f); int w=im.getWidth(),h=im.getHeight();
      Pic p=new Pic(w,h,im.getRGB(0,0,w,h,null,0,w));
      float s=Denoise.apply(p); float b=Deblur.apply(p,s); sn+=s; sb+=b; n++;
      BufferedImage o=new BufferedImage(w,h,BufferedImage.TYPE_INT_RGB); o.setRGB(0,0,w,h,p.px,0,w); ImageIO.write(o,"png",new File(out,f.getName())); }
    System.out.printf("%s: mean measured noise %.2f blur %.2f over %d images%n", a[0], sn/n, sb/n, n);
  }
}
