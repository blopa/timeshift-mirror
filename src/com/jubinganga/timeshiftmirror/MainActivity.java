package com.jubinganga.timeshiftmirror;

import android.Manifest;
import android.app.Activity;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.SurfaceTexture;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.hardware.Camera;
import android.os.Build;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;
import android.view.Gravity;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.SeekBar;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Shows the camera full screen, delayed by a user-chosen number of seconds.
 * Frames go into a native ring buffer (jni/timeshiftmirror.c); a render thread asks
 * the buffer for "the frame from N seconds ago" and the view draws it. An optional
 * small live view in the top right draws the newest frame from the same buffer.
 * A {@link ClipRecorder} also keeps a compressed copy with sound, from which the
 * last minute up to what is on screen can be saved as a video.
 */
public class MainActivity extends Activity {
    private static final String TAG = "TimeshiftMirror";

    private static final int MAX_DELAY_S = 60;
    /** Upper limit for preview frame memory; resolution/fps are lowered to fit. */
    private static final long BUDGET_BYTES = 128L << 20;
    private static final int MAX_PREVIEW_AREA = 640 * 480;
    /** Frame rates kept in the buffer, best first. */
    private static final int[] TARGET_FPS = {15, 10, 5};
    /** Longer side of the live view picture. */
    private static final int LIVE_DP = 128;
    /** Length of a saved clip. */
    private static final int CLIP_S = 60;
    /**
     * Preview frames reach us this long after they were taken; video timestamps are
     * moved back by it to line up with the sound. An estimate that varies by device.
     */
    private static final long CAMERA_LATENCY_US = 80000;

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
    private volatile boolean liveOn; // small undelayed picture in the corner
    private boolean askedForPermissions; // the permission dialog is shown at most once per launch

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
    private final Bitmap[] liveBitmaps = new Bitmap[3];  // made on first use
    private volatile Bitmap liveShown;
    private ClipRecorder recorder;              // outlives camera restarts, not a pause
    private volatile long shownAtUs;            // capture time of the frame on screen, 0 = none
    private boolean saving;

    // ---- views ----------------------------------------------------------
    private VideoView video;
    private PlatedLayout statusChip, problemCard, liveCard, panel, handle;
    private LiveView live;
    private Chevron chevron;
    private int panelHeightPx;          // last laid-out height of the open panel
    private TextView statusTitle, statusDetail, problemTitle, problemBody;
    private ProgressBar bufferBar;
    private TextView delayLabel, saveLabel;
    private PlatedLayout saveButton;
    private SeekBar seek;
    private LinearLayout controlsA, controlsB;
    private Tile tileCamera, tileOrient, tileRotate, tileMirror, tileScale, tileLive;
    private volatile boolean panelVisible = true;
    /** What the status chip / problem card currently show (UI thread only). */
    private boolean problemShown;
    private String lastReadout = "";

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
        panelVisible = prefs.getBoolean("panel", true);
        liveOn = prefs.getBoolean("live", false);

