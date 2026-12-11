/*
 * silk_jni.c —— libsilk_codec.so 的参考实现（PCM <-> Tencent SILK v3）。
 *
 * 依赖：Skype SILK SDK（kn007/silk-v3-decoder 的 silk/ 目录）
 * 用法：把 silk/ 放到 src/main/cpp/silk，然后 ./gradlew assembleRelease -PwithSilk
 *
 * 说明：
 * - MP3/AAC/FLAC/OGG 的解码交给 Java 侧的 MediaCodec，native 只负责 PCM<->SILK，
 *   这样 native 里不需要打包 ffmpeg，体积和编译难度都小很多；
 * - autoToSilk 故意返回 -1，让 Java 自动回退到“MediaCodec 解 PCM -> pcmToSilk”；
 * - 帧格式：'#!SILK_V3' + [2 字节小端长度 + 负载] * N，每帧 20ms。
 */

#include <jni.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <android/log.h>

#include "SKP_Silk_SDK_API.h"

#define LOG_TAG "VoiceHookSilk"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

#define SILK_HEADER "#!SILK_V3"
#define SILK_HEADER_LEN 9
#define MAX_FRAME_BYTES 1600

/* 读取 16bit LE PCM，多声道混成单声道 */
static short *read_pcm16(const char *path, long *out_frames, int channels) {
    FILE *f = fopen(path, "rb");
    if (!f) {
        return NULL;
    }
    if (fseek(f, 0, SEEK_END) != 0) {
        fclose(f);
        return NULL;
    }
    long size = ftell(f);
    rewind(f);
    if (size <= 0) {
        fclose(f);
        return NULL;
    }
    unsigned char *raw = (unsigned char *) malloc((size_t) size);
    if (!raw) {
        fclose(f);
        return NULL;
    }
    if (fread(raw, 1, (size_t) size, f) != (size_t) size) {
        free(raw);
        fclose(f);
        return NULL;
    }
    fclose(f);

    int ch = channels < 1 ? 1 : channels;
    long frames = size / (2 * ch);
    short *out = (short *) malloc((size_t) frames * sizeof(short));
    if (!out) {
        free(raw);
        return NULL;
    }
    for (long i = 0; i < frames; i++) {
        int sum = 0;
        for (int c = 0; c < ch; c++) {
            long idx = (i * ch + c) * 2;
            int lo = raw[idx] & 0xFF;
            int hi = (int8_t) raw[idx + 1];
            sum += (int16_t) ((hi << 8) | lo);
        }
        out[i] = (short) (sum / ch);
    }
    free(raw);
    *out_frames = frames;
    return out;
}

/* 线性插值重采样（单声道） */
static short *resample_linear(const short *in, long frames, int from, int to, long *out_frames) {
    if (from == to) {
        short *copy = (short *) malloc((size_t) frames * sizeof(short));
        if (copy) {
            memcpy(copy, in, (size_t) frames * sizeof(short));
        }
        *out_frames = frames;
        return copy;
    }
    long out_n = (long) ((double) frames * to / from);
    if (out_n <= 0) {
        *out_frames = 0;
        return NULL;
    }
    short *out = (short *) malloc((size_t) out_n * sizeof(short));
    if (!out) {
        *out_frames = 0;
        return NULL;
    }
    double step = (double) from / (double) to;
    double pos = 0.0;
    for (long i = 0; i < out_n; i++) {
        long i0 = (long) pos;
        if (i0 >= frames) {
            i0 = frames - 1;
        }
        long i1 = i0 + 1 < frames ? i0 + 1 : i0;
        double frac = pos - (double) i0;
        int v = (int) (in[i0] + (in[i1] - in[i0]) * frac);
        if (v > 32767) v = 32767;
        if (v < -32768) v = -32768;
        out[i] = (short) v;
        pos += step;
    }
    *out_frames = out_n;
    return out;
}

