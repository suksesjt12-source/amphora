# Frame Generation on Android — feasibility and integration RFC

**Status:** Research proposal only. No runtime behavior, graphics driver, input path, or default setting is changed by this document.

## Executive finding

Frame generation is not a package that can be enabled by adding a DLL to the BuildStream runtime. Amphora's game image path is a native Vulkan/OpenGL client surface: Wine creates per-window Android surfaces, the game's Vulkan swapchain presents into a `SurfaceView`, and Android SurfaceFlinger composes that layer. The SDK currently tracks presentation cadence and frame timing, but it does not own the game's swapchain images or a post-processing queue.

The native `wineandroid.drv/present.c` audit narrows this further: its host-side presenter receives each swapchain's `AHardwareBuffer` images and `submit_frame()` attaches the selected image directly to the Android `SurfaceControl` layer with `ASurfaceTransaction_setBuffer`. This is a concrete interception point, but it is not yet a safe FG implementation: interpolation would need its own output `AHardwareBuffer`, explicit acquire/release-fence ownership, per-surface image-pool lifetime, and a scheduler that does not stall the present socket. The most plausible integration point is therefore a narrowly scoped native presenter experiment or a Vulkan layer deliberately chained into that path. The Kotlin `:sdk` should initially expose only capability/status and user controls after a working native prototype exists. Do not implement interpolation in `SurfaceHost`: that view scales and hosts content; it does not receive the native Vulkan swapchain pixels.

## Current architecture observed

- `:sdk` `WindowTree` creates a `ClientView` backed by `SurfaceView` for Vulkan/OpenGL client windows. The native driver receives the Android `Surface` through `DriverPort.surfaceChanged`.
- `SurfaceHost` tracks present timestamps using `PresentTracker` and reports FPS/frame-time metrics. It does not sample or transform frame pixels.
- `RenderInfo` identifies the presented API and translation layer (for example DX9/DXVK), useful for capability telemetry but not sufficient to generate frames.
- `VulkanDriverRouter` routes Adreno 7xx/8xx to Turnip and non-Adreno devices (including Mali) to the bundled Vulkan wrapper. Its PanVK allowlist is intentionally empty.
- The runtime build repository packages Proton/Wine, FEX, DXVK and Vulkan components. It is not itself the owner of the Android display compositor or the game's swapchain scheduling.
- `wineandroid.drv/present.c` retains up to four swapchains per presenter, imports their `AHardwareBuffer` handles, and submits the selected image via `ASurfaceTransaction_setBuffer`; transaction completion and release fences are already tracked. Any generated-image path must integrate with those existing ownership and completion rules rather than bypass them.

## Mali G57 implications

The target Mali-G57 MC2 uses the non-Adreno Vulkan-wrapper route in the current SDK policy. Do not assume Turnip-specific extensions, Adreno UBWC paths, or PanVK support. Any prototype must query the actual physical-device features and format support at runtime, use only supported Vulkan synchronization primitives, and fail closed to the existing direct-present path.

At 960x544, a full-resolution RGBA8 frame is about 1.99 MiB. Holding two source frames plus one output frame already costs about 5.97 MiB before alignment, flow buffers, intermediate images, and driver allocations. Optical-flow estimation and an extra render pass also consume GPU bandwidth and compute, so a 20–30 FPS game may lose more native FPS or increase thermal load rather than gain useful smoothness.

## Candidate approaches

### A. Motion-vector frame generation

Best theoretical quality and lowest ambiguity when a game exposes valid motion vectors and depth. Most existing DXVK games do not expose a stable, generic motion-vector feed to an external runtime. This is not a viable first implementation for arbitrary games.

### B. Optical-flow interpolation

The most general experimental route: estimate per-pixel motion between consecutive presented frames, then synthesize an intermediate image. It requires access to the source images, GPU compute support, extra image storage, synchronization, and a scheduler that can present generated frames between real game frames. It can produce disocclusion errors, UI ghosting, and artifacts on camera cuts or HUD elements.

### C. Display-only frame repetition / pacing

This is not frame generation. Repeating frames or adjusting presentation cadence can improve pacing in some cases, but it does not create new motion information and must not be marketed as 2x FPS.

## Proposed staged implementation

