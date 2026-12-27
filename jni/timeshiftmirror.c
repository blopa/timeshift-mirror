/*
 * Timeshift Mirror core: a ring buffer of camera preview frames (NV21), an
 * NV21 -> RGBA converter for the screen and an NV21 -> 4:2:0 one for the video
 * encoder. The Java side pushes frames in as they arrive and
 * asks for "the frame from `delayMs` ago" (and, for the live view, the newest
 * one) on a render thread.
 *
 * Only libc, liblog and libjnigraphics are used, and no stdio, so the library
 * loads on Android 4.4 even though the NDK's lowest target is API 21.
 */
#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <pthread.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#define TAG "timeshiftmirror"
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

static pthread_mutex_t g_lock = PTHREAD_MUTEX_INITIALIZER;

static uint8_t *g_frames;   /* g_cap slots of g_size bytes each */
static int64_t *g_ts;       /* capture time of each slot, ns (monotonic) */
static uint8_t *g_scratch;  /* private copy of one frame for conversion */
static int g_w, g_h, g_cap;
static size_t g_size;
static int g_next;          /* slot the next frame is written to */
static int g_count;         /* valid frames, <= g_cap */
static int64_t g_pushed;    /* frames ever pushed since init */
static int64_t g_last_seq = -1;
static int64_t g_live_seq = -1;

static int64_t now_ns(void)
{
    struct timespec t;
    clock_gettime(CLOCK_MONOTONIC, &t);
    return (int64_t)t.tv_sec * 1000000000LL + t.tv_nsec;
}

static inline int slot_of(int k) /* k = 0 is the oldest valid frame */
{
    return (g_next - g_count + k + 2 * g_cap) % g_cap;
}

static inline uint32_t clamp8(int v)
{
    return v < 0 ? 0u : (v > 255 ? 255u : (uint32_t)v);
}

/* BT.601 limited-range NV21 (Y plane, then interleaved V,U) -> RGBA_8888 */
static void nv21_to_rgba(const uint8_t *nv, int w, int h,
                         uint32_t *dst, int stride_px)
{
    const uint8_t *vu_plane = nv + (size_t)w * h;

    for (int y = 0; y + 1 < h; y += 2) {
        const uint8_t *y0 = nv + (size_t)y * w;
        const uint8_t *y1 = y0 + w;
        const uint8_t *vu = vu_plane + (size_t)(y / 2) * w;
        uint32_t *d0 = dst + (size_t)y * stride_px;
        uint32_t *d1 = d0 + stride_px;

        for (int x = 0; x + 1 < w; x += 2) {
            int v = vu[x] - 128;
            int u = vu[x + 1] - 128;
            int rc = 409 * v + 128;
            int gc = -100 * u - 208 * v + 128;
            int bc = 516 * u + 128;

            int c;
            c = 298 * (y0[x] - 16);
            d0[x]     = 0xFF000000u | (clamp8((c + bc) >> 8) << 16)
                        | (clamp8((c + gc) >> 8) << 8) | clamp8((c + rc) >> 8);
            c = 298 * (y0[x + 1] - 16);
            d0[x + 1] = 0xFF000000u | (clamp8((c + bc) >> 8) << 16)
                        | (clamp8((c + gc) >> 8) << 8) | clamp8((c + rc) >> 8);
            c = 298 * (y1[x] - 16);
            d1[x]     = 0xFF000000u | (clamp8((c + bc) >> 8) << 16)
                        | (clamp8((c + gc) >> 8) << 8) | clamp8((c + rc) >> 8);
            c = 298 * (y1[x + 1] - 16);
            d1[x + 1] = 0xFF000000u | (clamp8((c + bc) >> 8) << 16)
                        | (clamp8((c + gc) >> 8) << 8) | clamp8((c + rc) >> 8);
        }
    }
}

static void release_locked(void)
{
    free(g_frames);  g_frames = NULL;
    free(g_ts);      g_ts = NULL;
    free(g_scratch); g_scratch = NULL;
    g_w = g_h = g_cap = 0;
    g_size = 0;
    g_next = g_count = 0;
    g_pushed = 0;
    g_last_seq = -1;
    g_live_seq = -1;
}