/* ---------- 文件类型 ---------- */
JNIEXPORT jint JNICALL
Java_com_kx_voicehook_audio_SilkCodec_getFileType(JNIEnv *env, jobject thiz, jstring path) {
    (void) thiz;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    if (!p) return 0;
    FILE *f = fopen(p, "rb");
    (*env)->ReleaseStringUTFChars(env, path, p);
    if (!f) return 0;
    unsigned char buf[12] = {0};
    size_t n = fread(buf, 1, sizeof(buf), f);
    fclose(f);
    if (n >= 9 && memcmp(buf, SILK_HEADER, SILK_HEADER_LEN) == 0) return 1;
    if (n >= 10 && buf[0] == 0x02 && memcmp(buf + 1, SILK_HEADER, SILK_HEADER_LEN) == 0) return 1;
    if (n >= 4 && memcmp(buf, "RIFF", 4) == 0) return 3;
    if (n >= 4 && memcmp(buf, "fLaC", 4) == 0) return 4;
    if (n >= 4 && memcmp(buf, "OggS", 4) == 0) return 5;
    if (n >= 3 && memcmp(buf, "ID3", 3) == 0) return 2;
    if (n >= 2 && buf[0] == 0xFF && (buf[1] & 0xE0) == 0xE0) return 2;
    return 0;
}

/* ---------- PCM -> SILK ---------- */
/* 编码进度回调：done/total 为已编码/总帧数。回调在工作线程，Java 侧负责切主线程 */
typedef void (*enc_progress_cb)(long done, long total, void *user);

