/*
 * Nabrio's seek-preview decoder: one keyframe in, one small SDR picture out, on the CPU only.
 * The film keeps the TV's hardware decoder to itself (some TVs end an app that holds two).
 * It uses the libavcodec that ships with mpv in the app; the few FFmpeg structures needed are declared here, so
 * nb_open refuses any other major version than the ones these layouts were checked with.
 */
#include <jni.h>
#include <math.h>
#include <sched.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/resource.h>

typedef struct AVCodecContext AVCodecContext; typedef struct AVCodec AVCodec; typedef struct AVDictionary AVDictionary;
typedef struct { void *buf; int64_t pts, dts; uint8_t *data; int size; } Packet;                 /* the start of AVPacket */
typedef struct { uint8_t *data[8]; int linesize[8]; uint8_t **extended; int width, height, samples, format; } Frame; /* of AVFrame */
extern unsigned avcodec_version(void);
extern const AVCodec *avcodec_find_decoder_by_name(const char *);
extern AVCodecContext *avcodec_alloc_context3(const AVCodec *);
extern void avcodec_free_context(AVCodecContext **);
extern int avcodec_open2(AVCodecContext *, const AVCodec *, AVDictionary **);
extern int avcodec_send_packet(AVCodecContext *, const Packet *), avcodec_receive_frame(AVCodecContext *, Frame *);
extern void avcodec_flush_buffers(AVCodecContext *);
extern Packet *av_packet_alloc(void); extern void av_packet_free(Packet **); extern int av_new_packet(Packet *, int);
extern Frame *av_frame_alloc(void); extern void av_frame_free(Frame **);
extern int av_dict_set(AVDictionary **, const char *, const char *, int); extern void av_dict_free(AVDictionary **);
extern const char *av_get_pix_fmt_name(int);

#define LAVC_MAJOR 63
enum { SDR = 0, PQ = 1, HLG = 2, DV5 = 3 };

static float pq_light[1024], hlg_light[1024];
static uint8_t gamma_out[4097];

static float pq(float e) {
    float p = powf(e < 0 ? 0 : e, 1 / 78.84375f), n = p - 0.8359375f;
    return 10000.f * powf((n < 0 ? 0 : n) / (18.8515625f - 18.6875f * p), 1 / 0.1593017578125f);
}
static void tables(void) {
    if (gamma_out[4096]) return;
    for (int i = 0; i < 1024; i++) {
        float e = i / 1023.f;
        pq_light[i] = pq(e) / 203.f;                                             /* 1.0 = the white of an SDR picture */
        float s = e <= 0.5f ? e * e / 3 : (expf((e - 0.55991073f) / 0.17883277f) + 0.28466892f) / 12;
        hlg_light[i] = powf(s, 1.2f) * 1000.f / 203.f;
    }
    for (int i = 0; i <= 4096; i++) gamma_out[i] = (uint8_t)(powf(i / 4096.f, 1 / 2.2f) * 255 + 0.5f);
}
static inline int clip(int v, int hi) { return v < 0 ? 0 : v > hi ? hi : v; }

JNIEXPORT jlong JNICALL Java_dev_pov_tv_PreviewDecoder_nbOpen(JNIEnv *env, jobject self, jstring name, jint threads) {
    if (avcodec_version() >> 16 != LAVC_MAJOR) return 0;
    /* Only what the film leaves over. The decoder's own threads take this over from the thread that opens it. */
    struct sched_param idle = {0};
    setpriority(PRIO_PROCESS, 0, 19);
    sched_setscheduler(0, 5 /* SCHED_IDLE */, &idle);
    tables();
    const char *text = (*env)->GetStringUTFChars(env, name, 0);
    if (!text) return 0;
    const AVCodec *codec = avcodec_find_decoder_by_name(text);
    (*env)->ReleaseStringUTFChars(env, name, text);
    if (!codec) return 0;
    AVCodecContext *c = avcodec_alloc_context3(codec);
    if (!c) return 0;
    AVDictionary *options = 0;
    av_dict_set(&options, "threads", threads > 1 ? "2" : "1", 0);
    av_dict_set(&options, "thread_type", "slice", 0);
    av_dict_set(&options, "flags", "+low_delay+output_corrupt", 0);
    av_dict_set(&options, "flags2", "+showall", 0);
    av_dict_set(&options, "skip_loop_filter", "all", 0);                         /* not seen at this size, a third faster */
    int failed = avcodec_open2(c, codec, &options);
    av_dict_free(&options);
    if (failed < 0) { avcodec_free_context(&c); return 0; }
    return (jlong)(intptr_t)c;
}

