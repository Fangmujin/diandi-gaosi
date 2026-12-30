package com.diandi.gaosi;

import android.graphics.*;
import android.media.Image;
import java.io.*;
import java.nio.ByteBuffer;
import java.util.*;

final class V2 {
    static double interval(int level) {
        return new double[]{2,1,2.0/3,0.5,1.0/3}[Math.max(0,Math.min(4,level))];
    }

    // Downsample and compare local contrast. Lighting offsets don't dominate the score.
    static int[] signature(File f) throws IOException {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inSampleSize = 4;
        Bitmap b = BitmapFactory.decodeFile(f.getPath(),o);
        if (b == null) throw new IOException("图片无法读取");
        Bitmap thumb = Bitmap.createScaledBitmap(b,96,64,true);
        int[] y = new int[96*64];
        thumb.getPixels(y,0,96,0,0,96,64);
        thumb.recycle();
        if (thumb != b) b.recycle();
        for(int i=0;i<y.length;i++) y[i]=(Color.red(y[i])*77+Color.green(y[i])*150+Color.blue(y[i])*29)>>8;
        return y;
    }

    static double focus(int[] y) {
        double sum=0;
        for(int i=96;i<y.length-96;i++) if(i%96!=0 && i%96!=95) {
            double v=4*y[i]-y[i-1]-y[i+1]-y[i-96]-y[i+96];
            sum+=v*v;
        }
        return sum/(94*62);
    }

    static double similarity(int[] a,int[] b) {
        double cross=0,x=0,y=0;
        for(int i=97;i<a.length;i++) if(i%96!=0) {
            int dx=a[i]-a[i-1],dy=a[i]-a[i-96],ux=b[i]-b[i-1],uy=b[i]-b[i-96];
            cross+=dx*ux+dy*uy;
            x+=dx*dx+dy*dy;
            y+=ux*ux+uy*uy;
        }
        return x*y==0 ? (Arrays.equals(a,b)?1:0) : cross/Math.sqrt(x*y);
    }

    static File[] frames(File d) {
        File[] files=d.listFiles((dir,name)->name.endsWith(".jpg"));
        if(files==null) return new File[0];
        Arrays.sort(files);
        return files;
    }

    static int filter(File dir) throws IOException {
        File[] files=frames(dir);
        int[][] sig=new int[files.length][];
        double[] sharp=new double[files.length];
        for(int i=0;i<files.length;i++) sharp[i]=focus(sig[i]=signature(files[i]));
        if(files.length==0) return 0;
        double[] ordered=sharp.clone();
        Arrays.sort(ordered);
        double threshold=Math.min(80,ordered[ordered.length/2]*0.22);
        int last=-1,n=0;
        for(int i=0;i<files.length;i++){
            if(sharp[i]<threshold || (last>=0 && similarity(sig[last],sig[i])>0.75)){
                if(!files[i].delete()) throw new IOException("无法清理重复帧");
            } else { last=i; n++; }
        }
        return n;
    }

    static void jpeg(Image image,File target) throws IOException {
        Rect crop=image.getCropRect();
        int w=crop.width()&~1,h=crop.height()&~1;
        byte[] nv=new byte[w*h*3/2];
        Image.Plane[] planes=image.getPlanes();
        for(int k=0;k<3;k++){
            Image.Plane p=planes[k];
            int sub=k==0?1:2, step=p.getPixelStride(), at=k==0?0:w*h+(k==1?1:0);
            ByteBuffer buf=p.getBuffer().duplicate();
            int base=buf.position()+crop.top/sub*p.getRowStride()+crop.left/sub*step;
            for(int row=0;row<h/sub;row++){
                int off=base+row*p.getRowStride();
                if(k==0 && step==1){buf.position(off);buf.get(nv,at,w);at+=w;}
                else for(int col=0;col<w/sub;col++){nv[at]=buf.get(off+col*step);at+=sub;}
            }
        }
        try(OutputStream out=new BufferedOutputStream(new FileOutputStream(target))){
            if(!new YuvImage(nv,ImageFormat.NV21,w,h,null).compressToJpeg(new Rect(0,0,w,h),95,out))
                throw new IOException("JPEG 写入失败");
        }
    }

    // Brush outputs a single little-endian float vertex array. Reject truncated files.
    static boolean complete(File ply,long expected) throws IOException {
        if(expected<=0 || !ply.isFile()) return false;
        try(RandomAccessFile in=new RandomAccessFile(ply,"r")){
            if(!"ply".equals(in.readLine()) || !"format binary_little_endian 1.0".equals(in.readLine())) return false;
            int stride=0;
            boolean vertices=false;
            while(in.getFilePointer()<16384){
                String line=in.readLine();
                if(line==null) return false;
                if(line.startsWith("element ")){
                    if(!line.equals("element vertex "+expected)) return false;
                    vertices=true;
                }
                if(line.startsWith("property ")){
                    if(!line.startsWith("property float "))return false;
                    stride+=4;
                }
                if(line.equals("end_header"))return vertices && stride>=56 &&
                    in.length()==in.getFilePointer()+expected*stride;
            }
            return false;
        }
    }
}
