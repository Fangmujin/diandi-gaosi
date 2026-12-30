package com.diandi.gaosi;

import android.content.Context;
import android.media.*;
import android.net.Uri;
import android.graphics.ImageFormat;
import java.io.*;
import java.util.Locale;

final class VideoSampler {
    // Single forward pass, only materialize frames at the requested timestamps.
    static int decode(Context ctx, Uri source, File dir, int count, long startUs, long spanUs,
                      FrameExtractor.Progress progress,int maxSize) throws Exception {
        MediaExtractor sourceTrack=new MediaExtractor();
        MediaCodec decoder=null;
        try {
            sourceTrack.setDataSource(ctx,source,null);
            for(int i=0;i<sourceTrack.getTrackCount();i++){
                MediaFormat fmt=sourceTrack.getTrackFormat(i);
                String mime=fmt.getString(MediaFormat.KEY_MIME);
                if(mime==null || !mime.startsWith("video/"))continue;
                sourceTrack.selectTrack(i);
                decoder=MediaCodec.createDecoderByType(mime);
                fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible);
                decoder.configure(fmt,null,null,0);
                decoder.start();
                break;
            }
            if(decoder==null)throw new IOException("没有视频轨道");
            sourceTrack.seekTo(startUs,MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            boolean eos=false;
            int n=0,idle=0;
            MediaCodec.BufferInfo info=new MediaCodec.BufferInfo();
            while(n<count && !progress.cancelled()){
                if(++idle>300)throw new IOException("解码器无响应");
                if(!eos){
                    int input=decoder.dequeueInputBuffer(5000);
                    if(input>=0){
                        int size=sourceTrack.readSampleData(decoder.getInputBuffer(input),0);
                        eos=size<0;
                        decoder.queueInputBuffer(input,0,Math.max(0,size),eos?0:sourceTrack.getSampleTime(),
                                eos?MediaCodec.BUFFER_FLAG_END_OF_STREAM:0);
                        if(!eos)sourceTrack.advance();
                    }
                }
                int out=decoder.dequeueOutputBuffer(info,10000);
                if(out<0)continue;
                idle=0;
                try {
                    if(info.size>0 && info.presentationTimeUs>=startUs+spanUs*n/Math.max(1,count-1)){
                        try(Image image=decoder.getOutputImage(out)){
                            if(image==null || image.getFormat()!=ImageFormat.YUV_420_888)throw new IOException("解码格式不兼容");
                            File f=new File(dir,String.format(Locale.ROOT,"frame_%04d.jpg",n));
                            V2.jpeg(image,f);
                            if(Math.max(image.getWidth(),image.getHeight())>maxSize){
                                android.graphics.BitmapFactory.Options opt=new android.graphics.BitmapFactory.Options();
                                while(Math.max(image.getWidth(),image.getHeight())/(2*Math.max(1,opt.inSampleSize))>=maxSize)
                                    opt.inSampleSize=Math.max(1,opt.inSampleSize)*2;
                                if(FrameExtractor.write(android.graphics.BitmapFactory.decodeFile(f.getPath(),opt),f,maxSize)!=1)
                                    throw new IOException("帧缩放失败");
                            }
                        }
                        ++n;
                        progress.onProgress(n,count,"顺序抽帧 "+n+"/"+count);
                    }
                } finally { decoder.releaseOutputBuffer(out,false); }
                if((info.flags&MediaCodec.BUFFER_FLAG_END_OF_STREAM)!=0)break;
            }
            if(n<Math.min(count,8) && !progress.cancelled())throw new IOException("顺序抽帧不足");
            return n;
        } finally {
            if(decoder!=null)decoder.release();
            sourceTrack.release();
        }
    }
}
