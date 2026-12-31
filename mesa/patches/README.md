# Mesa patch series

Applied in order to the release pinned in `mesa/version.sh` by `mesa/build-deb.sh`.

| Patch | Origin |
|---|---|
| 0001–0008 | DroidNux (`guest/mesa/patches/`, commit 2883867, GPL-3.0 project; patches to MIT-licensed Mesa). Changed only `DROIDNUX_AHB_SOCKET` → `KESTREL_ALLOC_SOCKET`. Internal identifiers still say `droidnux`. |
| 0009 | Kestrel: zink waits for the GPU after a flush that wrote an exported (dma-buf) image, on Turnip in Kestrel guests; KGSL attaches no fences and kernel 5.15 has no sync-file ioctls. `KESTREL_NO_DMABUF_WAIT=1` turns it off. |
| 0010 | Never landed: the number was skipped when the Venus/Zink candidate fixes (coherency flush, kopper present routing) proved unnecessary in the spike; the series jumps from 0009 to the next landed patch. |
| 0011 | Removed before shipping: advertised `VK_ANDROID_external_memory_android_hardware_buffer` on Linux and guarded the runtime AHB allocation to Android. Review found the advertised `vkGetMemoryAndroidHardwareBufferANDROID` entry point is compiled out on Linux (Android-guarded in the Vulkan runtime), so the advertisement exposed a broken entry point. Withdrawn; a future AHB guest needs the entry point implemented first. |
| 0012 | Kestrel: EGL and GLX keep Zink with kopper (Vulkan WSI presentation) when the session has no usable DRM device or DRI3, as Venus sessions do; without it, Wayland/X11 EGL windows stay blank and GLX finds no visual. |

What each patch does:

| Patch | Change |
|---|---|
| 0001 | The X11 WSI waits for an image's fence before presenting when the driver has no implicit sync (Turnip on KGSL attaches no fences to dma-bufs). |
| 0002 | Turnip on KGSL no longer fails the instance when `VK_KHR_display` is enabled (the msm backend advertises it and clients such as vkcube enable it). |
| 0003 | With `KESTREL_ALLOC_SOCKET` set, BGRA swapchain images are imported from buffers the app allocates, with a linear layout, so full-screen frames reach Android's compositor as they are. |
| 0004 | With `KESTREL_ALLOC_SOCKET` set, linear BGRA GBM buffers come from the app's allocator as dma-bufs, so a nested compositor's frames reach Android's compositor as they are. |
| 0005 | Zink's Kopper tells a new `wl_surface` from a destroyed one at the same address, so a reshown Qt popup does not present to a dead object id. |
| 0006 | Turnip on KGSL polls timestamps with a zero timeout instead of waiting for them to retire, so Zink's flush thread no longer blocks each frame. |
| 0007 | The Wayland WSI waits for an image's fence before presenting when the driver has no implicit sync, as 0001 does for X11. |
| 0008 | Zink keeps freed buffers 60 s instead of 0.5 s (capped), as KGSL allocations zero and map pages slowly. |
| 0009 | Zink waits for rendering into exported (dma-buf) images on KGSL (see above). |
| 0012 | `eglInitialize()` retries with Zink and `ForceSoftware` (the platform's kopper path) before dropping Zink for the CPU renderer; GLX keeps an explicitly requested Zink when the X server has no DRI3 instead of failing. `LIBGL_KOPPER_DISABLE` and a `GALLIUM_DRIVER` naming another driver turn it off. |
