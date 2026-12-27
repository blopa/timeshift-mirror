package com.jubinganga.timeshiftmirror;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.Image;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaCodecList;
import android.media.MediaFormat;
import android.media.MediaRecorder;
import android.os.Build;
import android.util.Log;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;

/**
 * Keeps the recent past compressed in memory (H.264 video, AAC audio) so that a
 * clip can be cut out of it later without encoding anything again. Separate from
 * the raw ring buffer in jni/timeshiftmirror.c, which only serves the screen.
 *
 * All times are microseconds on the System.nanoTime() clock.
 */
final class ClipRecorder {
    private static final String TAG = "TimeshiftMirror";

    private static final int AUDIO_RATE = 44100;
    private static final int AUDIO_BITRATE = 96000;
    private static final long CODEC_WAIT_US = 10000;

    /** One encoded frame. Never modified, so snapshots can share it. */
    static final class Sample {
        final byte[] data;
        final long ptsUs;
        final int flags;

        Sample(byte[] data, long ptsUs, int flags) {
            this.data = data;
            this.ptsUs = ptsUs;
            this.flags = flags;
        }

        boolean isKey() {
            return (flags & MediaCodec.BUFFER_FLAG_SYNC_FRAME) != 0;
        }
    }

    /** What a clip is made of, detached from the recorder. */
    static final class Clip {
        MediaFormat videoFormat, audioFormat;       // audioFormat is null without sound
        final List<Sample> video = new ArrayList<Sample>();
        final List<Sample> audio = new ArrayList<Sample>();
        int rotation;

        long durationMs() {
            return (video.get(video.size() - 1).ptsUs - video.get(0).ptsUs) / 1000;
        }
    }

    private static final class Track {
        MediaFormat format;
        final ArrayDeque<Sample> samples = new ArrayDeque<Sample>();
    }

    /** A camera frame waiting to be encoded. */
    private static final class Frame {
        final byte[] nv21;
        long ptsUs;
        boolean flipX, flipY;

        Frame(int size) {
            nv21 = new byte[size];
        }
    }

    final int width, height, fps, cameraIndex;

    private final Object lock = new Object();       // guards the tracks and rotations
    private final Track video = new Track();
    private final Track audio = new Track();
    private final TreeMap<Long, Integer> rotations = new TreeMap<Long, Integer>();
    private int lastRotation = -1;
    private volatile long keepUs;

    private final ArrayBlockingQueue<Frame> free = new ArrayBlockingQueue<Frame>(4);
    private final ArrayBlockingQueue<Frame> pending = new ArrayBlockingQueue<Frame>(4);
    private volatile boolean running = true;
    private volatile boolean videoFailed;
    private final Thread videoThread, audioThread;

    ClipRecorder(int width, int height, int fps, int cameraIndex, boolean withAudio) {
        this.width = width;
        this.height = height;
        this.fps = fps;
        this.cameraIndex = cameraIndex;
        for (int i = 0; i < 4; i++) free.add(new Frame(width * height * 3 / 2));

        videoThread = new Thread(new Runnable() {
            @Override public void run() { videoLoop(); }
        }, "timeshiftmirror-video-enc");
        videoThread.start();
        if (withAudio) {
            audioThread = new Thread(new Runnable() {
                @Override public void run() { audioLoop(); }
            }, "timeshiftmirror-audio-enc");
            audioThread.start();
        } else {
            audioThread = null;
        }
    }

    boolean videoFailed() {
        return videoFailed;
    }

    /** How much history to hold on to. */
    void setKeepSeconds(int seconds) {
        keepUs = seconds * 1000000L;
    }

    /**
     * Queue one NV21 preview frame; dropped if the encoder has fallen behind.
     * `rotation` and `mirror` describe how the frame is being shown: the mirroring
     * is applied to the pixels, the rotation is only noted for the MP4 header.
     */
    void push(byte[] nv21, long ptsUs, int rotation, boolean mirror) {
        Frame f = free.poll();
        if (f == null) return;
        System.arraycopy(nv21, 0, f.nv21, 0, f.nv21.length);
        f.ptsUs = ptsUs;
        // A left-right flip on screen is a top-bottom flip of a sideways sensor image.
        boolean sideways = rotation % 180 != 0;
        f.flipX = mirror && !sideways;
        f.flipY = mirror && sideways;
        if (rotation != lastRotation) {
            lastRotation = rotation;
            synchronized (lock) { rotations.put(ptsUs, rotation); }
        }
        pending.offer(f);
    }

