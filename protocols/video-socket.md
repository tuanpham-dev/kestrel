# Video socket

The app's hardware video service (`compositor/src/video.rs`) listens on the Unix stream socket
named by `KESTREL_VIDEO_SOCKET` (`/run/kestrel/kestrel-video` in the guest). The guest's VA-API
driver (`guest/va-driver/kestrel_drv_video.c`) opens one connection per decoding context.

Every message is `u32 type, u32 size` followed by `size` payload bytes; integers are
little-endian.

## Client → app

| type | name    | payload |
|------|---------|---------|
| 1    | OPEN    | `u32 magic 0x4449564b ("KVID"), u32 version 1, u32 codec, u32 width, u32 height, u32 held` |
| 2    | DECODE  | `u64 tag, u64 reserved`, then one whole compressed picture |
| 3    | RELEASE | `u64 tag`: the client no longer uses that picture's buffer |
| 4    | FLUSH   | none: drop every queued and in-flight picture |

`codec`: 1 VP9, 2 AV1, 3 H.264, 4 HEVC (the app accepts what Android has a decoder for; the
driver advertises VP9 profile 0 and H.264 constrained baseline, main and high; for H.264 it rebuilds the SPS and PPS from VA's picture parameters and sends them before the slices when they change). `held`: how many pictures the client may hold at
once (the app clamps it to 4–40). `tag` names the picture's output; 0 means the picture shows
nothing (a VP9 hidden frame), so no FRAME comes for it.

## App → client

| type | name    | payload |
|------|---------|---------|
| 101  | OPENED  | `i32 status (0 or -errno), u32 held` |
| 102  | FRAME   | `u64 tag, u32 width, u32 height, u32 fourcc, u32 offset[2], u32 pitch[2], u32 reserved, u64 size`, with the picture's dma-buf attached (`SCM_RIGHTS`) |
| 103  | ERROR   | `i32 status`: the decoder failed; the connection closes |
| 104  | FLUSHED | none |
| 105  | EVICTED | `u64 tag`: the app took that picture's buffer back |

FRAMEs come in output order. `fourcc` is DRM NV12 (or NV21), linear; `width`/`height` are the
visible size, `size` the whole buffer. The buffer stays the client's until it sends RELEASE, the
connection closes, or the app evicts it: the app keeps at most `held` pictures out, and when one
more arrives the oldest goes back to the decoder (EVICTED). Players keep pictures in surfaces long
after showing them (pools, references, which Android keeps on its own), so the oldest is never one
on screen.

The same buffers can be attached to a `wl_surface` as NV12 `linux-dmabuf` buffers: the compositor
recognises them by dma-buf identity and gives Android's buffer to the display directly.