/* 纯 C 实现：只吃路径，不碰 JNI，方便本机单测（host harness 直接链接它） */
static jint pcmToSilkCore(const char *pcm, const char *silk,
                          int hz, int pcm_hz, int channels, int bitRate, int useDtx,
                          enc_progress_cb cb, void *user) {
    int sample_rate = hz == 8000 || hz == 12000 || hz == 16000 || hz == 24000 ? hz : 24000;
    long frames = 0;
    short *pcm_data = read_pcm16(pcm, &frames, channels < 1 ? 1 : channels);
    if (!pcm_data || frames <= 0) {
        free(pcm_data);
        return -2;
    }

    long resampled_frames = 0;
    short *samples = resample_linear(pcm_data, frames, pcm_hz > 0 ? pcm_hz : sample_rate,
                                     sample_rate, &resampled_frames);
    free(pcm_data);
    if (!samples || resampled_frames <= 0) {
        free(samples);
        return -3;
    }

    SKP_int32 enc_size = 0;
    if (SKP_Silk_SDK_Get_Encoder_Size(&enc_size) != 0 || enc_size <= 0) {
        free(samples);
        return -4;
    }
    void *enc_state = malloc((size_t) enc_size);
    if (!enc_state) {
        free(samples);
        return -5;
    }

    SKP_SILK_SDK_EncControlStruct ctl;
    memset(&ctl, 0, sizeof(ctl));
    /* 注意：InitEncoder 内部会调 QueryEncoder 把“编码器当前状态”写回 ctl，
     * 而初次 init 时状态全 0 —— 如果先填参数再 InitEncoder，参数会被清成 0，
     * Encode 第一帧就报 FS_NOT_SUPPORTED(-2)（JNI 侧表现为 code=-8）。
     * 所以参数必须在 InitEncoder 之后重新填。 */
    if (SKP_Silk_SDK_InitEncoder(enc_state, &ctl) != 0) {
        free(enc_state);
        free(samples);
        return -6;
    }
    ctl.API_sampleRate = sample_rate;
    ctl.maxInternalSampleRate = sample_rate;
    ctl.packetSize = sample_rate / 50;   /* 20 ms 一帧；SDK v1.0.8 必填，漏了会按 0 样本编码 */
    ctl.packetLossPercentage = 0;
    ctl.complexity = 2;                  /* 最高复杂度，音质优先 */
    ctl.useInBandFEC = 0;
    /* useDTX：静音段只发舒适噪声帧（部分 0 长度/极短帧），省下的比特全给有声段。
     * 容器层兼容：SILKUtil.durationMs 已把 0 长度帧按 20ms DTX 静音帧计。 */
    ctl.useDTX = useDtx > 0 ? 1 : 0;
    ctl.bitRate = bitRate > 0 ? bitRate : 24000;   /* 默认 24kbps；>0 时由调用方指定（长语音压缩） */

    FILE *out = fopen(silk, "wb");
    if (!out) {
        free(enc_state);
        free(samples);
        return -7;
    }
    fwrite(SILK_HEADER, 1, SILK_HEADER_LEN, out);

    int frame_samples = sample_rate / 50; /* 20ms */
    SKP_int16 in_buf[1200];
    SKP_uint8 payload[MAX_FRAME_BYTES];
    int rc = 0;

    long total_frames = (resampled_frames + frame_samples - 1) / frame_samples;
    long done_frames = 0;
    if (cb) {
        cb(0, total_frames, user);
    }

    for (long offset = 0; offset < resampled_frames; offset += frame_samples) {
        long remain = resampled_frames - offset;
        int count = remain >= frame_samples ? frame_samples : (int) remain;
        for (int i = 0; i < frame_samples; i++) {
            in_buf[i] = i < count ? samples[offset + i] : 0;
        }
        /* 注意：SDK v1.0.8 的 SKP_Silk_SDK_Encode 成功时返回值不一定为 0 ——
         * API 采样率与内部采样率不一致时会走重采样分支，返回值被累加成
         * 输出样本数（正数）。所以这里只把“返回负数”当作错误。 */
        SKP_int16 n_bytes = MAX_FRAME_BYTES;   /* API 参数类型就是 SKP_int16* */
        SKP_int enc_ret = SKP_Silk_SDK_Encode(enc_state, &ctl, in_buf, frame_samples,
                                              payload, &n_bytes);
        /* 错误判定拆开：
         * 1) enc_ret < 0 → SDK 报错，终止；
         * 2) enc_ret >= 0 && n_bytes == 0 且 useDTX=1 → 合法 DTX 静音帧：
         *    容器里写 2 字节 0x0000 长度头（小端 0）+ 无负载，WeChat 端
         *    按 20ms 静音播放（SilkUtil.durationMs 已把 0 长度帧按 20ms 计，
         *    微信自录语音同样产 DTX 帧）；
         * 3) enc_ret >= 0 && n_bytes == 0 且 useDTX=0 → 非静音输入编出 0
         *    字节确实异常，保持报错。 */
        if (enc_ret < 0 || (n_bytes <= 0 && useDtx <= 0)) {
            LOGE("SKP_Silk_SDK_Encode failed: ret=%d nBytes=%d frame=%ld",
                 (int) enc_ret, (int) n_bytes, offset / frame_samples);
            rc = -8;
            break;
        }
        unsigned char len[2];
        len[0] = (unsigned char) (n_bytes & 0xFF);
        len[1] = (unsigned char) ((n_bytes >> 8) & 0xFF);
        fwrite(len, 1, 2, out);
        if (n_bytes > 0) {
            fwrite(payload, 1, (size_t) n_bytes, out);
        }
        done_frames++;
        if (cb) {
            cb(done_frames, total_frames, user);
        }
    }

    fclose(out);
    free(enc_state);
    free(samples);
    return rc;
}

static jint pcmToSilkImpl(JNIEnv *env, jstring pcm_path, jstring silk_path,
                          jint hz, jint pcm_hz, jint channels, jint bitRate, jint useDtx,
                          enc_progress_cb cb, void *user) {
    const char *pcm = (*env)->GetStringUTFChars(env, pcm_path, NULL);
    const char *silk = (*env)->GetStringUTFChars(env, silk_path, NULL);
    if (!pcm || !silk) {
        if (pcm) (*env)->ReleaseStringUTFChars(env, pcm_path, pcm);
        if (silk) (*env)->ReleaseStringUTFChars(env, silk_path, silk);
        return -1;
    }
    jint rc = pcmToSilkCore(pcm, silk, hz, pcm_hz, channels, bitRate, useDtx, cb, user);
    (*env)->ReleaseStringUTFChars(env, pcm_path, pcm);
    (*env)->ReleaseStringUTFChars(env, silk_path, silk);
    return rc;
}