JNIEXPORT jint JNICALL
Java_com_jubinganga_timeshiftmirror_Native_nInit(JNIEnv *env, jclass cls,
                                     jint w, jint h, jint capacity)
{
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    release_locked();

    if (w <= 0 || h <= 0 || (w & 1) || (h & 1) || capacity < 2) {
        pthread_mutex_unlock(&g_lock);
        return -2;
    }
    size_t size = (size_t)w * h * 3 / 2;
    g_frames  = (uint8_t *)malloc(size * (size_t)capacity);
    g_ts      = (int64_t *)calloc((size_t)capacity, sizeof(int64_t));
    g_scratch = (uint8_t *)malloc(size);
    if (!g_frames || !g_ts || !g_scratch) {
        LOGE("out of memory for %d frames of %zu bytes", capacity, size);
        release_locked();
        pthread_mutex_unlock(&g_lock);
        return -1;
    }
    g_w = w; g_h = h; g_cap = capacity; g_size = size;
    pthread_mutex_unlock(&g_lock);
    return 0;
}

JNIEXPORT void JNICALL
Java_com_jubinganga_timeshiftmirror_Native_nPush(JNIEnv *env, jclass cls, jbyteArray arr)
{
    (void)cls;
    jsize len = (*env)->GetArrayLength(env, arr);
    jbyte *src = (*env)->GetPrimitiveArrayCritical(env, arr, NULL);
    if (!src) return;

    pthread_mutex_lock(&g_lock);
    if (g_frames && (size_t)len >= g_size) {
        memcpy(g_frames + (size_t)g_next * g_size, src, g_size);
        g_ts[g_next] = now_ns();
        g_next = (g_next + 1) % g_cap;
        if (g_count < g_cap) g_count++;
        g_pushed++;
    }
    pthread_mutex_unlock(&g_lock);

    (*env)->ReleasePrimitiveArrayCritical(env, arr, src, JNI_ABORT);
}

/*
 * Draw the newest frame that is at least delayMs old into `bmp`.
 * Returns: -1 not enough history yet, 0 same frame as last time (bitmap not
 * touched), >0 a new frame was drawn and this is its age in ms.
 */
JNIEXPORT jint JNICALL
Java_com_jubinganga_timeshiftmirror_Native_nRender(JNIEnv *env, jclass cls,
                                       jobject bmp, jlong delayMs)
{
    (void)cls;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bmp, &info) != ANDROID_BITMAP_RESULT_SUCCESS
        || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888)
        return -3;

    pthread_mutex_lock(&g_lock);
    if (!g_frames || g_count == 0 || (int)info.width != g_w || (int)info.height != g_h) {
        pthread_mutex_unlock(&g_lock);
        return -1;
    }

    int64_t now = now_ns();
    int64_t target = now - (int64_t)delayMs * 1000000LL;
    int k;

    if (g_ts[slot_of(0)] > target) {
        /* Oldest frame is younger than the delay. While the buffer is still
         * filling that means "wait"; if it is full the buffer is too small, so
         * show the oldest frame we have (a shorter delay, but still video). */
        if (g_count < g_cap) {
            pthread_mutex_unlock(&g_lock);
            return -1;
        }
        k = 0;
    } else {
        int lo = 0, hi = g_count - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) / 2;
            if (g_ts[slot_of(mid)] <= target) lo = mid; else hi = mid - 1;
        }
        k = lo;
    }

    int64_t seq = g_pushed - g_count + k;
    if (seq == g_last_seq) {
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    int s = slot_of(k);
    memcpy(g_scratch, g_frames + (size_t)s * g_size, g_size);
    int64_t ts = g_ts[s];
    g_last_seq = seq;
    pthread_mutex_unlock(&g_lock);

    void *pixels;
    if (AndroidBitmap_lockPixels(env, bmp, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS)
        return -3;
    nv21_to_rgba(g_scratch, g_w, g_h, (uint32_t *)pixels, (int)(info.stride / 4));
    AndroidBitmap_unlockPixels(env, bmp);

    int64_t age_ms = (now - ts) / 1000000LL;
    return (jint)(age_ms < 1 ? 1 : age_ms);
}

/*
 * Draw the newest frame into `bmp`, for the live view. Call it from the same
 * thread as nRender: the two share g_scratch.
 * Returns: -1 no frame yet, 0 same frame as last time, 1 a new frame was drawn.
 */
JNIEXPORT jint JNICALL
Java_com_jubinganga_timeshiftmirror_Native_nRenderLive(JNIEnv *env, jclass cls, jobject bmp)
{
    (void)cls;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bmp, &info) != ANDROID_BITMAP_RESULT_SUCCESS
        || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888)
        return -3;

    pthread_mutex_lock(&g_lock);
    if (!g_frames || g_count == 0 || (int)info.width != g_w || (int)info.height != g_h) {
        pthread_mutex_unlock(&g_lock);
        return -1;
    }
    if (g_pushed - 1 == g_live_seq) {
        pthread_mutex_unlock(&g_lock);
        return 0;
    }
    memcpy(g_scratch, g_frames + (size_t)slot_of(g_count - 1) * g_size, g_size);
    g_live_seq = g_pushed - 1;
    pthread_mutex_unlock(&g_lock);

    void *pixels;
    if (AndroidBitmap_lockPixels(env, bmp, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS)
        return -3;
    nv21_to_rgba(g_scratch, g_w, g_h, (uint32_t *)pixels, (int)(info.stride / 4));
    AndroidBitmap_unlockPixels(env, bmp);
    return 1;
}

