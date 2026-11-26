/*
 * Decodes a file with FFmpeg's VA-API hwaccel the way players do: several pictures ahead of the
 * one being shown (mpv and Firefox queue decoded frames before presenting them), then writes the
 * pictures as raw NV12 in display order. Kestrel's AV1 path holds each frame until the next one,
 * so a tool that waits on every picture at once (ffmpeg's command line) would test only its
 * fallback. Built and run in the guest:
 *   gcc -O2 -o decode-ahead decode-ahead.c $(pkg-config --cflags --libs libavformat libavcodec libavutil)
 *   LIBVA_DRIVER_NAME=kestrel ./decode-ahead in.mkv out.yuv [ahead=6]
 */
#include <libavcodec/avcodec.h>
#include <libavformat/avformat.h>
#include <libavutil/hwcontext.h>
#include <libavutil/imgutils.h>
#include <stdio.h>
#include <stdlib.h>

static enum AVPixelFormat pick(AVCodecContext *c, const enum AVPixelFormat *f) {
    (void)c;
    for (; *f != AV_PIX_FMT_NONE; f++) if (*f == AV_PIX_FMT_VAAPI) return *f;
    return AV_PIX_FMT_NONE;
}

static void write_frame(FILE *out, AVFrame *hw) {
    AVFrame *sw = av_frame_alloc();
    if (av_hwframe_transfer_data(sw, hw, 0) == 0) {
        for (int y = 0; y < sw->height; y++) fwrite(sw->data[0] + (size_t)y * sw->linesize[0], 1, sw->width, out);
        for (int y = 0; y < sw->height / 2; y++) fwrite(sw->data[1] + (size_t)y * sw->linesize[1], 1, sw->width, out);
    }
    av_frame_free(&sw);
}

int main(int argc, char **argv) {
    if (argc < 3) { fprintf(stderr, "usage: decode-ahead in out [ahead]\n"); return 2; }
    int ahead = argc > 3 ? atoi(argv[3]) : 6;
    AVFormatContext *fmt = NULL;
    if (avformat_open_input(&fmt, argv[1], NULL, NULL) < 0 || avformat_find_stream_info(fmt, NULL) < 0) return 1;
    int si = av_find_best_stream(fmt, AVMEDIA_TYPE_VIDEO, -1, -1, NULL, 0);
    AVStream *st = fmt->streams[si];
    /* FFmpeg's own decoder (libdav1d, the default for AV1, has no hwaccel) */
    const AVCodec *dec = avcodec_find_decoder_by_name(st->codecpar->codec_id == AV_CODEC_ID_AV1 ? "av1" : avcodec_get_name(st->codecpar->codec_id));
    AVCodecContext *c = avcodec_alloc_context3(dec);
    avcodec_parameters_to_context(c, st->codecpar);
    AVBufferRef *dev = NULL;
    if (av_hwdevice_ctx_create(&dev, AV_HWDEVICE_TYPE_VAAPI, "/dev/dri/renderD128", NULL, 0) < 0) return 1;
    c->hw_device_ctx = av_buffer_ref(dev);
    c->get_format = pick;
    c->extra_hw_frames = ahead + 2;
    if (avcodec_open2(c, dec, NULL) < 0) return 1;
    FILE *out = fopen(argv[2], "wb");
    AVFrame **q = calloc(ahead + 1, sizeof *q);
    int nq = 0, written = 0;
    AVPacket *pkt = av_packet_alloc();
    int eof = 0;
    while (!eof) {
        if (av_read_frame(fmt, pkt) < 0) { eof = 1; avcodec_send_packet(c, NULL); }
        else if (pkt->stream_index == si) { avcodec_send_packet(c, pkt); av_packet_unref(pkt); }
        else { av_packet_unref(pkt); continue; }
        for (;;) {
            AVFrame *f = av_frame_alloc();
            if (avcodec_receive_frame(c, f) < 0) { av_frame_free(&f); break; }
            q[nq++] = f;
            if (nq > ahead) { write_frame(out, q[0]); written++; av_frame_free(&q[0]); memmove(q, q + 1, --nq * sizeof *q); }
        }
    }
    for (int i = 0; i < nq; i++) { write_frame(out, q[i]); written++; av_frame_free(&q[i]); }
    fclose(out);
    fprintf(stderr, "%d frames\n", written);
    return 0;
}