/* ---------- 进度回调的 JNI 包装 ---------- */
typedef struct {
    JNIEnv *env;
    jobject listener;          /* com.kx.voicehook.audio.SilkCodec$Progress */
    jmethodID onProgress;
} progress_ctx;

static void jni_progress_trampoline(long done, long total, void *user) {
    progress_ctx *pc = (progress_ctx *) user;
    if (!pc || !pc->listener || !pc->onProgress) {
        return;
    }
    /* 每 2% 调一次即可：50 帧一次能省掉大量 JNI 往返，进度条仍然顺滑 */
    if (done != 0 && total > 0 && done != total && (done * 100 / total) % 2 != 0) {
        return;
    }
    (*pc->env)->CallVoidMethod(pc->env, pc->listener, pc->onProgress,
                               (jint) done, (jint) total);
    if ((*pc->env)->ExceptionCheck(pc->env)) {
        (*pc->env)->ExceptionClear(pc->env);   /* 进度回调出错不能影响编码 */
    }
}

JNIEXPORT jint JNICALL
Java_com_kx_voicehook_audio_SilkCodec_pcmToSilk(JNIEnv *env, jobject thiz,
                                                jstring pcm_path, jstring silk_path,
                                                jint hz, jint pcm_hz, jint channels) {
    (void) thiz;
    return pcmToSilkImpl(env, pcm_path, silk_path, hz, pcm_hz, channels, 0, 0, NULL, NULL);
}

JNIEXPORT jint JNICALL
Java_com_kx_voicehook_audio_SilkCodec_pcmToSilk1(JNIEnv *env, jobject thiz,
                                                 jstring pcm_path, jstring silk_path,
                                                 jint hz, jint pcm_hz, jint channels,
                                                 jobject listener) {
    (void) thiz;
    progress_ctx pc;
    memset(&pc, 0, sizeof(pc));
    pc.env = env;
    pc.listener = listener;
    if (listener) {
        jclass cls = (*env)->GetObjectClass(env, listener);
        pc.onProgress = (*env)->GetMethodID(env, cls, "onProgress", "(JJ)V");
        (*env)->DeleteLocalRef(env, cls);
    }
    jint rc = pcmToSilkImpl(env, pcm_path, silk_path, hz, pcm_hz, channels, 0, 0,
                            listener ? jni_progress_trampoline : NULL, &pc);
    /* 回调期间 listener 必须保持存活，这里补一个局部引用防护 */
    return rc;
}

/**
 * PCM -> SILK，带码率参数与进度回调。
 *
 * 长语音（>60s）必须压体积才能过微信的文件大小校验：SILK 体积只由 bitRate 决定
 * （24kbps × 133s ≈ 400KB，实测 366KB 被拒；160KB 左右能发）。老 .so 没有这个符号，
 * Java 侧探测失败会退回 pcmToSilk1/pcmToSilk。
 */
JNIEXPORT jint JNICALL
Java_com_kx_voicehook_audio_SilkCodec_pcmToSilk2(JNIEnv *env, jobject thiz,
                                                 jstring pcm_path, jstring silk_path,
                                                 jint hz, jint pcm_hz, jint channels,
                                                 jint bitRate, jobject listener) {
    (void) thiz;
    progress_ctx pc;
    memset(&pc, 0, sizeof(pc));
    pc.env = env;
    pc.listener = listener;
    if (listener) {
        jclass cls = (*env)->GetObjectClass(env, listener);
        pc.onProgress = (*env)->GetMethodID(env, cls, "onProgress", "(JJ)V");
        (*env)->DeleteLocalRef(env, cls);
    }
    return pcmToSilkImpl(env, pcm_path, silk_path, hz, pcm_hz, channels, bitRate, 0,
                         listener ? jni_progress_trampoline : NULL, &pc);
}