    /**
     * The `lengthUs` of history ending at `endUs`, or less if there is not that much.
     * The video starts on a key frame, so it can run up to a second longer.
     * Null when there is nothing to save.
     */
    Clip snapshot(long endUs, long lengthUs) {
        synchronized (lock) {
            if (video.format == null) return null;
            long from = endUs - lengthUs;
            long start = -1;
            for (Sample s : video.samples) {
                if (s.ptsUs > endUs) break;
                if (s.isKey() && (start < 0 || s.ptsUs <= from)) start = s.ptsUs;
            }
            if (start < 0) return null;

            Clip clip = new Clip();
            clip.videoFormat = video.format;
            for (Sample s : video.samples) {
                if (s.ptsUs >= start && s.ptsUs <= endUs) clip.video.add(s);
            }
            for (Sample s : audio.samples) {
                if (s.ptsUs >= start && s.ptsUs <= endUs) clip.audio.add(s);
            }
            clip.audioFormat = clip.audio.isEmpty() ? null : audio.format;
            Map.Entry<Long, Integer> r = rotations.floorEntry(endUs);
            clip.rotation = r != null ? r.getValue() : 0;
            return clip;
        }
    }

    /** Stop both encoders and give up the microphone. */
    void release() {
        running = false;
        try {
            videoThread.join(1000);
            if (audioThread != null) audioThread.join(1000);
        } catch (InterruptedException ignored) { }
        synchronized (lock) {
            video.samples.clear();
            audio.samples.clear();
        }
    }

    private void add(Track track, Sample sample) {
        synchronized (lock) {
            track.samples.addLast(sample);
            Iterator<Sample> it = track.samples.iterator();
            while (it.hasNext() && it.next().ptsUs < sample.ptsUs - keepUs) it.remove();
        }
    }

    // =====================================================================
    // Codec plumbing
    // =====================================================================

    /** The buffer calls differ before and after API 21. */
    @SuppressWarnings("deprecation")
    private static ByteBuffer inputBuffer(MediaCodec codec, int i) {
        return Build.VERSION.SDK_INT >= 21 ? codec.getInputBuffer(i) : codec.getInputBuffers()[i];
    }

    @SuppressWarnings("deprecation")
    private static ByteBuffer outputBuffer(MediaCodec codec, int i) {
        return Build.VERSION.SDK_INT >= 21 ? codec.getOutputBuffer(i) : codec.getOutputBuffers()[i];
    }

    /** Move whatever the encoder has finished into the track. */
    private void drain(MediaCodec codec, MediaCodec.BufferInfo info, Track track) {
        while (true) {
            int i = codec.dequeueOutputBuffer(info, 0);
            if (i == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                synchronized (lock) { track.format = codec.getOutputFormat(); }
            } else if (i == MediaCodec.INFO_TRY_AGAIN_LATER) {
                return;
            } else if (i >= 0) {
                // The codec setup bytes are already part of the output format.
                if (info.size > 0 && (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0) {
                    ByteBuffer out = outputBuffer(codec, i);
                    byte[] data = new byte[info.size];
                    out.limit(info.offset + info.size);
                    out.position(info.offset);
                    out.get(data);
                    add(track, new Sample(data, info.presentationTimeUs, info.flags));
                }
                codec.releaseOutputBuffer(i, false);
            }
        }
    }

    private static void close(MediaCodec codec) {
        if (codec == null) return;
        try { codec.stop(); } catch (RuntimeException ignored) { }
        codec.release();
    }

    // =====================================================================
    // Video
    // =====================================================================

    private void videoLoop() {
        MediaCodec codec = null;
        try {
            int colorFormat;
            if (Build.VERSION.SDK_INT >= 21) {
                codec = MediaCodec.createEncoderByType("video/avc");
                colorFormat = MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible;
            } else {
                String[] found = findOldEncoder();
                codec = MediaCodec.createByCodecName(found[0]);
                colorFormat = Integer.parseInt(found[1]);
            }
            MediaFormat format = MediaFormat.createVideoFormat("video/avc", width, height);
            format.setInteger(MediaFormat.KEY_COLOR_FORMAT, colorFormat);
            int bitrate = (int) (width * height * (long) fps * 2 / 5);
            format.setInteger(MediaFormat.KEY_BIT_RATE, Math.max(500000, Math.min(2000000, bitrate)));
            format.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            format.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1);
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            while (running) {
                Frame f = pending.poll(20, TimeUnit.MILLISECONDS);
                if (f != null) {
                    int i = codec.dequeueInputBuffer(CODEC_WAIT_US);
                    if (i >= 0) {
                        fill(codec, i, f, colorFormat);
                        codec.queueInputBuffer(i, 0, width * height * 3 / 2, f.ptsUs, 0);
                    }
                    free.offer(f);
                }
                drain(codec, info, video);
            }
        } catch (InterruptedException ignored) {
        } catch (IOException e) {
            videoFailed = true;
            Log.e(TAG, "no video encoder", e);
        } catch (RuntimeException e) {
            videoFailed = true;
            Log.e(TAG, "video encoder failed", e);
        } finally {
            close(codec);
        }
    }