/* Where one plane of the encoder's input lives, and how it is laid out. */
typedef struct {
    uint8_t *base;
    jint row, pix; /* bytes from one row / pixel to the next */
} plane_t;

/* Resolve a direct buffer, checking that a w x h plane fits in it. */
static int get_plane(JNIEnv *env, jobject buf, jint off, jint row, jint pix,
                     int w, int h, plane_t *out)
{
    uint8_t *base = (uint8_t *)(*env)->GetDirectBufferAddress(env, buf);
    jlong cap = (*env)->GetDirectBufferCapacity(env, buf);
    if (!base || off < 0 || row <= 0 || pix <= 0)
        return 0;
    if (off + (int64_t)(h - 1) * row + (int64_t)(w - 1) * pix >= cap)
        return 0;
    out->base = base + off;
    out->row = row;
    out->pix = pix;
    return 1;
}

/* Copy a w x h plane from every `step`th source byte, optionally flipped. */
static void copy_plane(const uint8_t *src, int src_row, int step, int w, int h,
                       int flip_x, int flip_y, const plane_t *dst)
{
    for (int y = 0; y < h; y++) {
        const uint8_t *s = src + (size_t)(flip_y ? h - 1 - y : y) * src_row;
        uint8_t *d = dst->base + (size_t)y * dst->row;
        if (step == 1 && dst->pix == 1 && !flip_x) {
            memcpy(d, s, (size_t)w);
            continue;
        }
        for (int x = 0; x < w; x++)
            d[(size_t)x * dst->pix] = s[(size_t)(flip_x ? w - 1 - x : x) * step];
    }
}

/*
 * Write an NV21 frame into the Y, U and V planes of an encoder input buffer.
 * Independent of the ring buffer. 0 = ok, negative = the planes don't fit.
 */
JNIEXPORT jint JNICALL
Java_com_jubinganga_timeshiftmirror_Native_nToYuv420(JNIEnv *env, jclass cls,
    jbyteArray arr, jint w, jint h, jboolean flip_x, jboolean flip_y,
    jobject y_buf, jint y_off, jint y_row, jint y_pix,
    jobject u_buf, jint u_off, jint u_row, jint u_pix,
    jobject v_buf, jint v_off, jint v_row, jint v_pix)
{
    (void)cls;
    plane_t y, u, v;
    if (w <= 0 || h <= 0 || (w & 1) || (h & 1)
        || (size_t)(*env)->GetArrayLength(env, arr) < (size_t)w * h * 3 / 2
        || !get_plane(env, y_buf, y_off, y_row, y_pix, w, h, &y)
        || !get_plane(env, u_buf, u_off, u_row, u_pix, w / 2, h / 2, &u)
        || !get_plane(env, v_buf, v_off, v_row, v_pix, w / 2, h / 2, &v))
        return -1;

    uint8_t *src = (*env)->GetPrimitiveArrayCritical(env, arr, NULL);
    if (!src) return -2;
    const uint8_t *vu = src + (size_t)w * h;
    copy_plane(src, w, 1, w, h, flip_x, flip_y, &y);
    copy_plane(vu + 1, w, 2, w / 2, h / 2, flip_x, flip_y, &u);
    copy_plane(vu, w, 2, w / 2, h / 2, flip_x, flip_y, &v);
    (*env)->ReleasePrimitiveArrayCritical(env, arr, src, JNI_ABORT);
    return 0;
}

/* How old the oldest buffered frame is, in ms (0 when empty). */
JNIEXPORT jint JNICALL
Java_com_jubinganga_timeshiftmirror_Native_nBufferedMs(JNIEnv *env, jclass cls)
{
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    jint ms = 0;
    if (g_frames && g_count > 0)
        ms = (jint)((now_ns() - g_ts[slot_of(0)]) / 1000000LL);
    pthread_mutex_unlock(&g_lock);
    return ms;
}

JNIEXPORT void JNICALL
Java_com_jubinganga_timeshiftmirror_Native_nRelease(JNIEnv *env, jclass cls)
{
    (void)env; (void)cls;
    pthread_mutex_lock(&g_lock);
    release_locked();
    pthread_mutex_unlock(&g_lock);
}