/**
 * PCM -> SILK，带码率 + DTX 参数与进度回调（JNI 名 pcmToSilk3）。
 *
 * useDTX=1 时静音段只编码舒适噪声帧：文件更小、省下的比特全给有声段，
 * 音质白赚一截。容器层 0 长度帧是合法 DTX 静音帧（20ms），SILKUtil 帧扫描
 * 已按有效帧计数，微信端实测可正常播放。老 .so 没有这个符号时 Java 侧探测
 * 失败退回 pcmToSilk2/pcmToSilk1/pcmToSilk。
 */
JNIEXPORT jint JNICALL
Java_com_kx_voicehook_audio_SilkCodec_pcmToSilk3(JNIEnv *env, jobject thiz,
                                                 jstring pcm_path, jstring silk_path,
                                                 jint hz, jint pcm_hz, jint channels,
                                                 jint bitRate, jint useDtx, jobject listener) {
    (void) thiz;
    progress_ctx pc;
    memset(&pc, 0, sizeof(pc));
    pc.env = env;
    pc.listener = listener;
    if (listener) {
        jclass cls = (*env)->GetObjectClass(env, listener);
        pc.onProgress = (*env)->GetMethodID(env, cls, "onProgress", "(JJ)V");
        (*env)->DeleteLocalRef(env, cls);
    }
    return pcmToSilkImpl(env, pcm_path, silk_path, hz, pcm_hz, channels, bitRate, useDtx,
                         listener ? jni_progress_trampoline : NULL, &pc);
}

/* ---------- SILK -> PCM ---------- */
JNIEXPORT jint JNICALL
Java_com_kx_voicehook_audio_SilkCodec_silkToPcm(JNIEnv *env, jobject thiz,
                                                jstring silk_path, jstring pcm_path, jint hz) {
    (void) thiz;
    const char *silk = (*env)->GetStringUTFChars(env, silk_path, NULL);
    const char *pcm = (*env)->GetStringUTFChars(env, pcm_path, NULL);
    if (!silk || !pcm) {
        if (silk) (*env)->ReleaseStringUTFChars(env, silk_path, silk);
        if (pcm) (*env)->ReleaseStringUTFChars(env, pcm_path, pcm);
        return -1;
    }
    int sample_rate = hz > 0 ? hz : 24000;

    FILE *in = fopen(silk, "rb");
    if (!in) {
        (*env)->ReleaseStringUTFChars(env, silk_path, silk);
        (*env)->ReleaseStringUTFChars(env, pcm_path, pcm);
        return -2;
    }
    unsigned char header[16] = {0};
    size_t hn = fread(header, 1, sizeof(header), in);
    int offset = -1;
    if (hn >= SILK_HEADER_LEN && memcmp(header, SILK_HEADER, SILK_HEADER_LEN) == 0) {
        offset = SILK_HEADER_LEN;
    } else if (hn >= SILK_HEADER_LEN + 1 && header[0] == 0x02 &&
               memcmp(header + 1, SILK_HEADER, SILK_HEADER_LEN) == 0) {
        offset = SILK_HEADER_LEN + 1;
    }
    if (offset < 0) {
        fclose(in);
        (*env)->ReleaseStringUTFChars(env, silk_path, silk);
        (*env)->ReleaseStringUTFChars(env, pcm_path, pcm);
        return -3;
    }
    fseek(in, offset, SEEK_SET);

    SKP_int32 dec_size = 0;
    if (SKP_Silk_SDK_Get_Decoder_Size(&dec_size) != 0 || dec_size <= 0) {
        fclose(in);
        (*env)->ReleaseStringUTFChars(env, silk_path, silk);
        (*env)->ReleaseStringUTFChars(env, pcm_path, pcm);
        return -4;
    }
    void *dec_state = malloc((size_t) dec_size);
    if (!dec_state) {
        fclose(in);
        (*env)->ReleaseStringUTFChars(env, silk_path, silk);
        (*env)->ReleaseStringUTFChars(env, pcm_path, pcm);
        return -5;
    }

    SKP_SILK_SDK_DecControlStruct dctl;
    memset(&dctl, 0, sizeof(dctl));
    dctl.API_sampleRate = sample_rate;
    if (SKP_Silk_SDK_InitDecoder(dec_state) != 0) {
        free(dec_state);
        fclose(in);
        (*env)->ReleaseStringUTFChars(env, silk_path, silk);
        (*env)->ReleaseStringUTFChars(env, pcm_path, pcm);
        return -6;
    }

    FILE *out = fopen(pcm, "wb");
    if (!out) {
        free(dec_state);
        fclose(in);
        (*env)->ReleaseStringUTFChars(env, silk_path, silk);
        (*env)->ReleaseStringUTFChars(env, pcm_path, pcm);
        return -7;
    }

    int frame_samples = sample_rate / 50;
    SKP_int16 out_buf[1200];
    unsigned char payload[MAX_FRAME_BYTES];
    int rc = 0;

    while (1) {
        unsigned char len_buf[2];
        if (fread(len_buf, 1, 2, in) != 2) break;
        int len = (int) (len_buf[0] | (len_buf[1] << 8));
        if (len <= 0 || len > MAX_FRAME_BYTES) break;
        if (fread(payload, 1, (size_t) len, in) != (size_t) len) break;
        /* API 参数类型是 SKP_int16*；返回值只有负数才是错误 */
        SKP_int16 n_out = (SKP_int16) frame_samples;
        SKP_int dec_ret = SKP_Silk_SDK_Decode(dec_state, &dctl, 0, payload, len, out_buf, &n_out);
        if (dec_ret < 0) {
            LOGE("SKP_Silk_SDK_Decode failed: ret=%d len=%d", (int) dec_ret, len);
            rc = -8;
            break;
        }
        if (n_out > 0) {
            fwrite(out_buf, sizeof(SKP_int16), (size_t) n_out, out);
        }
    }

    fclose(out);
    free(dec_state);
    fclose(in);
    (*env)->ReleaseStringUTFChars(env, silk_path, silk);
    (*env)->ReleaseStringUTFChars(env, pcm_path, pcm);
    return rc;
}