    /** Write a camera frame into encoder input buffer `i`. */
    private void fill(MediaCodec codec, int i, Frame f, int colorFormat) {
        int rc;
        if (Build.VERSION.SDK_INT >= 21) {
            // The Image says where each plane goes, whatever the encoder's layout.
            Image image = codec.getInputImage(i);
            Image.Plane[] p = image.getPlanes();
            rc = Native.nToYuv420(f.nv21, width, height, f.flipX, f.flipY,
                p[0].getBuffer(), 0, p[0].getRowStride(), p[0].getPixelStride(),
                p[1].getBuffer(), 0, p[1].getRowStride(), p[1].getPixelStride(),
                p[2].getBuffer(), 0, p[2].getRowStride(), p[2].getPixelStride());
        } else {
            ByteBuffer in = inputBuffer(codec, i);
            int luma = width * height;
            boolean semi = colorFormat
                == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar;
            int uvRow = semi ? width : width / 2;
            int uvPix = semi ? 2 : 1;
            rc = Native.nToYuv420(f.nv21, width, height, f.flipX, f.flipY,
                in, 0, width, 1,
                in, luma, uvRow, uvPix,
                in, semi ? luma + 1 : luma + luma / 4, uvRow, uvPix);
        }
        if (rc != 0) throw new IllegalStateException("encoder input layout not usable: " + rc);
    }

    /** Before API 21: {name, colour format} of an H.264 encoder taking a plain 4:2:0 layout. */
    @SuppressWarnings("deprecation")
    private static String[] findOldEncoder() throws IOException {
        for (int i = 0; i < MediaCodecList.getCodecCount(); i++) {
            MediaCodecInfo codec = MediaCodecList.getCodecInfoAt(i);
            if (!codec.isEncoder()) continue;
            for (String type : codec.getSupportedTypes()) {
                if (!type.equalsIgnoreCase("video/avc")) continue;
                for (int color : codec.getCapabilitiesForType(type).colorFormats) {
                    if (color == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420SemiPlanar
                        || color == MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Planar) {
                        return new String[] { codec.getName(), String.valueOf(color) };
                    }
                }
            }
        }
        throw new IOException("no H.264 encoder with a usable input format");
    }

    // =====================================================================
    // Audio
    // =====================================================================

    /** Any failure here leaves the clips silent; video carries on. */
    private void audioLoop() {
        AudioRecord mic = null;
        MediaCodec codec = null;
        try {
            int min = AudioRecord.getMinBufferSize(AUDIO_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
            mic = new AudioRecord(MediaRecorder.AudioSource.CAMCORDER, AUDIO_RATE,
                AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                Math.max(min * 4, 32768));
            if (mic.getState() != AudioRecord.STATE_INITIALIZED) {
                Log.e(TAG, "microphone unavailable");
                return;
            }

            MediaFormat format = MediaFormat.createAudioFormat("audio/mp4a-latm", AUDIO_RATE, 1);
            format.setInteger(MediaFormat.KEY_AAC_PROFILE,
                MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            format.setInteger(MediaFormat.KEY_BIT_RATE, AUDIO_BITRATE);
            format.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16384);
            codec = MediaCodec.createEncoderByType("audio/mp4a-latm");
            codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            codec.start();
            mic.startRecording();

            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            byte[] pcm = new byte[4096];
            long anchorUs = -1;     // time of sample 0
            long samples = 0;
            while (running) {
                int n = mic.read(pcm, 0, pcm.length);
                if (n <= 0) {
                    Log.e(TAG, "microphone read failed: " + n);
                    return;
                }
                // Count samples for steady timestamps, and steer slowly towards the
                // system clock so they stay in step with the video over hours.
                long measured = System.nanoTime() / 1000 - n / 2 * 1000000L / AUDIO_RATE;
                long expected = anchorUs + samples * 1000000L / AUDIO_RATE;
                if (anchorUs < 0 || measured - expected > 200000) {
                    anchorUs = measured;
                    samples = 0;
                } else {
                    anchorUs += (measured - expected) / 512;
                }
                long ptsUs = anchorUs + samples * 1000000L / AUDIO_RATE;
                samples += n / 2;

                int i = codec.dequeueInputBuffer(CODEC_WAIT_US);
                if (i >= 0) {
                    ByteBuffer in = inputBuffer(codec, i);
                    in.clear();
                    in.put(pcm, 0, n);
                    codec.queueInputBuffer(i, 0, n, ptsUs, 0);
                }
                drain(codec, info, audio);
            }
        } catch (IOException e) {
            Log.e(TAG, "no audio encoder", e);
        } catch (RuntimeException e) {
            Log.e(TAG, "audio recording failed", e);
        } finally {
            close(codec);
            if (mic != null) mic.release();
        }
    }
}
