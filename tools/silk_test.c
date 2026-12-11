/*
 * silk_test.c —— 桌面端复现 JNI pcmToSilk/silkToPcm 逻辑，打印每帧真实返回码。
 * 用法：silk_test decode <in.silk> <out.pcm> [hz]
 *       silk_test encode <in.pcm> <out.silk> <hz> <pcm_hz> <channels>
 */
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>

#include "SKP_Silk_SDK_API.h"

#define SILK_HEADER "#!SILK_V3"
#define SILK_HEADER_LEN 9
#define MAX_FRAME_BYTES 1600

static short *read_pcm16(const char *path, long *out_frames, int channels) {
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    fseek(f, 0, SEEK_END);
    long size = ftell(f);
    rewind(f);
    if (size <= 0) { fclose(f); return NULL; }
    unsigned char *raw = malloc((size_t) size);
    if (!raw) { fclose(f); return NULL; }
    if (fread(raw, 1, (size_t) size, f) != (size_t) size) { free(raw); fclose(f); return NULL; }
    fclose(f);
    int ch = channels < 1 ? 1 : channels;
    long frames = size / (2 * ch);
    short *out = malloc((size_t) frames * sizeof(short));
    if (!out) { free(raw); return NULL; }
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

static short *resample_linear(const short *in, long frames, int from, int to, long *out_frames) {
    if (from == to) {
        short *copy = malloc((size_t) frames * sizeof(short));
        if (copy) memcpy(copy, in, (size_t) frames * sizeof(short));
        *out_frames = frames;
        return copy;
    }
    long out_n = (long) ((double) frames * to / from);
    short *out = malloc((size_t) out_n * sizeof(short));
    double step = (double) from / (double) to;
    double pos = 0.0;
    for (long i = 0; i < out_n; i++) {
        long i0 = (long) pos; if (i0 >= frames) i0 = frames - 1;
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

static int do_decode(const char *silk_path, const char *pcm_path, int hz) {
    int sample_rate = hz > 0 ? hz : 24000;
    FILE *in = fopen(silk_path, "rb");
    if (!in) { printf("!! open %s\n", silk_path); return 1; }
    unsigned char header[16] = {0};
    size_t hn = fread(header, 1, sizeof(header), in);
    int offset = -1;
    if (hn >= SILK_HEADER_LEN && memcmp(header, SILK_HEADER, SILK_HEADER_LEN) == 0) offset = SILK_HEADER_LEN;
    else if (hn >= SILK_HEADER_LEN + 1 && header[0] == 0x02 && memcmp(header + 1, SILK_HEADER, SILK_HEADER_LEN) == 0) offset = SILK_HEADER_LEN + 1;
    if (offset < 0) { printf("!! not silk header\n"); fclose(in); return 1; }
    fseek(in, offset, SEEK_SET);

    SKP_int32 dec_size = 0;
    SKP_Silk_SDK_Get_Decoder_Size(&dec_size);
    void *dec_state = malloc((size_t) dec_size);
    SKP_SILK_SDK_DecControlStruct dctl;
    memset(&dctl, 0, sizeof(dctl));
    dctl.API_sampleRate = sample_rate;
    printf("InitDecoder ret=%d size=%d\n", SKP_Silk_SDK_InitDecoder(dec_state), dec_size);

    FILE *out = fopen(pcm_path, "wb");
    int frame_samples = sample_rate / 50;
    SKP_int16 out_buf[1200];
    unsigned char payload[MAX_FRAME_BYTES];
    long frames = 0;
    while (1) {
        unsigned char len_buf[2];
        if (fread(len_buf, 1, 2, in) != 2) break;
        int len = len_buf[0] | (len_buf[1] << 8);
        if (len <= 0 || len > MAX_FRAME_BYTES) break;
        if (fread(payload, 1, (size_t) len, in) != (size_t) len) break;
        SKP_int16 n_out = (SKP_int16) frame_samples;
        SKP_int ret = SKP_Silk_SDK_Decode(dec_state, &dctl, 0, payload, len, out_buf, &n_out);
        if (frames < 5 || ret != 0) {
            printf("frame %ld: len=%d ret=%d nOut=%d frameSize=%d framesPerPacket=%d\n",
                   frames, len, (int) ret, (int) n_out, dctl.frameSize, dctl.framesPerPacket);
        }
        if (ret < 0) { printf("!! decode error\n"); break; }
        fwrite(out_buf, sizeof(SKP_int16), (size_t) n_out, out);
        frames++;
    }
    printf("decoded %ld frames -> %s\n", frames, pcm_path);
    fclose(out); fclose(in); free(dec_state);
    return 0;
}

static int do_encode(const char *pcm_path, const char *silk_path, int hz, int pcm_hz, int channels) {
    int sample_rate = hz == 8000 || hz == 12000 || hz == 16000 || hz == 24000 ? hz : 24000;
    long frames = 0;
    short *pcm_data = read_pcm16(pcm_path, &frames, channels < 1 ? 1 : channels);
    if (!pcm_data || frames <= 0) { printf("!! read pcm\n"); return 1; }
    printf("pcm frames=%ld @%dHz ch=%d\n", frames, pcm_hz, channels);

    long resampled_frames = 0;
    short *samples = resample_linear(pcm_data, frames, pcm_hz > 0 ? pcm_hz : sample_rate, sample_rate, &resampled_frames);
    free(pcm_data);
    printf("resampled=%ld @%dHz\n", resampled_frames, sample_rate);

    SKP_int32 enc_size = 0;
    SKP_Silk_SDK_Get_Encoder_Size(&enc_size);
    void *enc_state = malloc((size_t) enc_size);

    SKP_SILK_SDK_EncControlStruct ctl;
    memset(&ctl, 0, sizeof(ctl));
    printf("InitEncoder ret=%d\n", SKP_Silk_SDK_InitEncoder(enc_state, &ctl));
    /* 与 JNI 修复一致：InitEncoder 会清空 ctl，参数必须在它之后填 */
    ctl.API_sampleRate = sample_rate;
    ctl.maxInternalSampleRate = sample_rate;
    ctl.packetSize = sample_rate / 50;
    ctl.packetLossPercentage = 0;
    ctl.complexity = 2;
    ctl.useInBandFEC = 0;
    ctl.useDTX = 0;
    ctl.bitRate = 24000;
    printf("ctl after re-fill: api=%d max=%d packetSize=%d bitrate=%d\n",
           ctl.API_sampleRate, ctl.maxInternalSampleRate, ctl.packetSize, ctl.bitRate);

    FILE *out = fopen(silk_path, "wb");
    fwrite(SILK_HEADER, 1, SILK_HEADER_LEN, out);

    int frame_samples = sample_rate / 50;
    SKP_int16 in_buf[1200];
    SKP_uint8 payload[MAX_FRAME_BYTES];
    long ok_frames = 0, fail_frame = -1;
    for (long offset = 0; offset < resampled_frames; offset += frame_samples) {
        long remain = resampled_frames - offset;
        int count = remain >= frame_samples ? frame_samples : (int) remain;
        for (int i = 0; i < frame_samples; i++) {
            in_buf[i] = i < count ? samples[offset + i] : 0;
        }
        SKP_int16 n_bytes = MAX_FRAME_BYTES;
        SKP_int ret = SKP_Silk_SDK_Encode(enc_state, &ctl, in_buf, frame_samples, payload, &n_bytes);
        if (offset < 80 || ret < 0) {
            printf("frame %ld: ret=%d nBytes=%d", offset / frame_samples, (int) ret, (int) n_bytes);
            if (ret != 0) printf("   <-- 返回值非0");
            printf("\n");
        }
        if (ret < 0 || n_bytes <= 0) { fail_frame = offset / frame_samples; break; }
        unsigned char len[2];
        len[0] = (unsigned char) (n_bytes & 0xFF);
        len[1] = (unsigned char) ((n_bytes >> 8) & 0xFF);
        fwrite(len, 1, 2, out);
        fwrite(payload, 1, (size_t) n_bytes, out);
        ok_frames++;
    }
    printf("encoded %ld frames, fail_frame=%ld -> %s\n", ok_frames, fail_frame, silk_path);
    fclose(out); free(enc_state); free(samples);
    return fail_frame >= 0 ? 2 : 0;
}

int main(int argc, char **argv) {
    if (argc < 4) { printf("usage: silk_test decode|encode ...\n"); return 1; }
    if (!strcmp(argv[1], "decode")) {
        int hz = argc > 4 ? atoi(argv[4]) : 24000;
        return do_decode(argv[2], argv[3], hz);
    }
    if (!strcmp(argv[1], "encode")) {
        int hz = argc > 4 ? atoi(argv[4]) : 24000;
        int pcm_hz = argc > 5 ? atoi(argv[5]) : hz;
        int ch = argc > 6 ? atoi(argv[6]) : 1;
        return do_encode(argv[2], argv[3], hz, pcm_hz, ch);
    }
    return 1;
}
