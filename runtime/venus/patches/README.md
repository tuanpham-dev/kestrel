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
  Refusals return `VK_ERROR_OUT_OF_DEVICE_MEMORY` / creation failure,
  which the guest sees; the server survives.
- **0002-venus-frame-socket.patch** — compositor frame socket as
  export registration (not per-presented-frame push: the venus
  protocol has no present command, so the hook is dmabuf export;
  the compositor matches presented buffers by dmabuf inode at commit
  time): background connector thread with periodic retry/reconnect,
  bounded writer queue with drop-on-full (never blocks dispatch),
  reuse messages advisory (counted only, no gating — exported
  memories are single-export by construction). The AHB wire bit is
  dormant at this pin (venus memories carry no AHB). Wire format is
  documented in `src/venus/vkr_frame_socket.h` in the patch.
- **0003-venus-ahb-accept-external-memory.patch** — AHB external memory
  (series b): the render server tracks the host driver's
  `VK_ANDROID_external_memory_android_hardware_buffer` support and
  accepts AHB export requests on the existing dma-buf export path
  (same backing, same release path). Landed together with guest Mesa
  patch `mesa/patches/0011-venus-ahb-*.patch`, which makes the Linux
  guest vn driver advertise the extension (upstream gates it behind
  `VK_USE_PLATFORM_ANDROID_KHR`).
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
