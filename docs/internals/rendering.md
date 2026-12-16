# Rendering: HWUI, AGSL on Metal, GPU bitmaps, GLES

Agent reference notes, moved out of AGENTS.md so they are read only when needed. A section another doc or a
code comment cites as `AGENTS.md "Name"` is in one of these files: AGENTS.md's index says which.

## Code notes
- `HwRenderer`: Android's real HWUI pipeline (CPU Skia). A window ViewRootImpl did not make hardware accelerated
  (no FLAG_HARDWARE_ACCELERATED: every window of an app targeting API 13 or lower, `android:hardwareAccelerated="false"`)
  has no ThreadedRenderer, so `updateDisplayListIfDirty` records nothing for it and it drew blank; `displayList`
  records it with `View.draw` into a node of its own while it is dirty (the views keep their software path, the canvas
  records), and HWUI draws it with the rest. Test app: `apksim://software` (`SoftwareWindowActivity`,
  `scripts/software-window-check.py`, in `ci-smoke.sh`). Dimming is one layer, drawn just under the top-most drawn window with `FLAG_DIM_BEHIND` at its `dimAmount`, as the window manager's Dimmer keeps it (issue 507). `syncAndDraw` runs on its own thread; the main thread
  waits only for HWUI's sync (the `FrameDrawingCallback`), so recording overlaps raster.
