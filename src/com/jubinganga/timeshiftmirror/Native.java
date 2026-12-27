package com.jubinganga.timeshiftmirror;

import android.graphics.Bitmap;

/** Thin binding to libdelaycam.so (see jni/delaycam.c). */
final class Native {
    static {
        System.loadLibrary("delaycam");
    }

    private Native() {}

    /** Allocate room for `capacity` NV21 frames. 0 = ok, negative = failed. */
    static native int nInit(int width, int height, int capacity);

    /** Copy one NV21 preview frame into the ring buffer. */
    static native void nPush(byte[] nv21);

    /** -1 buffering, 0 unchanged, >0 drew a frame that many ms old. */
    static native int nRender(Bitmap rgba8888, long delayMs);

    static native int nBufferedMs();

    static native void nRelease();
}
