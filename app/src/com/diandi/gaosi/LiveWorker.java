package com.diandi.gaosi;

import android.content.Context;
import android.os.Build;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import java.io.*;
import java.util.concurrent.*;

/** Only completed JPEG + pose pairs cross this boundary. Never queue camera buffers. */
final class LiveWorker implements Runnable {
    private final ArrayBlockingQueue<String> queue = new ArrayBlockingQueue<>(1);
    private final File dir, bin;
    private final PowerManager power;
    private volatile boolean done, abort;
    private volatile Process process;
    private volatile android.graphics.Bitmap thumbnail;
    android.graphics.Bitmap thumbnail() { return thumbnail; }
    private volatile String status = "等待视差";
    private volatile long next;
    private final Thread thread;
    private static volatile LiveWorker latest;

    LiveWorker(Context ctx, File dir) {
        this.dir = dir;
        bin = new File(EngineProbe.libDir(ctx), "liblive.so");
        power = (PowerManager)ctx.getSystemService(Context.POWER_SERVICE);
        thread = new Thread(this, "live-stereo");
        latest = this;
        thread.start();
    }

    static boolean hot(PowerManager pm) {
        return Build.VERSION.SDK_INT >= 29 && pm != null &&
                pm.getCurrentThermalStatus() >= PowerManager.THERMAL_STATUS_MODERATE;
    }

    void offer(File jpeg) {
        if (!done && SystemClock.elapsedRealtime() >= next) queue.offer(jpeg.getName());
    }

    String status() { return status; }

    void finish(boolean keep) {
        abort = !keep;
        done = true;
        if (abort) {
            queue.clear();
            Process p = process;
            if (p != null) p.destroy();
        }
    }

    static void drain(File dir) throws InterruptedException {
        LiveWorker w = latest;
        if (w == null || !dir.equals(w.dir)) return;
        w.thread.join(1200);
        if (w.thread.isAlive()) w.finish(false);
    }

    @Override public void run() {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_BACKGROUND);
        try {
            if (!EngineProbe.ready(bin) || abort) throw new IOException("live unavailable");
            Process p = new ProcessBuilder(bin.getPath(), "--stream").directory(dir).start();
            process = p;
            if (abort) return;
            try (DataInputStream reader = new DataInputStream(new BufferedInputStream(p.getInputStream()));
                 BufferedWriter writer = new BufferedWriter(new OutputStreamWriter(p.getOutputStream()))) {
                while (!abort && (!done || !queue.isEmpty())) {
                    String file = queue.poll(100, TimeUnit.MILLISECONDS);
                    if (file == null) continue;
                    if (hot(power)) {
                        status = "温度偏高，暂停实时融合";
                        continue;
                    }
                    writer.write(file);
                    writer.newLine();
                    writer.flush();
                    String line = reader.readLine();
                    if (line == null) throw new EOFException();
                    String[] fields = line.split(" ");
                    long ms = Long.parseLong(fields[2]);
                    int size = Integer.parseInt(fields[3]);
                    if (size < 0 || size > 131072) throw new IOException("invalid preview size");
                    if (size > 0) {
                        byte[] data = new byte[size];
                        reader.readFully(data);
                        thumbnail = android.graphics.BitmapFactory.decodeByteArray(data, 0, size);
                    }
                    next = SystemClock.elapsedRealtime() + Math.min(1500, ms * 2);
                    status = "深度 " + fields[0] + " 对 · 已验证 " + fields[1] + " 点 · " + ms + " ms";
                }
                writer.flush();
                p.getOutputStream().close(); // EOF finalizes a single atomic cache
                if (p.waitFor() != 0) throw new IOException("live process exited");
            }
        } catch (Exception e) {
            if (!abort) Log.w("Live", "using offline initialization", e);
            status = "已切回常规录制";
        } finally {
            done = true;
            if (process != null) process.destroy();
            new File(dir, "live.tmp").delete();
            if (abort) new File(dir, "live.bin").delete();
            if (latest == this) latest = null;
        }
    }
}
