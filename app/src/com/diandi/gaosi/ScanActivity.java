package com.diandi.gaosi;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.*;
import android.media.Image;
import android.opengl.*;
import android.os.*;
import android.view.*;
import android.widget.*;
import com.google.ar.core.*;
import com.google.ar.core.exceptions.NotYetAvailableException;
import java.io.*;
import java.nio.*;
import java.util.Locale;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.opengles.GL10;
import org.json.JSONObject;
import static android.opengl.GLES20.*;

public final class ScanActivity extends Activity implements GLSurfaceView.Renderer, SensorEventListener {
    private GLSurfaceView preview;
    private TextView info;
    private Session session;
    private SensorManager sensors;
    private Anchor origin;
    private LiveWorker live;
    private ImageView splats;
    private File video,dir;
    private volatile float heading=Float.NaN;
    private float[] gravity,magnetic;
    private final float[] rotation=new float[9];
    private volatile boolean stopped;
    private long start,interval,next,ui;
    private int count,program,tex;
    private final float[] quad={-1,-1,1,-1,-1,1,1,1}, uv=new float[8];
    private final FloatBuffer vertices=buffer(), coords=buffer();
    private static FloatBuffer buffer(){return ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer();}

    @Override public void onCreate(Bundle state){
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        interval=(long)(V2.interval(getIntent().getIntExtra("frequency",2))*1e9);
        if(checkSelfPermission(Manifest.permission.CAMERA)!=PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[]{Manifest.permission.CAMERA},3);
        else begin();
    }

    @Override public void onRequestPermissionsResult(int code,String[] permissions,int[] grants){
        super.onRequestPermissionsResult(code,permissions,grants);
        if(grants.length>0 && grants[0]==PackageManager.PERMISSION_GRANTED)begin();
        else {Toast.makeText(this,"录制需要相机权限",Toast.LENGTH_SHORT).show();finish();}
    }

