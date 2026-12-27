package com.jubinganga.timeshiftmirror;

import android.Manifest;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Shows the camera full screen, delayed by a user-chosen number of seconds.
 * Frames go into a native ring buffer (jni/timeshiftmirror.c); a render thread asks
 * the buffer for "the frame from N seconds ago" and the view draws it.
 */
public class MainActivity extends Activity {
    private static final String TAG = "TimeshiftMirror";

    private static final int MAX_DELAY_S = 60;
    /** Upper limit for preview frame memory; resolution/fps are lowered to fit. */
    private static final long BUDGET_BYTES = 128L << 20;
    private static final int MAX_PREVIEW_AREA = 640 * 480;
    /** Frame rates kept in the buffer, best first. */
    private static final int[] TARGET_FPS = {15, 10, 5};

    private static final int[] ORIENT_MODES = {
        ActivityInfo.SCREEN_ORIENTATION_SENSOR,
        ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE,
        ActivityInfo.SCREEN_ORIENTATION_PORTRAIT,
        ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE,
        ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT,
    };
    private static final String[] ORIENT_NAMES = {
        "Auto", "Landscape", "Portrait", "Landscape flipped", "Portrait flipped",
    };

    // ---- settings (persisted) -------------------------------------------
    private SharedPreferences prefs;
    private int delaySec = 10;
    private int cameraIndex = 0;
    private int orientMode = 0;
    private int extraRot = 0;       // manual rotation on top of the automatic one
    private boolean mirror = false;
    private boolean fill = false;   // false = fit (black bars), true = fill (crop)
    private boolean askedForCamera; // the permission dialog is shown at most once per launch

    // ---- camera / pipeline state ----------------------------------------
    private Camera camera;
    private SurfaceTexture dummyTexture;
    private int camOrientation;
    private boolean camFront;
    private int prevW, prevH, prevFps;
    private long lastPushNs;
    private volatile boolean running;
    private Thread renderThread;
    private final Bitmap[] bitmaps = new Bitmap[3];
    private volatile Bitmap shown;

    // ---- views ----------------------------------------------------------
    private VideoView video;
    private TextView status;
    private LinearLayout panel;
    private TextView delayLabel;
    private SeekBar seek;
    private Button btnCamera, btnOrient, btnRotate, btnMirror, btnFit;
    private volatile boolean panelVisible = true;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        prefs = getSharedPreferences("timeshiftmirror", MODE_PRIVATE);
        delaySec = clamp(prefs.getInt("delay", 10), 1, MAX_DELAY_S);
        cameraIndex = prefs.getInt("camera", 0);
        orientMode = clamp(prefs.getInt("orient", 0), 0, ORIENT_MODES.length - 1);
        extraRot = prefs.getInt("rot", 0);
        mirror = prefs.getBoolean("mirror", false);
        fill = prefs.getBoolean("fill", false);

