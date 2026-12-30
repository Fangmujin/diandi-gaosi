package com.diandi.gaosi;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import com.google.ar.core.*;
import java.io.*;
import java.nio.*;
import java.util.*;

/** Camera and point cloud are expressed relative to the same AR anchor. */
final class ScanData {
    static final Pose FLIP = Pose.makeRotation(1,0,0,0);
    static void save(File dir, File image, Frame frame, Anchor origin, float heading) throws Exception {
        Camera camera=frame.getCamera();
        CameraIntrinsics k=camera.getImageIntrinsics();
        int[] wh=k.getImageDimensions();
        float[] f=k.getFocalLength(), c=k.getPrincipalPoint();
        Pose view=FLIP.compose(camera.getPose().inverse().compose(origin.getPose()));
        Pose local=origin.getPose().inverse();
        BitmapFactory.Options opt=new BitmapFactory.Options();
        opt.inSampleSize=4;
        Bitmap thumb=BitmapFactory.decodeFile(image.getPath(),opt);
        if(thumb==null)throw new IOException("无法读取录制帧");
        try(DataOutputStream out=new DataOutputStream(new BufferedOutputStream(
                new FileOutputStream(new File(dir,image.getName()+".pose"))));
            PointCloud cloud=frame.acquirePointCloud()){
            out.writeLong(frame.getTimestamp());
            out.writeFloat(heading);
            out.writeInt(wh[0]);out.writeInt(wh[1]);
            for(float v:new float[]{f[0],f[1],c[0],c[1]})out.writeFloat(v);
            for(float v:view.getRotationQuaternion())out.writeFloat(v);
            for(float v:view.getTranslation())out.writeFloat(v);
            FloatBuffer points=cloud.getPoints();
            IntBuffer ids=cloud.getIds();
            while(points.remaining()>=4 && ids.hasRemaining()){
                float[] xyz=local.transformPoint(new float[]{points.get(),points.get(),points.get()});
                float confidence=points.get();
                int id=ids.get();
                if(confidence<0.5f)continue;
                float[] p=view.transformPoint(xyz);
                if(p[2]<0.15 || p[2]>12)continue;
                float x=f[0]*p[0]/p[2]+c[0],y=f[1]*p[1]/p[2]+c[1];
                if(!(x>=0 && y>=0 && x<wh[0] && y<wh[1]))continue;
                int rgb=thumb.getPixel((int)(x*thumb.getWidth()/wh[0]),(int)(y*thumb.getHeight()/wh[1]));
                out.writeInt(id);
                for(float v:xyz)out.writeFloat(v);
                out.writeInt(rgb);
            }
        } finally { thumb.recycle(); }
    }

    static int stage(File src, File dest,int limit) throws IOException {
        File[] frames=V2.frames(src);
        int n=Math.min(frames.length,limit);
        for(int i=0;i<n;i++){
            File image=frames[Math.round(i*(frames.length-1f)/(n-1))];
            try(InputStream in=new FileInputStream(image);
                OutputStream out=new FileOutputStream(new File(dest,image.getName()))){
                byte[] buf=new byte[65536];
                for(int size;(size=in.read(buf))>0;)out.write(buf,0,size);
            }
        }
        return n;
    }

    static class LE extends DataOutputStream {
        LE(File dir,String name)throws IOException{super(new BufferedOutputStream(new FileOutputStream(new File(dir,name))));}
        void i(int v)throws IOException{writeInt(Integer.reverseBytes(v));}
        void l(long v)throws IOException{writeLong(Long.reverseBytes(v));}
        void d(double v)throws IOException{l(Double.doubleToLongBits(v));}
    }
    static class Seed {
        float[] pos;
        int color,seen;
    }

    static boolean export(File src,File dir,File sparse) throws IOException {
        if(new File(src,"lost").exists())return false;
        File[] files=V2.frames(dir);
        if(files.length<8)return false;
        for(File f:files) if(!new File(src,f.getName()+".pose").isFile())return false;
        Map<Integer,Seed> seeds=new HashMap<>();
        float[] first=null,previous=null;
        float spread=0;
        int moving=0;
        long time=0;
        try(LE cams=new LE(sparse,"cameras.bin"); LE imgs=new LE(sparse,"images.bin")){
            cams.l(files.length); imgs.l(files.length);
            int index=0;
            for(File file:files){
                try(DataInputStream in=new DataInputStream(new BufferedInputStream(
                        new FileInputStream(new File(src,file.getName()+".pose"))))){
                    long stamp=in.readLong(); in.readFloat();
                    if(stamp<=time)return false;
                    time=stamp;
                    cams.i(++index);cams.i(1); // PINHOLE, independent intrinsics for each frame
                    cams.l(in.readInt());cams.l(in.readInt());
                    for(int i=0;i<4;i++){
                        float v=in.readFloat();
                        if(!Float.isFinite(v)||v<=0)return false;
                        cams.d(v);
                    }
                    float[] q=new float[4],t=new float[3];
                    for(int i=0;i<4;i++)q[i]=in.readFloat();
                    for(int i=0;i<3;i++)t[i]=in.readFloat();
                    float[] pos=new Pose(t,q).inverse().getTranslation();
                    if(first==null)first=pos;
                    if(previous!=null){
                        float jump=distance(pos,previous);
                        if(!Float.isFinite(jump)||jump>1.5)return false;
                        if(jump>0.015)moving++;
                    }
                    previous=pos;
                    spread=Math.max(spread,distance(first,pos));
                    imgs.i(index);imgs.d(q[3]);imgs.d(q[0]);imgs.d(q[1]);imgs.d(q[2]);
                    for(float v:t)imgs.d(v);
                    imgs.i(index);imgs.writeBytes(file.getName());imgs.writeByte(0);imgs.l(0);
                    while(in.available()>0){
                        int id=in.readInt();
                        Seed seed=seeds.get(id);
                        if(seed==null){seed=new Seed();seeds.put(id,seed);}
                        float[] point={in.readFloat(),in.readFloat(),in.readFloat()};
                        int rgb=in.readInt();
                        if(seed.pos!=null && distance(seed.pos,point)>0.06)seed.seen=0;
                        seed.pos=point;seed.color=rgb;seed.seen++;
                    }
                }
            }
        }catch(EOFException incomplete){return false;}
        int count=0;
        for(Seed s:seeds.values())if(s.seen>=2)count++;
        if(spread<0.15 || moving<5 || count<120)return false;
        try(LE pts=new LE(sparse,"points3D.bin")){
            pts.l(count);
            int id=0;
            for(Seed s:seeds.values())if(s.seen>=2){
                pts.l(++id);
                for(float v:s.pos)pts.d(v);
                pts.writeByte(s.color>>16);pts.writeByte(s.color>>8);pts.writeByte(s.color);
                pts.d(0);pts.l(0);
            }
        }
        return true;
    }

    static float distance(float[] a,float[] b){
        float d=0;
        for(int i=0;i<3;i++)d+=(a[i]-b[i])*(a[i]-b[i]);
        return (float)Math.sqrt(d);
    }
}
