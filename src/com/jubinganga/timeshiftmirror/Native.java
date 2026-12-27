package com.jubinganga.timeshiftmirror;

import android.graphics.Bitmap;

import java.nio.ByteBuffer;

/** Thin binding to libtimeshiftmirror.so (see jni/timeshiftmirror.c). */
final class Native {
    static {
        System.loadLibrary("timeshiftmirror");
    }

    private Native() {}

    /** Allocate room for `capacity` NV21 frames. 0 = ok, negative = failed. */
    static native int nInit(int width, int height, int capacity);

    /** Copy one NV21 preview frame into the ring buffer. */
    static native void nPush(byte[] nv21);

    /** -1 buffering, 0 unchanged, >0 drew a frame that many ms old. */
    static native int nRender(Bitmap rgba8888, long delayMs);

    /** Draw the newest frame: -1 none yet, 0 unchanged, 1 drawn. Same thread as nRender. */
    static native int nRenderLive(Bitmap rgba8888);

    /**
     * Write an NV21 frame into the Y, U and V planes (direct buffer, offset, row
     * stride, pixel stride) of a video encoder's input. 0 = ok.
     */
    static native int nToYuv420(byte[] nv21, int width, int height, boolean flipX, boolean flipY,
        ByteBuffer y, int yOffset, int yRow, int yPixel,
        ByteBuffer u, int uOffset, int uRow, int uPixel,
        ByteBuffer v, int vOffset, int vRow, int vPixel);

    static native int nBufferedMs();

    static native void nRelease();
}