JNIEXPORT void JNICALL Java_dev_pov_tv_PreviewDecoder_nbClose(JNIEnv *env, jobject self, jlong handle) {
    AVCodecContext *c = (AVCodecContext *)(intptr_t)handle;
    if (c) avcodec_free_context(&c);
}

/* How a sample is stored: bytes per sample, step between samples of a plane, bits, chroma shifts. */
typedef struct { int bytes, bits, cx, cy; } Layout;
static int layout(int format, Layout *l) {
    const char *n = av_get_pix_fmt_name(format);
    if (!n) return 0;
    if (!strncmp(n, "yuvj", 4)) n += 4; else if (!strncmp(n, "yuv", 3)) n += 3; else return 0;
    if (!strncmp(n, "420p", 4)) l->cx = l->cy = 1;
    else if (!strncmp(n, "422p", 4)) { l->cx = 1; l->cy = 0; }
    else if (!strncmp(n, "444p", 4)) l->cx = l->cy = 0;
    else return 0;
    n += 4;
    if (!*n) { l->bits = 8; l->bytes = 1; return 1; }
    if (!strcmp(n, "10le")) l->bits = 10; else if (!strcmp(n, "12le")) l->bits = 12; else return 0;
    l->bytes = 2;
    return 1;
}
/* The average of up to 4 x 4 samples spread over a cell, as 0..1023. */
static int cell(const uint8_t *plane, int stride, const Layout *l, int x0, int x1, int y0, int y1) {
    int sx = (x1 - x0 + 3) / 4, sy = (y1 - y0 + 3) / 4, sum = 0, count = 0;
    if (sx < 1) sx = 1; if (sy < 1) sy = 1;
    for (int y = y0; y < y1; y += sy) {
        const uint8_t *row = plane + (intptr_t)y * stride;
        for (int x = x0; x < x1; x += sx) { sum += l->bytes == 1 ? row[x] : ((const uint16_t *)row)[x]; count++; }
    }
    if (!count) return 0;
    return l->bits == 8 ? sum * 4 / count : l->bits == 10 ? sum / count : sum / count / 4;
}

