package com.diandi.gaosi;

import android.app.Activity;
import android.content.Intent;
import android.graphics.*;
import android.hardware.camera2.*;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.media.*;
import android.os.*;
import android.util.Size;
import android.view.*;
import android.widget.*;
import java.io.*;
import java.util.*;
import org.json.JSONObject;

/** Offline fallback for phones without Google Play Services for AR.
 * Two output streams, using the preview texture for periodic snapshots. */
public final class LocalRecorder extends Activity implements TextureView.SurfaceTextureListener {
    private TextureView view;
    private TextView status;
    private Button stop;
    private CameraDevice device;
    private CameraCaptureSession session;
    private MediaRecorder recorder;
    private Surface display;
    private File video,dir;
    private final Handler main=new Handler(Looper.getMainLooper());
    private HandlerThread worker;
    private Handler io;
    private long interval,start,next;
    private volatile boolean busy;
    private volatile int frames;
    private boolean active,closed;
    private int width,height;
    private String cameraId;
    private CameraManager manager;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        worker=new HandlerThread("frame-writer");worker.start();io=new Handler(worker.getLooper());
        interval=Math.round(1000*V2.interval(getIntent().getIntExtra("frequency",2)));
        try{
            manager=(CameraManager)getSystemService(CAMERA_SERVICE);
            Size size=null;
            for(String id:manager.getCameraIdList()){
                CameraCharacteristics c=manager.getCameraCharacteristics(id);
                if(!Integer.valueOf(CameraCharacteristics.LENS_FACING_BACK).equals(c.get(CameraCharacteristics.LENS_FACING)))continue;
                StreamConfigurationMap map=c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP);
                if(map==null)continue;
                List<Size> visible=Arrays.asList(map.getOutputSizes(SurfaceTexture.class));
                for(Size s:map.getOutputSizes(MediaRecorder.class)){
                    if(!visible.contains(s) || s.getWidth()>1920 || s.getHeight()>1080)continue;
                    if(size==null || Math.abs(s.getWidth()-1280)<Math.abs(size.getWidth()-1280))size=s;
                }
                if(size!=null){cameraId=id;break;}
            }
            if(size==null)throw new IOException("无合适的后置相机");
            width=size.getWidth();height=size.getHeight();
            FrameLayout root=new FrameLayout(this);
            view=new TextureView(this);
            view.setSurfaceTextureListener(this);
            int screen=getResources().getDisplayMetrics().widthPixels;
            root.addView(view,new FrameLayout.LayoutParams(screen,screen*width/height,Gravity.CENTER));
            status=new TextView(this);status.setGravity(Gravity.CENTER);status.setTextColor(Color.WHITE);
            status.setText("正在启动相机 · 本机使用 SfM");status.setPadding(24,72,24,24);
            status.setBackgroundColor(0xaa111827);
            root.addView(status,new FrameLayout.LayoutParams(-1,-2,Gravity.TOP));
            stop=new Button(this);stop.setText("结束录制并重建");stop.setEnabled(false);
            stop.setOnClickListener(v->end(true,false));
            FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM);
            lp.setMargins(48,0,48,96);root.addView(stop,lp);
            setContentView(root);
        }catch(Exception e){end(false,true);}
    }
    @Override public void onSurfaceTextureAvailable(SurfaceTexture texture,int w,int h){
        if(closed)return;
        try{
            texture.setDefaultBufferSize(width,height);
            display=new Surface(texture);
            video=new File(MediaImport.dir(this),"src_"+System.currentTimeMillis()+".mp4");
            dir=new File(video.getPath()+".scan");
            if(!dir.mkdir())throw new IOException("创建目录失败");
            recorder=new MediaRecorder();
            recorder.setVideoSource(MediaRecorder.VideoSource.SURFACE);
            recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4);
            recorder.setVideoEncoder(MediaRecorder.VideoEncoder.H264);
            recorder.setVideoSize(width,height);
            recorder.setVideoEncodingBitRate(8000000);
            recorder.setVideoFrameRate(30);
            Integer rotation=manager.getCameraCharacteristics(cameraId).get(CameraCharacteristics.SENSOR_ORIENTATION);
            if(rotation!=null)recorder.setOrientationHint(rotation);
            recorder.setOutputFile(video.getPath());recorder.prepare();
            manager.openCamera(cameraId,new CameraDevice.StateCallback(){
                public void onOpened(CameraDevice d){
                    if(closed){d.close();return;}
                    device=d;
                    try{
                        Surface target=recorder.getSurface();
                        CaptureRequest.Builder req=d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD);
                        req.addTarget(display);req.addTarget(target);
                        d.createCaptureSession(Arrays.asList(display,target),new CameraCaptureSession.StateCallback(){
                            public void onConfigured(CameraCaptureSession s){
                                if(closed){s.close();return;}
                                session=s;
                                try{
                                    s.setRepeatingRequest(req.build(),null,main);
                                    recorder.start();
                                    start=next=SystemClock.elapsedRealtime();active=true;
                                    stop.setEnabled(true);main.postDelayed(()->end(true,false),60000);
                                }catch(Exception e){end(false,true);}
                            }
                            public void onConfigureFailed(CameraCaptureSession s){end(false,true);}
                        },main);
                    }catch(Exception e){end(false,true);}
                }
                public void onDisconnected(CameraDevice d){d.close();end(false,true);}
                public void onError(CameraDevice d,int code){d.close();end(false,true);}
            },main);
        }catch(Exception e){end(false,true);}
    }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture texture){
        long now=SystemClock.elapsedRealtime();
        if(!active || busy || now<next)return;
        do{next+=interval;}while(next<=now);
        status.setText((now-start)/1000+" 秒  ·  "+frames+" 帧  ·  录制后计算位姿");
        Bitmap snapshot=view.getBitmap(height,width);
        if(snapshot==null)return;
        busy=true;
        io.post(()->{
            File f=new File(dir,String.format(Locale.ROOT,"frame_%04d.jpg",frames));
            if(FrameExtractor.write(snapshot,f,width)==1)frames++;
            else f.delete();
            busy=false;
        });
    }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture t){return true;}
    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture t,int w,int h){}

    private void end(boolean save,boolean fallback){
        if(closed)return;
        closed=true;
        if(session!=null)session.close();
        if(active)try{recorder.stop();}catch(RuntimeException failure){save=false;}
        active=false;
        if(device!=null)device.close();
        if(recorder!=null)recorder.release();
        if(display!=null)display.release();
        boolean keep=save && video!=null && video.length()>0;
        io.post(()->{
            if(!keep){
                if(video!=null)video.delete();
                if(dir!=null){
                    File[] files=dir.listFiles();
                    if(files!=null)for(File f:files)f.delete();
                    dir.delete();
                }
            }
            main.post(()->{
                if(keep){
                    try {
                        JSONObject item=new JSONObject().put("rel",video.getName()).put("kind","video")
                            .put("durationMs",SystemClock.elapsedRealtime()-start).put("bytes",video.length())
                            .put("thumb","/thumb?p="+video.getName());
                        setResult(RESULT_OK,new Intent().putExtra("item",item.toString()));
                    }catch(Exception ignored){setResult(RESULT_CANCELED);}
                }else setResult(fallback?RESULT_FIRST_USER:RESULT_CANCELED);
                finish();
            });
        });
        worker.quitSafely();
    }
    @Override public void onBackPressed(){end(false,false);}
    @Override protected void onPause(){if(!closed)end(false,false);super.onPause();}
}