1. **Instrumentation only:** record source-present timestamps, queue/present latency, frame intervals, surface lifecycle, GPU/backend identity, and device-loss events. Preserve current direct-present behavior.
2. **Native prototype behind an off-by-default build flag:** test a Vulkan-layer or Wine Android presenter prototype that can access swapchain images without changing the game's input path. Start with an offline test harness and synthetic motion patterns, not the production game.
3. **Optical-flow compute experiment:** add a Mali-safe compute path only after querying supported formats, storage-image features, queue-family support, and synchronization behavior. Use a bounded image pool and explicit memory budget.
4. **Presentation scheduler:** present at most one interpolated frame between two real frames; drop generated frames when the next real frame arrives late, on camera cuts, on surface recreation, on focus loss, or when GPU budget is exceeded.
5. **SDK integration:** only after native correctness and measured benefit, add an experimental per-session setting. Default remains Off; automatic fallback always returns to direct present.

## Acceptance gates

- Existing direct-present path remains bit-for-bit behaviorally unchanged when the feature is Off.
- No regressions in DXVK DX9/DX11, native Vulkan, OpenGL/Zink, window resize/fullscreen transitions, or surface recreation.
- No input events are delayed by the frame-generation queue.
- Generated output is measured separately from game simulation FPS; UI must show both values and never label generated output as native FPS.
- On the target Mali device, demonstrate lower frame-time variance without a material reduction in native FPS, unacceptable latency, memory pressure, or thermal rise over a sustained run.
- Automatic disable on unsupported Vulkan features, allocation failure, device loss, stale frames, or excessive GPU time.

## Explicit non-goals

- Do not change Wine, FEX, DXVK, Vulkan HAL routing, or gamepad/Native HID behavior as part of the initial research.
- Do not add synthetic touch, mouse keepalive, or input polling to drive presentation.
- Do not promise 40–60 FPS output from a 20–30 FPS source before on-device measurement.
- Do not enable the feature by default or ship it as a production setting before the acceptance gates pass.

## Next implementation target

The next code change, if justified, should be an opt-in native prototype in `wineandroid.drv/present.c` with a no-op fallback. Before that, verify fence ownership across the producer socket, transaction-completion callback, swapchain destruction, surface recreation, and the `PRESENT_FIFO`/mailbox paths. Do not modify the SDK's input or driver-routing code.


## Deeper native audit: correct ownership boundary

The follow-up inspection of `proton-wine/dlls/wineandroid.drv/vulkan.c` changes the proposed implementation boundary:

- The Wine Vulkan driver owns the actual `VkDevice`, `VkQueue`, `VkImage`, and swapchain allocation. Swapchain AHardwareBuffers are allocated with framebuffer, sampled-image, and composer-overlay usage, then imported into Vulkan through `VK_ANDROID_external_memory_android_hardware_buffer`.
- The driver already has access to the device dispatch table and creates/imports each swapchain image in the game process. This is the only layer in the current stack that naturally has the Vulkan device/queue context required for a compute pass.
- The host-side `present.c` is a separate presenter. It receives AHardwareBuffer handles and fences over a Unix socket, then hands buffers to SurfaceControl. It does not own the game's VkDevice or command queue. Creating a second Vulkan device in that host process and trying to sample the app's images would add cross-device synchronization/import requirements and is not an acceptable first prototype.
- The existing optional Vulkan-layer chain in `vulkan.c` is currently gated for Fossilize capture, not a general production frame-processing layer. It should not be repurposed without redesigning its dispatch and lifetime model.

Therefore, **do not implement optical flow in `present.c`**. The viable first prototype belongs on the Vulkan-device side in `vulkan.c` (or a purpose-built device dispatch layer there), where it can record a compute pass on a queue that owns the images. It must output a separately allocated AHardwareBuffer-backed image and extend the present protocol to distinguish real and generated frames only after the GPU pass, fences, and buffer retirement are proven correct.

## Revised first prototype scope

1. Keep the host presenter unchanged. It remains responsible only for displaying buffers and returning release fences.
2. In the Vulkan driver, first add feature discovery/telemetry only: physical-device identity, queue family capabilities, sampled/storage image format support, external-memory compatibility, and required synchronization features. No image processing yet.
3. Add an opt-in compute experiment only after the feature matrix confirms a supported Mali path. Do not assume `VK_FORMAT_R8G8B8A8_UNORM` storage support or a dedicated compute queue; query them.
4. Use a separate output image/buffer pool with strict maximum count and explicit ownership states. Never overwrite a source swapchain image or retain it past its release point.
5. Prototype with synthetic motion test images and compare generated output offline before connecting it to the real game's present cadence.
6. Only then extend the producer/host protocol and implement scheduling. Keep the feature Off by default and preserve the current path when unavailable.

This audit did not implement or enable frame generation. It identifies the correct process boundary and prevents a misleading or unsafe implementation in the host presenter.
