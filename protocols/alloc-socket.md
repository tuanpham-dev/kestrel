# Kestrel allocator socket

Guest graphics drivers get scanout-capable buffers (Android `AHardwareBuffer`s) from the compositor
through a Unix stream socket. Path: `KESTREL_ALLOC_SOCKET` (in the guest `/run/kestrel/kestrel-alloc`;
on the Android side `files/run/kestrel-alloc`). Users: Mesa patches 0003 (Vulkan WSI) and 0004 (GBM).
The wire format is DroidNux's, unchanged. Implementation: `compositor/src/alloc/`.

## Exchange

One connection per buffer. All integers little-endian.

Request (20 bytes):

| Offset | Type | Field |
|---|---|---|
| 0 | u32 | magic `0x41584e44` ("DNXA") |
| 4 | u32 | version `1` |
| 8 | u32 | width in pixels (1–16384) |
| 12 | u32 | rows: the height the client needs, including any padding rows its driver adds (Turnip: height aligned to 4 plus enough rows to round the size to 4 KiB) |
| 16 | u32 | DRM fourcc: `AR24`, `XR24` (B,G,R,A/X in memory), `AB24`, `XB24` (R,G,B,A/X) |

Reply (16 bytes), with one fd in an `SCM_RIGHTS` message on success:

| Offset | Type | Field |
|---|---|---|
| 0 | i32 | status: 0, or a negative errno: `-EPROTO` bad magic/version/length, `-EINVAL` bad size or format, `-ENOMEM` allocation failed or a limit was reached, `-EIO` no dma-buf for the buffer |
| 4 | u32 | stride in bytes (may exceed `width * 4`: the allocator pads rows) |
| 8 | u64 | size of the dma-buf in bytes |

The fd is a dma-buf of the whole buffer, linear layout, `stride * rows` bytes used.

## Lifetime

- The client keeps the connection open while it uses the buffer and closes it to free it. Bytes sent after the request are ignored.
- The compositor recognises a buffer later imported through `linux-dmabuf` by the dma-buf's `(st_dev, st_ino)` and holds its own reference while a `wl_buffer` or an on-screen layer uses it, so closing the connection never frees a buffer still on screen.
- A buffer freed while nobody else used it may be handed to the next request of the same width, rows and format within 3 seconds (at most 8 buffers, 256 MiB). Its contents are not cleared.
- A connection that sends no complete request within 5 seconds is closed.

## Limits

Per client process (the connection's peer pid): 512 buffers and 1.5 GiB. All clients together: 3 GiB. Requests beyond these get `-ENOMEM`.