    private void begin(){
        try{
            session=new Session(this);
            CameraConfig chosen=session.getCameraConfig();
            for(CameraConfig cfg:session.getSupportedCameraConfigs()){
                int w=cfg.getImageSize().getWidth();
                if(cfg.getFacingDirection()==CameraConfig.FacingDirection.BACK &&
                    w<=1920 && w>chosen.getImageSize().getWidth())chosen=cfg;
            }
            session.setCameraConfig(chosen);
            Config config=new Config(session);
            config.setPlaneFindingMode(Config.PlaneFindingMode.DISABLED);
            config.setLightEstimationMode(Config.LightEstimationMode.DISABLED);
            config.setFocusMode(Config.FocusMode.AUTO);
            session.configure(config);
            video=new File(MediaImport.dir(this),"src_"+System.currentTimeMillis()+".mp4");
            dir=new File(video.getPath()+".scan");
            if(!dir.mkdir())throw new IOException("无法创建录制目录");
            session.startRecording(new RecordingConfig(session).setMp4DatasetUri(android.net.Uri.fromFile(video)).setAutoStopOnPause(true));
            session.resume();
            sensors=(SensorManager)getSystemService(SENSOR_SERVICE);
            Sensor sensor=sensors.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR);
            if(sensor!=null)sensors.registerListener(this,sensor,SensorManager.SENSOR_DELAY_UI);
            else for(int type:new int[]{Sensor.TYPE_ACCELEROMETER,Sensor.TYPE_MAGNETIC_FIELD}){
                Sensor fallback=sensors.getDefaultSensor(type);
                if(fallback!=null)sensors.registerListener(this,fallback,SensorManager.SENSOR_DELAY_UI);
            }
            if(getIntent().getBooleanExtra("live",false))live=new LiveWorker(this,dir);
            FrameLayout screen=new FrameLayout(this);
            preview=new GLSurfaceView(this);
            preview.setEGLContextClientVersion(2);
            preview.setRenderer(this);
            screen.addView(preview);
            info=new TextView(this);
            info.setText("正在录制 · 请缓慢移动手机建立跟踪");
            info.setTextColor(0xffffffff);
            info.setBackgroundColor(0xaa111827);
            info.setGravity(Gravity.CENTER);
            info.setPadding(16,36,16,36);
            screen.addView(info,new FrameLayout.LayoutParams(-1,-2,Gravity.TOP));
            if(live!=null){
                splats=new ImageView(this);
                splats.setContentDescription("高斯融合预览");
                splats.setScaleType(ImageView.ScaleType.FIT_CENTER);
                try{
                    android.hardware.camera2.CameraManager mgr=(android.hardware.camera2.CameraManager)getSystemService(CAMERA_SERVICE);
                    Integer angle=mgr.getCameraCharacteristics(chosen.getCameraId())
                        .get(android.hardware.camera2.CameraCharacteristics.SENSOR_ORIENTATION);
                    if(angle!=null)splats.setRotation(angle-getWindowManager().getDefaultDisplay().getRotation()*90);
                }catch(Exception ignored){}
                int side=Math.round(132*getResources().getDisplayMetrics().density);
                FrameLayout.LayoutParams inset=new FrameLayout.LayoutParams(side,side,Gravity.TOP|Gravity.END);
                inset.setMargins(0,Math.round(100*getResources().getDisplayMetrics().density),16,0);
                screen.addView(splats,inset);
            }
            Button stop=new Button(this);
            stop.setText("结束录制并重建");
            stop.setOnClickListener(v->finishScan(true,false));
            FrameLayout.LayoutParams lp=new FrameLayout.LayoutParams(-1,-2,Gravity.BOTTOM);
            lp.setMargins(48,0,48,96);
            screen.addView(stop,lp);
            setContentView(screen);
            start=SystemClock.elapsedRealtime();
            stop.postDelayed(()->finishScan(true,false),60000);
        } catch(Exception | LinkageError unavailable){
            android.util.Log.w("Scan","AR unavailable",unavailable);
            finishScan(false,true);
        }
    }

    @Override public void onSensorChanged(SensorEvent e){
        if(e.sensor.getType()==Sensor.TYPE_ROTATION_VECTOR)
            SensorManager.getRotationMatrixFromVector(rotation,e.values);
        else {
            if(e.sensor.getType()==Sensor.TYPE_ACCELEROMETER)gravity=e.values.clone();
            if(e.sensor.getType()==Sensor.TYPE_MAGNETIC_FIELD)magnetic=e.values.clone();
            if(gravity==null || magnetic==null || !SensorManager.getRotationMatrix(rotation,null,gravity,magnetic))return;
        }
        // Project the rear camera's -Z axis into the horizontal east/north plane.
        if(Math.hypot(rotation[2],rotation[5])>0.05)
            heading=(float)((Math.toDegrees(Math.atan2(-rotation[2],-rotation[5]))+360)%360);
    }
    @Override public void onAccuracyChanged(Sensor s,int value){}

    private int shader(int type,String src){
        int id=glCreateShader(type);
        glShaderSource(id,src);glCompileShader(id);
        return id;
    }
    @Override public void onSurfaceCreated(GL10 unused,EGLConfig cfg){
        int[] id=new int[1];
        glGenTextures(1,id,0);tex=id[0];
        int target=GLES11Ext.GL_TEXTURE_EXTERNAL_OES;
        glBindTexture(target,tex);
        glTexParameteri(target,GL_TEXTURE_MIN_FILTER,GL_LINEAR);
        glTexParameteri(target,GL_TEXTURE_MAG_FILTER,GL_LINEAR);
        program=glCreateProgram();
        glAttachShader(program,shader(GL_VERTEX_SHADER,"attribute vec2 p,t; varying vec2 v; void main(){v=t;gl_Position=vec4(p,0.,1.);}"));
        glAttachShader(program,shader(GL_FRAGMENT_SHADER,"#extension GL_OES_EGL_image_external : require\nprecision mediump float; varying vec2 v; uniform samplerExternalOES cam; void main(){gl_FragColor=texture2D(cam,v);}"));
        glBindAttribLocation(program,0,"p");glBindAttribLocation(program,1,"t");glLinkProgram(program);
        vertices.put(quad).rewind();
        session.setCameraTextureName(tex);
    }
    @Override public void onSurfaceChanged(GL10 unused,int w,int h){
        glViewport(0,0,w,h);
        session.setDisplayGeometry(getWindowManager().getDefaultDisplay().getRotation(),w,h);
    }
    @Override public void onDrawFrame(GL10 unused){
        if(stopped)return;
        try{
            Frame frame=session.update();
            if(frame.getTimestamp()==0)return;
            frame.transformCoordinates2d(Coordinates2d.OPENGL_NORMALIZED_DEVICE_COORDINATES,quad,Coordinates2d.TEXTURE_NORMALIZED,uv);
            coords.rewind();coords.put(uv).rewind();
            glUseProgram(program);glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES,tex);
            glVertexAttribPointer(0,2,GL_FLOAT,false,0,vertices);
            glVertexAttribPointer(1,2,GL_FLOAT,false,0,coords);
            glEnableVertexAttribArray(0);glEnableVertexAttribArray(1);
            glDrawArrays(GL_TRIANGLE_STRIP,0,4);
            com.google.ar.core.Camera cam=frame.getCamera();
            boolean tracked=cam.getTrackingState()==TrackingState.TRACKING;
            if(tracked && origin==null)origin=session.createAnchor(cam.getPose());
            tracked=tracked && origin.getTrackingState()==TrackingState.TRACKING;
            if(!tracked && count>0 && !new File(dir,"lost").exists()){
                new File(dir,"lost").createNewFile();
                if(live!=null){live.finish(false);live=null;}
            }
            if(tracked && frame.getTimestamp()>=next){
                try(Image image=frame.acquireCameraImage()){
                    if(Math.abs(image.getTimestamp()-frame.getTimestamp())>20000000L)throw new NotYetAvailableException();
                    File jpeg=new File(dir,String.format(Locale.ROOT,"frame_%04d.jpg",count));
                    V2.jpeg(image,jpeg);
                    ScanData.save(dir,jpeg,frame,origin,heading);
                    if(live!=null)live.offer(jpeg);
                    if(next==0)next=frame.getTimestamp();
                    do {next+=interval;}while(next<=frame.getTimestamp());
                    count++;
                } catch(NotYetAvailableException wait){return;}
            }
            long now=SystemClock.elapsedRealtime();
            if(now-ui>=300){
                ui=now;
                String line=(now-start)/1000+" 秒  ·  "+count+" 帧  ·  "+
                    (tracked?"跟踪中":"缓慢移动以恢复跟踪")+(Float.isNaN(heading)?"":"  "+Math.round(heading)+"°")+
                    (live==null?"":"\n"+live.status());
                android.graphics.Bitmap image=live==null?null:live.thumbnail();
                runOnUiThread(()->{
                    info.setText(line);
                    if(splats!=null)splats.setImageBitmap(image);
                });
            }
        } catch(Exception failure){
            android.util.Log.w("Scan","capture",failure);
            runOnUiThread(()->finishScan(false,true));
        }
    }

    private void finishScan(boolean keep,boolean fallback){
        if(stopped)return;
        stopped=true;
        if(preview!=null)preview.onPause();
        if(live!=null)live.finish(keep);
        if(sensors!=null)sensors.unregisterListener(this);
        if(session!=null){
            try{session.stopRecording();}catch(Exception ignored){}
            if(origin!=null)origin.detach();
            try{session.pause();}catch(Exception ignored){}
            session.close();
        }
        if(keep && video!=null && video.length()>0){
            try{
                JSONObject item=new JSONObject().put("rel",video.getName()).put("bytes",video.length())
                    .put("kind","video").put("durationMs",SystemClock.elapsedRealtime()-start)
                    .put("thumb","/thumb?p="+video.getName());
                setResult(RESULT_OK,new Intent().putExtra("item",item.toString()));
            }catch(Exception ignored){setResult(RESULT_CANCELED);}
        }else{
            if(dir!=null && dir.isDirectory()){
                File[] files=dir.listFiles();
                if(files!=null)for(File f:files)f.delete();
                dir.delete();
            }
            if(video!=null)video.delete();
            if(fallback){
                startActivity(new Intent(this,LocalRecorder.class)
                    .putExtra("frequency",getIntent().getIntExtra("frequency",2))
                    .addFlags(Intent.FLAG_ACTIVITY_FORWARD_RESULT));
            }else setResult(RESULT_CANCELED);
        }
        finish();
    }
    @Override public void onBackPressed(){finishScan(false,false);}
    @Override protected void onPause(){
        if(session!=null && !stopped)finishScan(false,false);
        super.onPause();
    }
}