        buildUi();
        setRequestedOrientation(ORIENT_MODES[orientMode]);
    }

    @Override
    protected void onResume() {
        super.onResume();
        hideSystemUi();
        if (!checkPermissions()) return;
        startCamera();
    }

    /**
     * Android 6+ (API 23) makes these runtime permissions for apps that target it;
     * older systems grant them at install time. The permission dialog pauses and
     * resumes this activity, so onResume() simply checks again afterwards. All are
     * asked for at once: a dialog later on would pause the app and drop the clip
     * history. Only the camera is essential.
     */
    private boolean checkPermissions() {
        if (Build.VERSION.SDK_INT < 23) return true;
        List<String> missing = new ArrayList<String>();
        if (!granted(Manifest.permission.CAMERA)) missing.add(Manifest.permission.CAMERA);
        if (!granted(Manifest.permission.RECORD_AUDIO)) missing.add(Manifest.permission.RECORD_AUDIO);
        if (Build.VERSION.SDK_INT < 29 && !granted(Manifest.permission.WRITE_EXTERNAL_STORAGE)) {
            missing.add(Manifest.permission.WRITE_EXTERNAL_STORAGE);
        }
        if (!missing.isEmpty() && !askedForPermissions) {
            askedForPermissions = true;
            requestPermissions(missing.toArray(new String[0]), 1);
            return false;
        }
        if (!granted(Manifest.permission.CAMERA)) {
            showProblem("Camera permission denied",
                "Allow it in the system settings for this app.");
            return false;
        }
        return true;
    }

    private boolean granted(String permission) {
        return Build.VERSION.SDK_INT < 23
            || checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
    }

    @Override
    protected void onPause() {
        stopCamera();
        releaseRecorder();                     // nothing is recorded in the background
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

    private int dp(float v) {
        return Math.round(Scope.dp(this, v));
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private TextView text(float sp, int color, boolean display) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setIncludeFontPadding(false);
        if (display) {
            t.setTypeface(Scope.display(this));
        } else {
            t.setTypeface(Typeface.DEFAULT_BOLD);
        }
        return t;
    }

    private static LinearLayout.LayoutParams wrap() {
        return new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
    }

    private PlatedDrawable face(Scope.Tone tone, boolean plateMd, float radius, float cut,
                                String seed, boolean pressable) {
        return new PlatedDrawable(tone, dp(plateMd ? Scope.PLATE_MD : Scope.PLATE_SM),
            dp(Scope.OUTLINE), dp(radius), dp(cut), seed, pressable, -1, -1);
    }

    /** A control: a small caption over a value, lime while switched on. */
    private final class Tile {
        final PlatedLayout view;
        private final TextView caption, value;
        private final PlatedDrawable idleFace, onFace;
        private boolean active;

        Tile(String seed, final Runnable onClick) {
            view = new PlatedLayout(MainActivity.this, dp(Scope.PLATE_SM));
            idleFace = face(Scope.PAPER, false, 3, 8, seed, true);
            onFace = face(Scope.PRIMARY, false, 3, 8, seed, true);
            view.setFace(idleFace);
            view.padFace(dp(10), dp(7), dp(10), dp(7));
            view.setClickable(true);
            view.setFocusable(true);
            view.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { onClick.run(); }
            });

            caption = text(11, Scope.TEXT_SECONDARY, false);
            caption.setTypeface(Typeface.DEFAULT);
            caption.setSingleLine();
            value = text(14, Scope.TEXT_PRIMARY, true);
            value.setMaxLines(2);
            LinearLayout.LayoutParams vp = wrap();
            vp.topMargin = dp(3);
            view.addView(caption, wrap());
            view.addView(value, vp);
        }

        void set(String cap, String val, boolean on) {
            caption.setText(cap);
            value.setText(val);
            view.setContentDescription(cap + ", " + val);
            if (on != active || view.getBackground() == null) {
                active = on;
                view.setFace(on ? onFace : idleFace);
                caption.setTextColor(on ? Scope.PRIMARY.inkSoft : Scope.TEXT_SECONDARY);
                value.setTextColor(on ? Scope.PRIMARY.ink : Scope.TEXT_PRIMARY);
            }
        }
    }

    /** Rounded track with a lime fill, used by the delay slider and the buffer meter. */
    private LayerDrawable bar(float heightDp) {
        GradientDrawable track = new GradientDrawable();
        track.setColor(Scope.HAIRLINE);
        track.setCornerRadius(dp(heightDp / 2));
        track.setSize(-1, dp(heightDp));
        GradientDrawable lime = new GradientDrawable();
        lime.setColor(Scope.LIME);
        lime.setCornerRadius(dp(heightDp / 2));
        lime.setSize(-1, dp(heightDp));
        LayerDrawable layers = new LayerDrawable(new Drawable[] {
            track, new ClipDrawable(lime, Gravity.START, ClipDrawable.HORIZONTAL) });
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);
        return layers;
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

        // ---- status chip (top left) ----
        statusChip = new PlatedLayout(this, dp(Scope.PLATE_SM));
        statusChip.setFace(face(Scope.DARK, false, 3, 8, "status", false));
        statusChip.padFace(dp(12), dp(8), dp(12), dp(8));
        statusTitle = text(14, Scope.TEXT_PRIMARY, true);
        statusDetail = text(12, Scope.TEXT_SECONDARY, false);
        statusDetail.setTypeface(Typeface.DEFAULT);
        bufferBar = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        bufferBar.setIndeterminate(false);
        bufferBar.setMax(1000);
        bufferBar.setProgressDrawable(bar(6));
        statusChip.setMinimumWidth(dp(150));
        statusChip.addView(statusTitle, wrap());
        LinearLayout.LayoutParams dp1 = wrap();
        dp1.topMargin = dp(3);
        statusChip.addView(statusDetail, dp1);
        LinearLayout.LayoutParams bp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, dp(6));
        bp.topMargin = dp(8);
        statusChip.addView(bufferBar, bp);
        statusChip.setVisibility(View.GONE);   // shown by the first readout
        FrameLayout.LayoutParams sp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.START);
        sp.setMargins(dp(14), dp(14), dp(14), dp(14));
        root.addView(statusChip, sp);

        // ---- live view (top right) ----
        liveCard = new PlatedLayout(this, dp(Scope.PLATE_SM));
        liveCard.setFace(face(Scope.DARK, false, 6, 0, "live", false));
        liveCard.padFace(dp(4), dp(4), dp(4), dp(4));
        liveCard.setContentDescription("Live view");
        live = new LiveView();
        liveCard.addView(live, wrap());
        liveCard.setVisibility(View.GONE);     // shown once there is a frame
        FrameLayout.LayoutParams lvp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP | Gravity.END);
        lvp.setMargins(dp(14), dp(14), dp(14), dp(14));
        root.addView(liveCard, lvp);

        // ---- problem card (centre) ----
        problemCard = new PlatedLayout(this, dp(Scope.PLATE_MD));
        problemCard.setFace(face(Scope.PROBLEM, true, 6, 0, "problem", false));
        problemCard.padFace(dp(18), dp(16), dp(18), dp(16));
        problemTitle = text(20, Scope.TEXT_PRIMARY, true);
        problemBody = text(14, Scope.TEXT_SECONDARY, false);
        problemBody.setTypeface(Typeface.DEFAULT);
        problemBody.setMaxWidth(dp(300));
        problemBody.setLineSpacing(0, 1.1f);
        problemCard.addView(problemTitle, wrap());
        LinearLayout.LayoutParams pb = wrap();
        pb.topMargin = dp(8);
        problemCard.addView(problemBody, pb);
        problemCard.setVisibility(View.GONE);
        FrameLayout.LayoutParams cp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.CENTER);
        cp.setMargins(dp(24), dp(24), dp(24), dp(24));
        root.addView(problemCard, cp);

        // ---- control panel (bottom) ----
        panel = new PlatedLayout(this, dp(Scope.PLATE_MD));
        panel.setFace(face(Scope.DARK, true, 14, 0, "panel", false));
        panel.padFace(dp(14), dp(12), dp(14) - dp(Scope.PLATE_SM), dp(14) - dp(Scope.PLATE_SM));

        LinearLayout r1 = row();
        LinearLayout delayBlock = new LinearLayout(this);
        delayBlock.setOrientation(LinearLayout.VERTICAL);
        delayBlock.setMinimumWidth(dp(86));
        TextView delayCaption = text(11, Scope.TEXT_SECONDARY, false);
        delayCaption.setTypeface(Typeface.DEFAULT);
        delayCaption.setText("Delay");
        LinearLayout figure = new LinearLayout(this);
        figure.setOrientation(LinearLayout.HORIZONTAL);
        delayLabel = text(30, Scope.TEXT_PRIMARY, true);
        TextView unit = text(13, Scope.TEXT_SECONDARY, false);
        unit.setText(" s");
        figure.addView(delayLabel, wrap());
        figure.addView(unit, wrap());
        delayBlock.addView(delayCaption, wrap());
        delayBlock.addView(figure, wrap());
        r1.addView(delayBlock, wrap());

        seek = new SeekBar(this);
        seek.setMax(MAX_DELAY_S - 1);          // progress 0..59  ->  1..60 s
        seek.setProgress(delaySec - 1);
        seek.setProgressDrawable(bar(8));
        int thumbSize = dp(26);
        seek.setThumb(new PlatedDrawable(Scope.PRIMARY, dp(3), dp(Scope.OUTLINE), dp(8), 0, null,
            true, thumbSize, thumbSize));
        seek.setThumbOffset(thumbSize / 2);
        seek.setPadding(thumbSize / 2, 0, thumbSize / 2, 0);
        if (Build.VERSION.SDK_INT >= 21) seek.setSplitTrack(false);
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

        tileCamera = new Tile("camera", new Runnable() { @Override public void run() { nextCamera(); } });
        tileOrient = new Tile("screen", new Runnable() { @Override public void run() { nextOrientation(); } });
        tileRotate = new Tile("rotate", new Runnable() { @Override public void run() { nextRotation(); } });
        tileMirror = new Tile("mirror", new Runnable() { @Override public void run() { toggleMirror(); } });
        tileScale  = new Tile("scale",  new Runnable() { @Override public void run() { toggleFit(); } });
        tileLive   = new Tile("live",   new Runnable() { @Override public void run() { toggleLive(); } });
        controlsA = row();
        controlsB = row();
        LinearLayout.LayoutParams ca = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        ca.topMargin = dp(10);
        panel.addView(controlsA, ca);
        LinearLayout.LayoutParams cb = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        cb.topMargin = dp(4);
        panel.addView(controlsB, cb);

        saveButton = new PlatedLayout(this, dp(Scope.PLATE_SM));
        saveButton.setFace(face(Scope.PRIMARY, false, 3, 8, "save", true));
        saveButton.padFace(dp(10), dp(10), dp(10), dp(10));
        saveButton.setGravity(Gravity.CENTER);
        saveButton.setClickable(true);
        saveButton.setFocusable(true);
        saveButton.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { saveClip(); }
        });
        saveLabel = text(15, Scope.PRIMARY.ink, true);
        saveLabel.setText("Save last 1 min");
        saveButton.addView(saveLabel, wrap());
        LinearLayout.LayoutParams sv = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        sv.topMargin = dp(4);
        panel.addView(saveButton, sv);

        root.addView(panel, new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL));

        // ---- show / hide handle ----
        // Open: a pill just above the panel (chevron down). Hidden: a pill at the bottom
        // edge (chevron up), so the picture gets the whole display and the way back stays visible.
        handle = new PlatedLayout(this, dp(Scope.PLATE_SM));
        handle.setFace(face(Scope.DARK, false, 3, 8, "handle", true));
        handle.padFace(dp(22), dp(11), dp(22), dp(11));
        handle.setGravity(Gravity.CENTER);
        chevron = new Chevron(this);
        handle.addView(chevron, new LinearLayout.LayoutParams(dp(22), dp(11)));
        handle.setClickable(true);
        handle.setFocusable(true);
        handle.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) { setPanelVisible(!panelVisible); }
        });
        FrameLayout.LayoutParams hp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL);
        hp.setMargins(dp(12), dp(12), dp(12), dp(12));
        root.addView(handle, hp);
        panel.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
            @Override public void onLayoutChange(View v, int l, int t, int r, int b,
                                                 int ol, int ot, int or, int ob) {
                int h = b - t;
                if (panelVisible && h > 0 && h != panelHeightPx) {
                    panelHeightPx = h;
                    handle.setTranslationY(-(h + dp(8)));
                }
            }
        });

        layoutControls(getResources().getConfiguration().screenWidthDp);
        updateDelayLabel(delaySec);
        refreshButtonLabels();
        applyPanelState();
        setContentView(root);
    }

    /** Six controls in one row on wide screens, two rows of three on narrow ones. */
    private void layoutControls(int widthDp) {
        boolean wide = widthDp >= 560;
        int panelMargin = dp(12);
        FrameLayout.LayoutParams pp = (FrameLayout.LayoutParams) panel.getLayoutParams();
        pp.width = wide ? dp(Math.min(widthDp - 24, 680)) : FrameLayout.LayoutParams.MATCH_PARENT;
        pp.setMargins(panelMargin, panelMargin, panelMargin, panelMargin);
        panel.setLayoutParams(pp);

        controlsA.removeAllViews();
        controlsB.removeAllViews();
        Tile[] tiles = { tileCamera, tileOrient, tileRotate, tileMirror, tileScale, tileLive };
        int inFirstRow = wide ? tiles.length : 3;
        for (int i = 0; i < tiles.length; i++) {
            boolean first = i < inFirstRow;
            boolean lastInRow = first ? i == inFirstRow - 1 : i == tiles.length - 1;
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f);
            lp.rightMargin = lastInRow ? 0 : dp(4);
            (first ? controlsA : controlsB).addView(tiles[i].view, lp);
        }
        controlsB.setVisibility(wide ? View.GONE : View.VISIBLE);
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        super.onConfigurationChanged(newConfig);
        layoutControls(newConfig.screenWidthDp);
    }

    private void setPanelVisible(boolean visible) {
        panelVisible = visible;
        prefs.edit().putBoolean("panel", visible).apply();
        applyPanelState();
    }

    private void applyPanelState() {
        panel.setVisibility(panelVisible ? View.VISIBLE : View.GONE);
        chevron.setPointsUp(!panelVisible);
        handle.setContentDescription(panelVisible ? "Hide controls" : "Show controls");
        handle.setTranslationY(panelVisible ? -(panelHeightPx + dp(8)) : 0);
        applyStatusVisibility();
    }

    private void updateDelayLabel(int s) {
        delayLabel.setText(String.valueOf(s));
    }

    private void refreshButtonLabels() {
        int n = Math.max(1, Camera.getNumberOfCameras());
        boolean front = false;
        if (Camera.getNumberOfCameras() > 0) {
            Camera.CameraInfo info = new Camera.CameraInfo();
            Camera.getCameraInfo(Math.min(cameraIndex, n - 1), info);
            front = info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT;
        }
        tileCamera.set("Camera " + (cameraIndex + 1) + "/" + n, front ? "Front" : "Back", false);
        tileOrient.set("Screen", ORIENT_NAMES[orientMode], false);
        tileRotate.set("Rotate", extraRot + "\u00b0", false);
        tileMirror.set("Mirror", mirror ? "On" : "Off", mirror);
        tileScale.set("Scale", fill ? "Fill" : "Fit", fill);
        tileLive.set("Live view", liveOn ? "On" : "Off", liveOn);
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
        live.invalidate();
    }

    private void toggleMirror() {
        mirror = !mirror;
        prefs.edit().putBoolean("mirror", mirror).apply();
        refreshButtonLabels();
        video.postInvalidate();
        live.invalidate();
    }

    private void toggleFit() {
        fill = !fill;
        prefs.edit().putBoolean("fill", fill).apply();
        refreshButtonLabels();
        video.postInvalidate();
    }

    private void toggleLive() {
        liveOn = !liveOn;
        prefs.edit().putBoolean("live", liveOn).apply();
        if (!liveOn) liveShown = null;         // no stale frame when it comes back
        refreshButtonLabels();
        applyStatusVisibility();
    }

    // =====================================================================
    // Saving clips
    // =====================================================================

    /** Save the minute that ends with the frame on screen right now. */
    private void saveClip() {
        if (saving) return;
        long end = shownAtUs;
        if (recorder != null && recorder.videoFailed()) {
            toast("This device cannot record video clips");
            return;
        }
        final ClipRecorder.Clip clip = recorder == null || end == 0
            ? null : recorder.snapshot(end, CLIP_S * 1000000L);
        if (clip == null) {
            toast("Nothing on screen to save yet");
            return;
        }
        setSaving(true);
        new Thread(new Runnable() {
            @Override public void run() {
                String message;
                try {
                    String where = ClipWriter.save(getApplicationContext(), clip);
                    message = "Saved " + Math.round(clip.durationMs() / 1000f) + " s"
                        + (clip.audioFormat == null ? " without sound" : "") + " to " + where;
                } catch (Exception e) {
                    Log.e(TAG, "saving the clip failed", e);
                    message = "Could not save the video: " + e.getMessage();
                }
                Log.i(TAG, message);
                final String result = message;
                runOnUiThread(new Runnable() {
                    @Override public void run() {
                        setSaving(false);
                        toast(result);
                    }
                });
            }
        }, "timeshiftmirror-save").start();
    }

    private void setSaving(boolean on) {
        saving = on;
        saveButton.setEnabled(!on);
        saveLabel.setText(on ? "Saving\u2026" : "Save last 1 min");
    }

    private void toast(String message) {
        Toast.makeText(getApplicationContext(), message, Toast.LENGTH_LONG).show();
    }

    private void releaseRecorder() {
        if (recorder != null) {
            recorder.release();
            recorder = null;
        }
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
        private final BackdropPattern pattern = new BackdropPattern(MainActivity.this);

        VideoView() {
            super(MainActivity.this);
        }

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            pattern.build(w, h);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            pattern.draw(canvas);
            Bitmap b = shown;
            if (b == null) return;

            drawFrame(canvas, b, matrix, paint, getWidth(), getHeight(), fill);
        }
    }

    /** Draw a camera frame upright (and mirrored if set), centred in a w x h area. */
    private void drawFrame(Canvas canvas, Bitmap b, Matrix matrix, Paint paint,
                           int w, int h, boolean crop) {
        int bw = b.getWidth(), bh = b.getHeight();
        int rot = imageRotation();
        boolean swap = (rot % 180) != 0;
        float rw = swap ? bh : bw, rh = swap ? bw : bh;
        float sx = w / rw, sy = h / rh;
        float s = crop ? Math.max(sx, sy) : Math.min(sx, sy);

        matrix.reset();
        matrix.postTranslate(-bw / 2f, -bh / 2f);
        matrix.postRotate(rot);
        if (mirror) matrix.postScale(-1f, 1f);
        matrix.postScale(s, s);
        matrix.postTranslate(w / 2f, h / 2f);
        canvas.drawBitmap(b, matrix, paint);
    }

    /** The small live picture. It takes the frame's shape, so nothing is cropped. */
    private final class LiveView extends View {
        private final Matrix matrix = new Matrix();
        private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        private final Runnable remeasure = new Runnable() {
            @Override public void run() { requestLayout(); }
        };

        LiveView() {
            super(MainActivity.this);
        }

        /** {width, height} in px for the current frame shape and rotation. */
        private int[] wantedSize() {
            Bitmap b = liveShown;
            int bw = b == null ? 4 : b.getWidth(), bh = b == null ? 3 : b.getHeight();
            if (imageRotation() % 180 != 0) { int t = bw; bw = bh; bh = t; }
            float s = (float) dp(LIVE_DP) / Math.max(bw, bh);
            return new int[] { Math.round(bw * s), Math.round(bh * s) };
        }

        @Override
        protected void onMeasure(int widthSpec, int heightSpec) {
            int[] size = wantedSize();
            setMeasuredDimension(size[0], size[1]);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            Bitmap b = liveShown;
            if (b == null) return;
            int[] size = wantedSize();
            if (size[0] != getWidth() || size[1] != getHeight()) post(remeasure);
            drawFrame(canvas, b, matrix, paint, getWidth(), getHeight(), false);
        }
    }

    // =====================================================================
    // Camera + render thread
    // =====================================================================

    private void startCamera() {
        stopCamera();
        shown = null;
        liveShown = null;
        shownAtUs = 0;

        int n = Camera.getNumberOfCameras();
        if (n == 0) {
            releaseRecorder();
            showProblem("No camera found", "This device reports no camera.");
            return;
        }
        if (cameraIndex >= n) cameraIndex = 0;

        try {
            camera = Camera.open(cameraIndex);
        } catch (RuntimeException e) {
            camera = null;
            releaseRecorder();
            showProblem("Cannot open the camera", e.getMessage());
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
                showProblem("Not enough memory",
                    "A " + delaySec + " s delay does not fit (code " + rc + "). Try a shorter delay.");
                releaseCamera();
                releaseRecorder();
                return;
            }
            for (int i = 0; i < bitmaps.length; i++) {
                bitmaps[i] = Bitmap.createBitmap(prevW, prevH, Bitmap.Config.ARGB_8888);
            }

            // Keep the history across a restart unless the picture format changed:
            // one video file cannot mix sizes.
            if (recorder != null && (recorder.width != prevW || recorder.height != prevH
                    || recorder.fps != prevFps || recorder.cameraIndex != cameraIndex)) {
                releaseRecorder();
            }
            if (recorder == null) {
                recorder = new ClipRecorder(prevW, prevH, prevFps, cameraIndex,
                    granted(Manifest.permission.RECORD_AUDIO));
            }
            // The clip ends at the delayed picture, so the delay comes on top.
            recorder.setKeepSeconds(CLIP_S + delaySec + 3);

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
                        recorder.push(data, t / 1000 - CAMERA_LATENCY_US,
                            imageRotation(), mirror);
                    }
                    cam.addCallbackBuffer(data);
                }
            });
            dummyTexture = new SurfaceTexture(10);
            camera.setPreviewTexture(dummyTexture);
            camera.startPreview();
        } catch (Exception e) {
            Log.e(TAG, "camera setup failed", e);
            showProblem("Camera setup failed", String.valueOf(e));
            releaseCamera();
            releaseRecorder();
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
        int idx = 0, liveIdx = 0;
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
                // Its capture time on the recorder's clock, with 5 ms of slack
                // for the age being in whole milliseconds.
                shownAtUs = t0 / 1000 - r * 1000L - CAMERA_LATENCY_US + 5000;
                idx = (idx + 1) % bitmaps.length;
                lastAge = r;
                drawn++;
                video.postInvalidate();
            }

            if (liveOn) {
                Bitmap lb = liveBitmaps[liveIdx];
                if (lb == null) {
                    lb = liveBitmaps[liveIdx] =
                        Bitmap.createBitmap(prevW, prevH, Bitmap.Config.ARGB_8888);
                }
                if (Native.nRenderLive(lb) > 0) {
                    liveShown = lb;
                    liveIdx = (liveIdx + 1) % liveBitmaps.length;
                    live.postInvalidate();
                }
            }

            long now = SystemClock.uptimeMillis();
            if (now - lastStatus >= 300) {
                lastStatus = now;
                if (r < 0 && lastAge == 0) {
                    long buffered = Native.nBufferedMs();
                    showReadout("Filling buffer",
                        String.format(Locale.US, "%.1f / %d s", buffered / 1000f, delaySec),
                        buffered / (delaySec * 1000f));
                } else {
                    showReadout(String.format(Locale.US, "Showing %.1f s ago", lastAge / 1000f),
                        String.format(Locale.US, "%d s delay \u00b7 %dx%d @%d fps",
                            delaySec, prevW, prevH, prevFps), -1f);
                }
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

    /**
     * The chip in the top left: a headline, a detail line and, while the delay buffer is
     * still filling, a progress bar (`progress` 0..1; negative hides it).
     */
    private void showReadout(final String title, final String detail, final float progress) {
        final String key = title + "|" + detail;
        runOnUiThread(new Runnable() {
            @Override public void run() {
                if (problemShown) {
                    problemShown = false;
                    problemCard.setVisibility(View.GONE);
                    lastReadout = "";
                }
                if (!key.equals(lastReadout)) {
                    lastReadout = key;
                    statusTitle.setText(title);
                    statusDetail.setText(detail);
                }
                bufferBar.setVisibility(progress >= 0f ? View.VISIBLE : View.GONE);
                if (progress >= 0f) {
                    bufferBar.setProgress(Math.round(Math.min(1f, progress) * bufferBar.getMax()));
                }
                applyStatusVisibility();
            }
        });
    }

    /** Something stops the camera from working: a centred card instead of the chip. */
    private void showProblem(final String title, final String body) {
        runOnUiThread(new Runnable() {
            @Override public void run() {
                problemShown = true;
                lastReadout = "";
                problemTitle.setText(title);
                problemBody.setText(body);
                problemBody.setVisibility(body == null || body.length() == 0 ? View.GONE : View.VISIBLE);
                applyStatusVisibility();
            }
        });
    }

    private void applyStatusVisibility() {
        problemCard.setVisibility(problemShown ? View.VISIBLE : View.GONE);
        statusChip.setVisibility(!problemShown && (panelVisible || shown == null)
            ? View.VISIBLE : View.GONE);
        // Stays up with the controls hidden: it has its own switch.
        liveCard.setVisibility(!problemShown && liveOn && liveShown != null
            ? View.VISIBLE : View.GONE);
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
        for (int i = 0; i < liveBitmaps.length; i++) liveBitmaps[i] = null;
    }

    private static int clamp(int v, int lo, int hi) {
        return Math.max(lo, Math.min(hi, v));
    }
}
