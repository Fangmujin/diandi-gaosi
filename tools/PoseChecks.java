package com.diandi.gaosi;
import java.io.*;
import java.nio.*;
import java.nio.file.*;
import com.google.ar.core.Pose;

public class PoseChecks {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    static ByteBuffer read(File dir,String file)throws IOException {
        return ByteBuffer.wrap(Files.readAllBytes(new File(dir,file).toPath())).order(ByteOrder.LITTLE_ENDIAN);
    }
    public static void main(String[] args)throws Exception{
        File root=Files.createTempDirectory(Paths.get(args[0]),"scan-test").toFile();
        File frames=new File(root,"images"), out=new File(root,"sparse");
        frames.mkdir();out.mkdir();
        for(int i=0;i<10;i++){
            File f=new File(frames,"f"+i+".jpg");
            f.createNewFile();
            try(DataOutputStream s=new DataOutputStream(new FileOutputStream(new File(root,f.getName()+".pose")))){
                s.writeLong(100+i);s.writeFloat(180);
                s.writeInt(1280);s.writeInt(720);
                for(float v:new float[]{900,901,640,360,1,0,0,0,-0.05f*i,0,0})s.writeFloat(v);
                for(int k=0;k<130;k++){
                    s.writeInt(k);s.writeFloat(k*0.002f);s.writeFloat(0);s.writeFloat(-1);s.writeInt(0xfff01080);
                }
            }
        }
        check(ScanData.export(root,frames,out));
        ByteBuffer cams=read(out,"cameras.bin"), imgs=read(out,"images.bin"), pts=read(out,"points3D.bin");
        check(cams.getLong()==10 && cams.getInt()==1 && cams.getInt()==1 && cams.getLong()==1280 && cams.getLong()==720);
        check(cams.getDouble()==900 && cams.getDouble()==901);
        check(imgs.getLong()==10 && imgs.getInt()==1 && imgs.getDouble()==0 && imgs.getDouble()==1);
        check(pts.getLong()==130 && pts.remaining()==130*51);
        float[] front=ScanData.FLIP.compose(Pose.IDENTITY).transformPoint(new float[]{1,2,-3});
        check(front[0]==1 && front[1]==-2 && front[2]==3);
        new File(root,"lost").createNewFile();
        check(!ScanData.export(root,frames,out));
        System.out.println("AR pose conversion / PINHOLE / track loss checks passed");
    }
}