        buildUi();
        setRequestedOrientation(ORIENT_MODES[orientMode]);
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUi();
        if (!hasCameraPermission()) return;
        startCamera();
    }

    /**
     * Android 6+ (API 23) makes CAMERA a runtime permission for apps that target
     * it; older systems grant it at install time. The permission dialog pauses and
     * resumes this activity, so onResume() simply checks again afterwards.
     */
    private boolean hasCameraPermission() {
        if (Build.VERSION.SDK_INT < 23) return true;
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            return true;
        }
        if (!askedForCamera) {
            askedForCamera = true;
            requestPermissions(new String[] { Manifest.permission.CAMERA }, 1);
        } else {
            setStatusText("Camera permission denied. Allow it in the system settings for this app.");
        }
        return false;
    }

    @Override
    protected void onPause() {
        stopCamera();
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideSystemUi();
    }

    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
            | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
            | View.SYSTEM_UI_FLAG_FULLSCREEN
            | View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY);
    }

    // =====================================================================
    // UI
    // =====================================================================

    private int dp(int v) {
        return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
    }

    private Button makeButton(final Runnable onClick) {
        Button btn = new Button(this);
        btn.setAllCaps(false);
        btn.setTextSize(13);
        btn.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { onClick.run(); }
        });
        return btn;
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private void buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        video = new VideoView();
        video.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setPanelVisible(!panelVisible); }
        });
        root.addView(video, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT));

        status = new TextView(this);
        status.setTextColor(Color.WHITE);
        status.setTextSize(14);
        status.setShadowLayer(4, 0, 0, Color.BLACK);
        status.setPadding(dp(12), dp(8), dp(12), dp(8));
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.START);
        root.addView(status, sp);

        panel = new LinearLayout(this);
        panel.setOrientation(LinearLayout.VERTICAL);
        panel.setBackgroundColor(0xCC000000);
        panel.setPadding(dp(12), dp(8), dp(12), dp(8));

        LinearLayout r1 = row();
        delayLabel = new TextView(this);
        delayLabel.setTextColor(Color.WHITE);
        delayLabel.setTextSize(16);
        delayLabel.setMinWidth(dp(110));
        r1.addView(delayLabel);
        seek = new SeekBar(this);
        seek.setMax(MAX_DELAY_S - 1);          // progress 0..59  ->  1..60 s
        seek.setProgress(delaySec - 1);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar s, int p, boolean user) {
                updateDelayLabel(p + 1);
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {
                delaySec = s.getProgress() + 1;
                prefs.edit().putInt("delay", delaySec).apply();
                startCamera();                 // buffer size depends on the delay
            }
        });
        r1.addView(seek, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        panel.addView(r1);

        LinearLayout r2 = row();
        btnCamera = makeButton(new Runnable() { @Override public void run() { nextCamera(); } });
        btnOrient = makeButton(new Runnable() { @Override public void run() { nextOrientation(); } });
        btnRotate = makeButton(new Runnable() { @Override public void run() { nextRotation(); } });
        btnMirror = makeButton(new Runnable() { @Override public void run() { toggleMirror(); } });
        btnFit    = makeButton(new Runnable() { @Override public void run() { toggleFit(); } });
        Button[] all = {btnCamera, btnOrient, btnRotate, btnMirror, btnFit};
        for (Button x : all) {
            r2.addView(x, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        }
        panel.addView(r2);

        FrameLayout.LayoutParams pp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM);
        root.addView(panel, pp);

        updateDelayLabel(delaySec);
        refreshButtonLabels();
        setContentView(root);
    }

    private void setPanelVisible(boolean visible) {
        panelVisible = visible;
        panel.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private void updateDelayLabel(int s) {
        delayLabel.setText("Delay: " + s + " s");
    }

    private void refreshButtonLabels() {
        int n = Math.max(1, Camera.getNumberOfCameras());
        btnCamera.setText("Camera " + (cameraIndex + 1) + "/" + n
            + (camFront ? " (front)" : ""));
        btnOrient.setText("Screen: " + ORIENT_NAMES[orientMode]);
        btnRotate.setText("Rotate: " + extraRot + "\u00b0");
        btnMirror.setText("Mirror: " + (mirror ? "on" : "off"));
        btnFit.setText(fill ? "Fill" : "Fit");
    }

    private void nextCamera() {
        int n = Camera.getNumberOfCameras();
        if (n < 1) return;
        cameraIndex = (cameraIndex + 1) % n;
        Camera.CameraInfo info = new Camera.CameraInfo();
        Camera.getCameraInfo(cameraIndex, info);
        mirror = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT;   // selfie view by default
        prefs.edit().putInt("camera", cameraIndex).putBoolean("mirror", mirror).apply();
        startCamera();
    }

    private void nextOrientation() {
        orientMode = (orientMode + 1) % ORIENT_MODES.length;
        prefs.edit().putInt("orient", orientMode).apply();
        setRequestedOrientation(ORIENT_MODES[orientMode]);
        refreshButtonLabels();
    }

    private void nextRotation() {
        extraRot = (extraRot + 90) % 360;
        prefs.edit().putInt("rot", extraRot).apply();
        refreshButtonLabels();
        video.postInvalidate();
    }

    private void toggleMirror() {
        mirror = !mirror;
        prefs.edit().putBoolean("mirror", mirror).apply();
        refreshButtonLabels();
        video.postInvalidate();
    }

    private void toggleFit() {
        fill = !fill;
        prefs.edit().putBoolean("fill", fill).apply();
        refreshButtonLabels();
        video.postInvalidate();
    }

    // =====================================================================
    // Video view
    // =====================================================================

    private int screenRotationDegrees() {
        switch (getWindowManager().getDefaultDisplay().getRotation()) {
            case android.view.Surface.ROTATION_90:  return 90;
            case android.view.Surface.ROTATION_180: return 180;
            case android.view.Surface.ROTATION_270: return 270;
            default: return 0;
        }
    }

    /** Clockwise rotation that makes the camera image upright on screen. */
    private int imageRotation() {
        int deg = screenRotationDegrees();
        int rot = camFront ? (camOrientation + deg) % 360
                           : (camOrientation - deg + 360) % 360;
        return (rot + extraRot) % 360;
    }

    private final class VideoView extends View {
        private final Matrix matrix = new Matrix();
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);

        VideoView() {
            super(MainActivity.this);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            canvas.drawColor(Color.BLACK);
            Bitmap b = shown;
            if (b == null) return;

            int bw = b.getWidth(), bh = b.getHeight();
            int rot = imageRotation();
            boolean swap = (rot % 180) != 0;
            float rw = swap ? bh : bw, rh = swap ? bw : bh;
            float sx = getWidth() / rw, sy = getHeight() / rh;
            float s = fill ? Math.max(sx, sy) : Math.min(sx, sy);

            matrix.reset();
            matrix.postTranslate(-bw / 2f, -bh / 2f);
            matrix.postRotate(rot);
            if (mirror) matrix.postScale(-1f, 1f);
            matrix.postScale(s, s);
            matrix.postTranslate(getWidth() / 2f, getHeight() / 2f);
            canvas.drawBitmap(b, matrix, paint);
        }
    }

    // =====================================================================
    // Camera + render thread
    // =====================================================================

    private void startCamera() {
        stopCamera();
        shown = null;

        int n = Camera.getNumberOfCameras();
        if (n == 0) {
            setStatusText("No camera found");
            return;
        }
        if (cameraIndex >= n) cameraIndex = 0;

        try {
            camera = Camera.open(cameraIndex);
        } catch (RuntimeException e) {
            camera = null;
            setStatusText("Cannot open the camera: " + e.getMessage());
            return;
        }

        Camera.CameraInfo info = new Camera.CameraInfo();
        Camera.getCameraInfo(cameraIndex, info);
        camOrientation = info.orientation;
        camFront = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT;
        refreshButtonLabels();

        try {
            Camera.Parameters p = camera.getParameters();
            int[] range = chooseFormat(p);     // sets prevW/prevH/prevFps
            p.setPreviewSize(prevW, prevH);
            p.setPreviewFormat(ImageFormat.NV21);
            if (range != null) {
                try {
                    p.setPreviewFpsRange(range[0], range[1]);
                } catch (RuntimeException ignored) { }
            }
            List<String> focus = p.getSupportedFocusModes();
            if (focus != null && focus.contains(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO)) {
                p.setFocusMode(Camera.Parameters.FOCUS_MODE_CONTINUOUS_VIDEO);
            }
            camera.setParameters(p);

            // The driver may have adjusted the size; read back what it really uses.
            Camera.Size ps = camera.getParameters().getPreviewSize();
            prevW = ps.width;
            prevH = ps.height;

            int capacity = (delaySec + 2) * prevFps + 2;
            int rc = Native.nInit(prevW, prevH, capacity);
            if (rc != 0) {
                setStatusText("Not enough memory for a " + delaySec + " s delay (" + rc + ")");
                releaseCamera();
                return;
            }
            for (int i = 0; i < bitmaps.length; i++) {
                bitmaps[i] = Bitmap.createBitmap(prevW, prevH, Bitmap.Config.ARGB_8888);
            }

            int bufSize = prevW * prevH * ImageFormat.getBitsPerPixel(ImageFormat.NV21) / 8;
            for (int i = 0; i < 3; i++) camera.addCallbackBuffer(new byte[bufSize]);
            // Keep ~prevFps frames/s; 10% tolerance so a 30 fps camera gives every 2nd frame at 15.
            final long minGapNs = 1000000000L / prevFps * 9 / 10;
            lastPushNs = 0;
            camera.setPreviewCallbackWithBuffer(new Camera.PreviewCallback() {
                @Override public void onPreviewFrame(byte[] data, Camera cam) {
                    long t = System.nanoTime();
                    if (t - lastPushNs >= minGapNs) {
                        lastPushNs = t;
                        Native.nPush(data);
                    }
                    cam.addCallbackBuffer(data);
                }
            });
            dummyTexture = new SurfaceTexture(10);
            camera.setPreviewTexture(dummyTexture);
            camera.startPreview();
        } catch (Exception e) {
            Log.e(TAG, "camera setup failed", e);
            setStatusText("Camera setup failed: " + e);
            releaseCamera();
            Native.nRelease();
            return;
        }

        Log.i(TAG, "camera " + cameraIndex + " " + (camFront ? "front" : "back")
            + " orientation=" + camOrientation + " preview=" + prevW + "x" + prevH
            + "@" + prevFps + " delay=" + delaySec + "s");

        running = true;
        renderThread = new Thread(new Runnable() {
            @Override public void run() { renderLoop(); }
        }, "timeshiftmirror-render");
        renderThread.start();
    }

    /**
     * Pick the preview size and fps range. Prefers ~15 fps and as many pixels as
     * fit in BUDGET_BYTES for (delay + 2 s) of frames, up to 640x480.
     */
    private int[] chooseFormat(Camera.Parameters p) {
        List<Camera.Size> sizes = new ArrayList<Camera.Size>(p.getSupportedPreviewSizes());
        Collections.sort(sizes, new Comparator<Camera.Size>() {
            @Override public int compare(Camera.Size a, Camera.Size b) {
                return b.width * b.height - a.width * a.height;   // largest first
            }
        });
        List<Camera.Size> usable = new ArrayList<Camera.Size>();
        for (Camera.Size s : sizes) {
            if (s.width * s.height <= MAX_PREVIEW_AREA && (s.width % 2) == 0 && (s.height % 2) == 0) {
                usable.add(s);
            }
        }
        if (usable.isEmpty()) usable.add(sizes.get(sizes.size() - 1));   // smallest

        // prevFps is the rate frames are *kept* at; the camera may run faster and
        // the extra frames are dropped in the preview callback.
        int seconds = delaySec + 2;
        for (int fps : TARGET_FPS) {
            for (Camera.Size s : usable) {
                long need = (long) seconds * fps * (s.width * s.height * 3L / 2);
                if (need <= BUDGET_BYTES) {
                    prevW = s.width;
                    prevH = s.height;
                    prevFps = fps;
                    return pickRange(p, fps);
                }
            }
        }
        // Nothing fits: smallest picture at the slowest rate.
        Camera.Size smallest = usable.get(usable.size() - 1);
        prevW = smallest.width;
        prevH = smallest.height;
        prevFps = TARGET_FPS[TARGET_FPS.length - 1];
        return pickRange(p, prevFps);
    }

    /** The camera fps range just fast enough for `fps` (steadiest one if several). */
    private static int[] pickRange(Camera.Parameters p, int fps) {
        List<int[]> ranges = p.getSupportedPreviewFpsRange();
        if (ranges == null || ranges.isEmpty()) return null;
        int[] best = null;
        for (int[] r : ranges) {
            if (r[1] < fps * 1000) continue;                 // can never reach the target
            if (best == null || r[1] < best[1] || (r[1] == best[1] && r[0] > best[0])) best = r;
        }
        if (best == null) {                                   // all slower: take the fastest
            best = ranges.get(0);
            for (int[] r : ranges) if (r[1] > best[1]) best = r;
        }
        return best;
    }

    private void renderLoop() {
        final long delayMs = delaySec * 1000L;
        final int sleepMs = Math.max(8, 1000 / (2 * Math.max(1, prevFps)));
        int idx = 0;
        int lastAge = 0;
        long lastStatus = 0;
        long drawn = 0, drawnSince = SystemClock.uptimeMillis();
        long convertNs = 0, converts = 0;

        while (running) {
            Bitmap b = bitmaps[idx];
            long t0 = System.nanoTime();
            int r = (b == null) ? -1 : Native.nRender(b, delayMs);
            if (r > 0) {
                convertNs += System.nanoTime() - t0;
                converts++;
                shown = b;
                idx = (idx + 1) % bitmaps.length;
                lastAge = r;
                drawn++;
                video.postInvalidate();
            }

            long now = SystemClock.uptimeMillis();
            if (now - lastStatus >= 300) {
                lastStatus = now;
                String msg;
                if (r < 0 && lastAge == 0) {
                    msg = String.format(Locale.US, "Filling buffer: %.1f / %d s",
                        Native.nBufferedMs() / 1000f, delaySec);
                } else {
                    msg = String.format(Locale.US, "Delay %d s \u2022 showing %.1f s ago \u2022 %dx%d @%d",
                        delaySec, lastAge / 1000f, prevW, prevH, prevFps);
                }
                setStatusText(msg);
            }
            if (now - drawnSince >= 5000) {
                Log.i(TAG, "shown fps=" + String.format(Locale.US, "%.1f", drawn * 1000f / (now - drawnSince))
                    + " frameAge=" + lastAge + "ms (wanted " + delayMs + "ms)"
                    + " convert=" + (converts == 0 ? 0 : convertNs / converts / 1000) + "us");
                drawn = 0;
                drawnSince = now;
                convertNs = 0;
                converts = 0;
            }
            SystemClock.sleep(sleepMs);
        }
    }

    private void setStatusText(final String msg) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                status.setText(msg);
                status.setVisibility(panelVisible || shown == null ? View.VISIBLE : View.GONE);
            }
        });
    }

    private void releaseCamera() {
        if (camera != null) {
            camera.setPreviewCallbackWithBuffer(null);
            try { camera.stopPreview(); } catch (RuntimeException ignored) { }
            camera.release();
            camera = null;
        }
        if (dummyTexture != null) {
            dummyTexture.release();
            dummyTexture = null;
        }
    }

    private void stopCamera() {
        releaseCamera();                       // no more frames after this
        running = false;
        if (renderThread != null) {
            try { renderThread.join(1000); } catch (InterruptedException ignored) { }
            renderThread = null;
        }
        Native.nRelease();
        for (int i = 0; i < bitmaps.length; i++) bitmaps[i] = null;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