- `SharedSurface` (`surfacewatch NAME`, `native/sharedsurface.m`): after `SimWindow.present`, the frame is copied into a free surface of a ring of four IOSurfaces whose Mach rights went to a host on the same Mac; the host's client is `native/surfaceclient.m`. The raster thread only copies and queues: a writer thread sends. A surface is reused only after the host's `r SEQ` and while no process has it in use; otherwise the frame is dropped and the writer asks for the screen again after 8 ms, backing off to 250 ms, until a surface is free. A watch the instance ends (host not reading, ring refused) closes its connection. docs/shared-surfaces.md.
- `gpu/`: AGSL → Metal. `AgslTranslator` puts uniforms and functions in one MSL struct. `TrackedRuntimeShader`
  renders on the GPU one frame ahead (`submit`/`collect`) and is drawn as a BitmapShader; a shader not drawn for a
  second has its frame collected by `sweep` (each one left behind mid-animation held a full-size Metal texture for
  good: the owner's app grew ~16 MB per visit to a shader screen). One shader drawn at several places in a frame (a
  shared RuntimeShader whose uniforms change between cards) gets a slot per draw site, keyed by the RenderNode and
  its draw's order in the frame, each with two bitmaps (HWUI may still be drawing the last frame's); past 32 draw sites
  of one shader in a frame, and in test runs past 32 draws (no frame boundary moves slots on), HWUI's CPU shader
  draws the rest. A software Canvas (`Canvas(bitmap)`) draws at once and shares one bitmap per shader; a Picture's canvas,
  which records for later, goes to the CPU. A node that does not clip to its bounds is not clipped to them (a glow past
  a card's edge), but a clip the app set inside it still bounds the shaded area (a clip that contains the node's
  bounds, mapped back through the canvas matrix, counts as none); strokes are padded by half their width times the miter limit or sqrt(2) for square caps.
  Self-test `shared+bleed shaders` (three unclipped cards of one shader): mean 0.144 max 2 against HWUI's CPU, the
  bleed edges' sampling. `uniform shader` inputs
  become textures (`AgslChild`: bilinear, transparent outside, as Skia samples an effect's input).
  `GpuRenderNode` (Compose's graphicsLayer nodes) runs `createRuntimeShaderEffect(shader, "content")` on Metal:
  the app's drawing goes into a separate content node, which `HwRenderer.draw` (`beforeSync`, before HWUI syncs)
  rasterizes every frame with its own HardwareRenderer, uploads, shades, and records into the layer as a bitmap.
  Anything it cannot do goes to HWUI's CPU effect as before. `-Dapksim.cpuLayerEffects=true` turns it off for A/B
  runs; `-Dapksim.effectSelfTest=true` compares it with HWUI's CPU result at startup (log: mean diff under 0.12),
  alone and inside a parent as scaled, rotated and nested layers. `shaders` reports `rasters` (open content
  rasters) and `discards`. Memory freed only at GC: HotSpot does not count native memory (Bitmap pixels, renderers)
  towards collecting as ART does, so free native-backed objects eagerly where the code knows they are done.
  `GpuBitmaps`: every `drawBitmap` recorded into a RenderNode (`ShadowGpuRecordingCanvas`, a shadow of
  BaseRecordingCanvas and RecordingCanvas: framework Views such as ImageView and BitmapDrawable backgrounds, Compose's
  drawImage, app code; the src/dst Rect(F), x/y and Matrix overloads) that scales a filtered bitmap onto whole device
  pixels (canvas and Matrix scale+translate only) gets a copy already that size, resampled once on Metal (bilinear in
  float, as Skia), which HWUI then blits 1:1; Skia's CPU bilinear was most of a map screen's frame, and of a 2560x1600
  tablet screen with a full-screen background (raster ~36 → ~2.3 ms, test app `apksim://bitmaps`). Copies are cached
  (96 MB, LRU), and so are the uploaded originals (their own 96 MB); no table holds a Bitmap itself (copies are keyed
  by Skia's process-wide generation ID), so an app drawing a new bitmap every frame keeps nothing alive. They are made for every size asked for in the frame a bitmap is first drawn (a View records its
  background once and HWUI redraws that recording every frame, so it is never asked for twice), then only for a
  size asked for again within 8 frames, so zooms and per-frame content (video) stay on the CPU after their first
  frame. sRGB ARGB_8888 only (other colour spaces and configs stay HWUI's, counted under `config`). A draw off whole pixels is left to HWUI, except a big one (256K device pixels or more: a full-width
  CENTER_CROP header, 1782 x 1002.4) which is snapped to the pixel grid, edges moving half a pixel at most and the size by under 0.2% (for the clipped CENTER_CROP case maxDelta 4 of 255
  against HWUI's own sampling; an unclipped fractional edge becomes a hard one; raster 8.3 → 2.2 ms on `apksim://bitmaps?header=1` in landscape, issue 491;
  `-Dapksim.gpuBitmapsSnap=false` keeps them HWUI's). A copy dropped from the
  cache stays alive in display lists still drawing it. `-Dapksim.gpuBitmaps=false` turns it off; `shaders` shows
  hits and why draws went to HWUI (`small`, `config` by Bitmap.Config, `new`, `budget`, `unaligned`). Metal targets
  are linear (buffer-backed, pooled): reading back a tiled texture made the CPU untile it, ~3 ms per full screen.
- `gpushader.m`: Metal pipelines for translated AGSL.
- `gl/`: GLES20/30 and EGL14 on a real GLES (ANGLE) for offscreen rendering in test runs (see "GLES").

## GLES (offscreen)
`dev.apksim.gl`: android.opengl.GLES20/GLES30/EGL14 on a real GLES 3 in test runs (or `-Dapksim.gles=true`), for
code that renders into a pbuffer and reads it back. ANGLE on Metal from `work/runtime/gles` or the Android SDK's
`emulator/lib64/gles_angle` (`-Dapksim.gles.dir` to choose), the system's libEGL/libGLESv2 on Linux (the image has
Mesa's llvmpipe with `EGL_PLATFORM=surfaceless`: pbuffers, no display server), called through the JDK's foreign function API (hence `--release 22`). `ShadowSimGLES20/30` are generated by
`scripts/gen-gles-shadows.py` from the framework jar's signatures, mapping Java to C as Android's bindings do
(array+offset and Buffer arguments are pointers, an int where another overload has a Buffer is a buffer-object
offset, GLsizeiptr widened to 64 bits); `ShadowSimEGL14` is by hand, and a window surface is a pbuffer of its size
(nothing presents GLES to the Mac window). So `eglChooseConfig` asks the real EGL for pbuffer configs where the app asked
for window ones or named no surface type (EGL's default is windows), and drops `EGL_RECORDABLE_ANDROID`: Mesa's
surfaceless platform has no window configs, and WebRTC's `EglBase.create()` threw "Unable to find any matching EGL
config" in every journey that showed a live camera. Without a library the shadows fall back to Robolectric's stand-ins.
The legacy `javax.microedition.khronos.egl.EGL10` (`EGLContext.getEGL()`) works too (issue 574): apksim.jar carries its
own `com.google.android.gles_jni.EGLImpl` and `EGLContextImpl` ahead of the framework's (that jar's EGLImpl is not
instrumented, so its natives cannot be shadowed, and its class initializer, like GLImpl's, called one nothing
implements: touching EGL10 ended the app). EGLImpl is EGL10 over `android.opengl.EGL14`, so a real EGL where
`ShadowSimEGL14` has one and Robolectric's stand-ins otherwise; a window surface is EGL14's pbuffer (512 square for a SurfaceTexture: its
default buffer size is not read). Not done: pixmap surfaces, `eglCopyBuffers`, `EGLContext.getGL()` (null; the GL10/GL11 interface). `GlesTest`
renders through it.

## Local WebView on macOS

`APKSIM_WEBVIEW=1 ./apksim app.apk` selects the experimental WebKit-backed
`android.webkit.WebView` for local launches on macOS. Each Android view has a
non-persistent WebKit instance. WebKit produces a bitmap for the Android view's
canvas after navigation, script evaluation, and document changes. Basic taps
and vertical scrolling are forwarded to the page.

The renderer handles inline HTML and local asset URLs. It asks the Android
`WebViewClient` for bytes for `appassets.androidplatform.net` and `difile://`.
WebKit content rules block HTTP, HTTPS, WebSocket, and file requests. JavaScript
can call public, annotated void methods with supported primitive arguments on
objects registered to that view. A launch using this opt-in starts cold.
External pages, Chromium-specific APIs, synchronous JavaScript interface
returns, and WebView keyboard input are outside this implementation.

## Native GLES on macOS

Set `APKSIM_GLES_DIR` to a directory containing the macOS ANGLE libraries. ELF EGL and GLES calls use
ANGLE and an Android `Surface` gets an EGL pbuffer whose pixels are published to its simulated view at
swap time. Readback uses a bounded buffer and restores the app's GL pack and framebuffer state. This
path currently supports one readback per swap and software window locking remains unsupported.

Flutter can start with Impeller on OpenGLES. The ANGLE build tested on macOS lacks two external-image
extensions Impeller expects. Set `APKSIM_DISABLE_IMPELLER=1` to pass Flutter's launch intent override
and use Skia when testing affected rendering. That path uses the same EGL bridge. For focused custom
editors, the host can commit typed characters through their Android input connection with native GLES
enabled. Standard Android text widgets keep their normal hardware-key handling.

## Rules
- **Native memory counts towards collection** (`NativeMemory`, running instances on macOS via `phys_footprint` and on
  Linux via `RssAnon` from `/proc/self/status` plus `HeapTrim.trimMalloc()`, from 2 s after the
  first frame). HotSpot never counts a Bitmap's pixels or HWUI's buffers, which a Cleaner frees only once the Java object
  is collected: flinging the test app's `apksim://bitmaps?list=1` (a new 720x400 bitmap per bound row) reached 8.5 GB
  and stayed at 6.2 GB idle, since a scroll allocates too little Java heap to fill the 64 MB young generation. Its
  shadow of `VMRuntime` gets what `NativeAllocationRegistry` reports (every allocation of 300 KB or more, every 384th
  smaller one) and reads the footprint, at most every 5 ms; past `-Dapksim.nativeGcMB` (64; 0 off; cold launches
  only, a standby reads it at boot) above what the last collection left, a thread `apksim-native-gc` runs a young
  collection (HeapTrim's eden fill), and a full one (at most every 2 s) when the young one freed under a quarter of
  that or what young ones leave has added up to twice it. A collection that frees nothing doubles the threshold (up to
  8 times). 25 flings, two interleaved pairs (2026-12-12, cold, headless): peak 521-559 MB against 2.6-5.0 GB, idle
  after 476-512 MB against 4.8-7.3 GB, 113 fps average and p95 13.2-13.3 ms against 97-102 fps and 18-21.5 ms (the
  footprint without it is what slows frames: page faults and memory pressure). The full collections show as single
  frames of up to ~70 ms; an app that legitimately grows by 64 MB and more after its first frame (data, a picture
  cache) pays up to four of them (+64, +128, +256, +512 MB) until the threshold has doubled past its growth. `-Dapksim.nativeGc.log=true` prints each collection.
- Some apps step their shader clocks at 30 Hz on purpose (the owner's does): idle shader screens at 30-60 fps can be
  by design. Measure 120 fps on interactions or the test app's Shader tab.
- A RenderNode whose last parent goes away (removed from every renderer's tree, or its renderer destroyed) loses its
  display list in HWUI and draws nothing until recorded again. `GpuRenderNode` closes a content raster only a frame
  after the content is drawn in the screen's tree again; destroying a HardwareRenderer also deletes the display lists
  of everything it draws, so it empties its root first.
