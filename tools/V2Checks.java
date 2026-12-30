package com.diandi.gaosi;
import java.io.*;
import java.util.*;
public class V2Checks {
    static void check(boolean ok){if(!ok)throw new AssertionError();}
    public static void main(String[] args)throws Exception{
        int[] a=new int[96*64],b=a.clone(),blank=a.clone();
        Random rand=new Random(55);
        for(int i=0;i<a.length;i++){a[i]=rand.nextInt(200);b[i]=a[i]+30;}
        check(V2.similarity(a,a)>.999);
        check(V2.similarity(a,b)>.999);
        check(V2.focus(a)>V2.focus(blank));
        for(int i=0;i<b.length;i++)b[i]=rand.nextInt(200);
        check(V2.similarity(a,b)<0.75);
        for(int i=1;i<5;i++)check(V2.interval(i)<V2.interval(i-1));
        File test=File.createTempFile("v2test",".ply",new File(args[0]));
        try(RandomAccessFile file=new RandomAccessFile(test,"rw")){
            file.writeBytes("ply\nformat binary_little_endian 1.0\nelement vertex 2\n");
            for(int i=0;i<14;i++)file.writeBytes("property float f"+i+"\n");
            file.writeBytes("end_header\n");
            file.write(new byte[112]);
            check(V2.complete(test,2));
            check(!V2.complete(test,1));
            file.setLength(file.length()-1);
            check(!V2.complete(test,2));
        } finally {test.delete();}
        if(args.length>1)check(V2.complete(new File(args[1]),21680));
        System.out.println("V2 checks passed");
    }
}
