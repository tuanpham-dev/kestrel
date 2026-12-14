# Render-server patch series

Applied to the pinned virglrenderer in order (`patch -p1 --fuzz=0`) by
`tools/build-virglrenderer.sh`. Each file is one named series; the wire
format and design notes live in the patch headers/code comments.

The build uses `-Drender-server-mode=process
-Drender-server-worker=thread`: the proxy still execs the render
binary per session, and context workers are threads inside that one
server process, so the caps counters in 0001 are shared across
contexts and the session-total cap binds. (Process/minijail worker
modes fork per context and would make the counters process-local;
same-process server mode would also bind but builds no
`virgl_render_server` executable to stage.)

- **0001-venus-memory-caps.patch** — device-memory accounting:
  per-client 1536 MiB and session-total 3 GiB caps (the compositor
  allocator's existing values), charged at `vkAllocateMemory` dispatch
  (non-import allocations), at shm-blob creation
  (`vkr_context_create_resource_from_shm`, guest-supplied size), and
  at resource import (`vkr_context_import_resource`); discharged on
  the common release paths (device-memory release, resource free).
  Resource records are zero-allocated so uncharged paths (device-memory
  exports) never discharge.
  Refusals return `VK_ERROR_OUT_OF_DEVICE_MEMORY` / creation failure,
  which the guest sees; the server survives.
- **0002-venus-frame-socket.patch** — compositor frame socket as
  export registration (not per-presented-frame push: the venus
  protocol has no present command, so the hook is dmabuf export;
  the compositor matches presented buffers by dmabuf inode at commit
  time): background connector thread with periodic retry/reconnect
  that alone owns and closes the socket fd (reader/writer only mark it
  dead and `shutdown()` it), bounded writer queue with drop-on-full
  (never blocks dispatch) that holds registrations until a connection
  exists, reuse messages advisory (counted only, no gating — exported
  memories are single-export by construction). The fence is
  `DMA_BUF_IOCTL_EXPORT_SYNC_FILE(DMA_BUF_SYNC_READ)` where the kernel
  has it, else a pre-signaled eventfd. A true no-op (no threads, dup or
  ioctl) unless `KESTREL_FRAME_SOCKET` is set. The AHB wire bit is
  dormant at this pin (venus memories carry no AHB). Wire format
  (40 bytes, explicit reserved word, no implicit padding) is documented
  in `src/venus/vkr_frame_socket.h` in the patch.
- **0003-venus-ahb-accept-external-memory.patch** — AHB external memory
  (series b), dormant: the render server accepts AHB export requests
  on the existing dma-buf export path (same backing, same release
  path). The guest side was withdrawn (Mesa patch 0011 removed: the
  advertised `vkGetMemoryAndroidHardwareBufferANDROID` entry point is
  compiled out on Linux), so no current guest requests the AHB handle
  type; the acceptance stays as a dormant, documented path.
- **0004-proxy-self-location.patch** — the proxy and the process-mode
  worker respawn locate the render-server sibling executable from
  `/proc/self/exe` (`virgl_render_server`, or the staged
  `libkestrel_venus_render.so` name) when `RENDER_SERVER_EXEC_PATH`
  is unset; the env override still wins, and the compile-time path
  remains the last fallback. Spawn contract for the app: the env var
  is optional; when set it must point at the render binary.

Residual gaps, honestly: the host does not wrap dmabuf exports into
AHardwareBuffer handles (no gralloc-handle backing at this pin; the
frame socket's AHB field stays dormant until a backing provides one),
and importing a guest-produced AHardwareBuffer remains stubbed in the
Linux guest (`vn_android.h`), as upstream. AHB-typed allocations are
carried by dma-buf export allocations end to end.
