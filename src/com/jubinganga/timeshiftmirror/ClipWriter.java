package com.jubinganga.timeshiftmirror;

import android.Manifest;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.PackageManager;
import android.media.MediaCodec;
import android.media.MediaMuxer;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.provider.MediaStore;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/** Writes a clip to an MP4 in the gallery. Slow enough to keep off the UI thread. */
final class ClipWriter {
    private static final String FOLDER = "Timeshift Mirror";

    private ClipWriter() {}

    /** Returns where the video went, for showing to the user. */
    static String save(Context ctx, ClipRecorder.Clip clip) throws IOException {
        String name = "mirror_"
            + new SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(new Date()) + ".mp4";
        File temp = File.createTempFile("clip", ".mp4", ctx.getCacheDir());
        try {
            mux(clip, temp);
            if (Build.VERSION.SDK_INT >= 29) return addToMediaStore(ctx, temp, name);
            return copyToFolder(ctx, temp, name);
        } finally {
            temp.delete();
        }
    }

    /** Package the already encoded frames; nothing is re-encoded. */
    private static void mux(ClipRecorder.Clip clip, File file) throws IOException {
        MediaMuxer muxer = new MediaMuxer(file.getPath(),
            MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
        try {
            int videoTrack = muxer.addTrack(clip.videoFormat);
            int audioTrack = clip.audioFormat == null ? -1 : muxer.addTrack(clip.audioFormat);
            muxer.setOrientationHint(clip.rotation);
            muxer.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long base = clip.video.get(0).ptsUs;
            int v = 0, a = 0;
            int audioCount = audioTrack < 0 ? 0 : clip.audio.size();
            while (v < clip.video.size() || a < audioCount) {
                boolean takeVideo = a >= audioCount || (v < clip.video.size()
                    && clip.video.get(v).ptsUs <= clip.audio.get(a).ptsUs);
                ClipRecorder.Sample s = takeVideo ? clip.video.get(v++) : clip.audio.get(a++);
                info.set(0, s.data.length, s.ptsUs - base, s.flags);
                muxer.writeSampleData(takeVideo ? videoTrack : audioTrack,
                    ByteBuffer.wrap(s.data), info);
            }
            muxer.stop();
        } finally {
            muxer.release();
        }
    }

    /** Android 10+: no storage permission needed. */
    private static String addToMediaStore(Context ctx, File file, String name) throws IOException {
        ContentResolver resolver = ctx.getContentResolver();
        ContentValues values = new ContentValues();
        values.put(MediaStore.MediaColumns.DISPLAY_NAME, name);
        values.put(MediaStore.MediaColumns.MIME_TYPE, "video/mp4");
        values.put(MediaStore.MediaColumns.RELATIVE_PATH,
            Environment.DIRECTORY_MOVIES + "/" + FOLDER);
        values.put(MediaStore.MediaColumns.IS_PENDING, 1);
        Uri uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values);
        if (uri == null) throw new IOException("the gallery refused the new video");

        boolean done = false;
        try {
            OutputStream out = resolver.openOutputStream(uri);
            if (out == null) throw new IOException("cannot write to the gallery");
            copy(file, out);
            values.clear();
            values.put(MediaStore.MediaColumns.IS_PENDING, 0);
            resolver.update(uri, values, null, null);
            done = true;
        } finally {
            if (!done) resolver.delete(uri, null, null);
        }
        return "Movies/" + FOLDER;
    }

    /**
     * Android 9 and older: the public Movies folder, or the app's own folder
     * (which galleries don't show) if storage access was refused.
     */
    private static String copyToFolder(Context ctx, File file, String name) throws IOException {
        boolean allowed = Build.VERSION.SDK_INT < 23
            || ctx.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
        File dir = allowed
            ? new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_MOVIES), FOLDER)
            : ctx.getExternalFilesDir(Environment.DIRECTORY_MOVIES);
        if (dir == null || (!dir.isDirectory() && !dir.mkdirs())) {
            throw new IOException("cannot create the video folder");
        }
        File target = new File(dir, name);
        boolean done = false;
        try {
            copy(file, new FileOutputStream(target));
            done = true;
        } finally {
            if (!done) target.delete();
        }
        if (!allowed) return dir.getPath();
        MediaScannerConnection.scanFile(ctx, new String[] { target.getPath() },
            new String[] { "video/mp4" }, null);
        return "Movies/" + FOLDER;
    }

    /** Copy `file` into `out` and close it. */
    private static void copy(File file, OutputStream out) throws IOException {
        try {
            InputStream in = new FileInputStream(file);
            try {
                byte[] buffer = new byte[65536];
                for (int n = in.read(buffer); n > 0; n = in.read(buffer)) out.write(buffer, 0, n);
            } finally {
                in.close();
            }
        } finally {
            out.close();
        }
    }
}
