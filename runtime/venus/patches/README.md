# Render-server patch series

Applied to the pinned virglrenderer in order (`patch -p1 --fuzz=0`) by
`tools/build-virglrenderer.sh`. Each file is one named series; the wire
format and design notes live in the patch headers/code comments.

- **0001-venus-memory-caps.patch** — device-memory accounting:
  per-client 1536 MiB and session-total 3 GiB caps (the compositor
  allocator's existing values), charged at `vkAllocateMemory` dispatch
  in the venus worker, discharged on the common memory-release path,
  refusals returned as `VK_ERROR_OUT_OF_DEVICE_MEMORY`.
- **0002-venus-frame-socket.patch** — compositor frame socket (connect
  with retry to `$KESTREL_FRAME_SOCKET`; dmabuf-export push hook;
  reuse-message reader). Wire format is documented in
  `src/venus/vkr_frame_socket.h` in the patch.

- **0003-venus-ahb-accept-external-memory.patch** — AHB external memory
  (series b): the render server tracks the host driver's
  `VK_ANDROID_external_memory_android_hardware_buffer` support and
  accepts AHB export requests on the existing dma-buf export path
  (same backing, same release path). Landed together with guest Mesa
  patch `mesa/patches/0011-venus-ahb-*.patch`, which makes the Linux
  guest vn driver advertise the extension (upstream gates it behind
  `VK_USE_PLATFORM_ANDROID_KHR`).

Residual gaps, honestly: the host does not wrap dmabuf exports into
AHardwareBuffer handles (no gralloc-handle backing at this pin; the
frame socket's AHB field stays dormant until a backing provides one),
and importing a guest-produced AHardwareBuffer remains stubbed in the
Linux guest (`vn_android.h`), as upstream. AHB-typed allocations are
carried by dma-buf export allocations end to end.