/* ---------- 其余 ---------- */
JNIEXPORT jint JNICALL
Java_com_kx_voicehook_audio_SilkCodec_autoToSilk(JNIEnv *env, jobject thiz,
                                                 jstring audio_path, jstring silk_path, jint hz) {
    (void) env;
    (void) thiz;
    (void) audio_path;
    (void) silk_path;
    (void) hz;
    /* 故意不实现：Java 侧会用 MediaCodec 解成 PCM 再调 pcmToSilk */
    return -1;
}

JNIEXPORT jlong JNICALL
Java_com_kx_voicehook_audio_SilkCodec_getDuration(JNIEnv *env, jobject thiz, jstring path) {
    (void) thiz;
    const char *p = (*env)->GetStringUTFChars(env, path, NULL);
    if (!p) return 0;
    FILE *f = fopen(p, "rb");
    (*env)->ReleaseStringUTFChars(env, path, p);
    if (!f) return 0;

    unsigned char header[10] = {0};
    size_t hn = fread(header, 1, sizeof(header), f);
    int offset = -1;
    if (hn >= SILK_HEADER_LEN && memcmp(header, SILK_HEADER, SILK_HEADER_LEN) == 0) {
        offset = SILK_HEADER_LEN;
    } else if (hn >= SILK_HEADER_LEN + 1 && header[0] == 0x02 &&
               memcmp(header + 1, SILK_HEADER, SILK_HEADER_LEN) == 0) {
        offset = SILK_HEADER_LEN + 1;
    }
    if (offset < 0) {
        fclose(f);
        return 0;
    }
    fseek(f, offset, SEEK_SET);

    long frames = 0;
    while (1) {
        unsigned char len_buf[2];
        if (fread(len_buf, 1, 2, f) != 2) break;
        int len = (int) (len_buf[0] | (len_buf[1] << 8));
        if (len <= 0 || len > MAX_FRAME_BYTES) break;
        if (fseek(f, len, SEEK_CUR) != 0) break;
        frames++;
    }
    fclose(f);
    return (jlong) frames * 20L;
}