/* [width, height, ARGB pixels...], or null when the keyframe doesn't decode. */
JNIEXPORT jintArray JNICALL Java_dev_pov_tv_PreviewDecoder_nbDecode(JNIEnv *env, jobject self, jlong handle, jbyteArray data,
                                                                  jint size, jint width, jint light, jboolean wide, jboolean full) {
    AVCodecContext *c = (AVCodecContext *)(intptr_t)handle;
    if (!c || size <= 0 || size > (*env)->GetArrayLength(env, data)) return 0;
    Packet *packet = av_packet_alloc(); Frame *frame = av_frame_alloc();
    jintArray result = 0; int *out = 0;
    if (!packet || !frame || av_new_packet(packet, size) < 0) goto done;
    (*env)->GetByteArrayRegion(env, data, 0, size, (jbyte *)packet->data);
    int sent = avcodec_send_packet(c, packet);
    avcodec_send_packet(c, 0);                                                   /* nothing follows: the picture now */
    int got = sent < 0 ? sent : avcodec_receive_frame(c, frame);
    avcodec_flush_buffers(c);
    Layout l;
    if (got < 0 || frame->width < 16 || frame->height < 16 || !layout(frame->format, &l)) goto done;
    int w = width < frame->width ? width : frame->width;
    int h = (int)((int64_t)frame->height * w / frame->width); if (h < 1) h = 1;
    if (!(out = malloc((size_t)(w * h + 2) * sizeof(int)))) goto done;
    out[0] = w; out[1] = h;
    int cw = (frame->width + l.cx) >> l.cx, ch = (frame->height + l.cy) >> l.cy;
    /* BT.2020, BT.709 and, for small old pictures, BT.601. */
    float kr = wide ? 0.2627f : frame->height < 720 ? 0.299f : 0.2126f, kb = wide ? 0.0593f : frame->height < 720 ? 0.114f : 0.0722f;
    float kg = 1 - kr - kb, ys = full ? 1 / 1023.f : 1 / 876.f, cs = full ? 1 / 1023.f : 1 / 896.f, y0 = full ? 0 : 64;
    float rv = 2 * (1 - kr), bu = 2 * (1 - kb), gu = -bu * kb / kg, gv = -rv * kr / kg;
    const float *curve = light == HLG ? hlg_light : pq_light;
    for (int y = 0; y < h; y++) {
        int ya = (int)((int64_t)y * frame->height / h), yb = (int)((int64_t)(y + 1) * frame->height / h);
        int ca = y * ch / h, cb = (y + 1) * ch / h; if (cb <= ca) cb = ca + 1;
        for (int x = 0; x < w; x++) {
            int xa = (int)((int64_t)x * frame->width / w), xb = (int)((int64_t)(x + 1) * frame->width / w);
            int da = x * cw / w, db = (x + 1) * cw / w; if (db <= da) db = da + 1;
            float Y = cell(frame->data[0], frame->linesize[0], &l, xa, xb, ya, yb);
            float U = cell(frame->data[1], frame->linesize[1], &l, da, db, ca, cb) - 512;
            float V = cell(frame->data[2], frame->linesize[2], &l, da, db, ca, cb) - 512;
            float r, g, b;
            if (light == DV5) {
                /* Dolby Vision profile 5 has no ordinary picture under it: IPT to LMS to BT.2020 light. */
                float i = Y / 1023, p = U / 1023, t = V / 1023;
                float L = pq_light[clip((int)((i + 0.0975f * p + 0.2052f * t) * 1023), 1023)];
                float M = pq_light[clip((int)((i - 0.1139f * p + 0.1332f * t) * 1023), 1023)];
                float S = pq_light[clip((int)((i + 0.0326f * p - 0.6769f * t) * 1023), 1023)];
                r = 3.06441879f * L - 2.16597676f * M + 0.10155818f * S;
                g = -0.65612108f * L + 1.78554118f * M - 0.12943749f * S;
                b = 0.01736321f * L - 0.04725154f * M + 1.03004253f * S;
            } else {
                Y = (Y - y0) * ys; U *= cs; V *= cs;
                r = Y + rv * V; g = Y + gu * U + gv * V; b = Y + bu * U;
                if (light == SDR) {
                    out[2 + y * w + x] = (int)(0xFF000000u | (unsigned)clip((int)(r * 255 + .5f), 255) << 16
                        | (unsigned)clip((int)(g * 255 + .5f), 255) << 8 | (unsigned)clip((int)(b * 255 + .5f), 255));
                    continue;
                }
                r = curve[clip((int)(r * 1023), 1023)]; g = curve[clip((int)(g * 1023), 1023)]; b = curve[clip((int)(b * 1023), 1023)];
            }
            /* BT.2020 to BT.709, then highlights rolled off so bright scenes keep their shapes. */
            float R = 1.6605f * r - 0.5876f * g - 0.0728f * b, G = -0.1246f * r + 1.1329f * g - 0.0083f * b, B = -0.0182f * r - 0.1006f * g + 1.1187f * b;
            if (R < 0) R = 0; if (G < 0) G = 0; if (B < 0) B = 0;
            float top = R > G ? (R > B ? R : B) : (G > B ? G : B);
            float k = top > 0 ? (1 + top / 25) / (1 + top) * 1.35f : 0;
            if (k * top > 1) k = 1 / top;
            out[2 + y * w + x] = (int)(0xFF000000u | (unsigned)gamma_out[clip((int)(R * k * 4096), 4096)] << 16
                | (unsigned)gamma_out[clip((int)(G * k * 4096), 4096)] << 8 | gamma_out[clip((int)(B * k * 4096), 4096)]);
        }
    }
    result = (*env)->NewIntArray(env, w * h + 2);
    if (result) (*env)->SetIntArrayRegion(env, result, 0, w * h + 2, out);
done:
    free(out);
    av_packet_free(&packet); av_frame_free(&frame);
    return result;
}
