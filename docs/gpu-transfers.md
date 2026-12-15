# GPU transfers and OpenJFX experiment

## What changes per frame

| Path | Transfers and ownership |
|---|---|
| Synchronous viewport | GL readback into a direct buffer, one conversion pass into FX storage, then Prism upload on accelerated pipelines |
| Staged PBO viewport | GL readback into a pixel pack buffer, a bulk copy after its fence signals, then the same conversion and upload |
| Mapped PBO viewport | FX converts from the completed mapping into its own storage. Accelerated Prism still uploads the pixels |
| Shared GLX or EGL texture | jME attaches a Prism-owned texture to its framebuffer. Prism samples it in the compositor. No application pixel buffers |
| Embedded JavaFX HUD | Quantum supplies pixels to a spare direct buffer. jME adopts the newest completed one and uploads it |

### Fenced readback

Two pixel pack buffers (PBOs) can hold outstanding reads. jME polls their
fences with zero timeout, selects the newest completed frame and stops
submitting when the ring or JavaFX mailbox is full. Binding, row length,
alignment and skip offsets are preserved. The two PBO modes differ in
who can access a completed slot.

| Mode | Lifetime of a completed slot | Buffer storage at 4K |
|---|---|---:|
| Synchronous | jME reads into CPU memory, FX copies from it | 63.3 MiB |
| Staged PBO | jME copies into CPU memory and immediately unmaps | 126.6 MiB |
| Mapped PBO | FX converts from the mapping, then jME unmaps on its next opportunity | 94.9 MiB |

The counts include the FX PixelBuffer, two PBOs when used, and one CPU
staging image where needed. They exclude the framebuffer, driver allocations
and Prism textures. Removing the staging copy saves 31.6 MiB of storage and
avoids about 3.98 GB/s of logical CPU reads and writes at 3840×2160 at
60 deliveries per second. Actual memory traffic depends on the driver.

With `PREFER_MAPPED_PBO`, the mapping is never the storage of a WritableImage.
FX reads it synchronously during the existing Y flip, channel reorder and
alpha premultiplication. Only jME issues GL calls. Detaching revokes pending
access before deletion and can wait for an in-progress pixel conversion.
It does not wait for an FX pulse. **Remove the processor with the GL context
current before any shutdown, restart or context replacement.** Destroying
the context first can invalidate native memory while FX reads it. Prefer
staged readback for less predictable context lifetimes. Treat a failure
reported on deferred unmap as a possible bad last frame. Further reads
fall back to the synchronous path.

`setTargetFrameRate` limits new submissions. Fence polling and FX delivery
continue independently. A resize or newly shown view starts fresh. Hiding
the view, an ancestor or its window discards pending work on the render
thread. This saves transfers while the application continues rendering.
Opacity, clipping and occlusion by another window are outside this check.

### Live viewport benchmark

Run `./gradlew viewportBenchmark` and repeat with `-PdesktopGL`. Use a display
that fits a 3840×2160 stage at 1×. Add `-PviewportRate=30` to pace readbacks
separately from the 60 Hz jME target. The
[benchmark](../src/test/java/io/tlf/jme/jfx/injfx/processor/ViewportBenchmark.java)
rotates 84 cubes with depth testing. A frame ID travels in the background
color. At each JavaFX post-layout pulse, new IDs count toward throughput,
and skipped IDs appear in the delivered/rendered counts. Age starts at the
jME animation update and ends at that callback. This includes scheduling
and prior GPU work. Composition and physical display latency come later.

These are medians of three development runs per configuration on Linux
Xvfb, JDK 25, jME 3.10.0-stable and JavaFX 25 with software Prism.
Mesa 25.0.7 supplied desktop GL through llvmpipe and ANGLE through software
Vulkan. Each run used 30 warmup deliveries and 100 measured updates per
mode, in the order shown. Run 2 added a foreground pixel check. Run 3 also
skipped redundant pixel-pack state writes. Each column is aggregated
independently. Host load varied. Use the results to pick candidates for a test on your GPU.

| Renderer | Size | Mode | Updates/s | Age p50 / p95 (ms) | Interval p95 (ms) |
|---|---|---|---:|---:|---:|
| ANGLE | 1080p | Sync | 36.1 | 20.1 / 32.1 | 35.9 |
| ANGLE | 1080p | Staged | 53.1 | 28.4 / 51.3 | 32.6 |
| ANGLE | 1080p | Mapped | 52.1 | 26.0 / 52.0 | 32.5 |
| ANGLE | 4K | Sync | 12.4 | 67.3 / 84.5 | 104.7 |
| ANGLE | 4K | Staged | 21.7 | 72.5 / 107.3 | 68.6 |
| ANGLE | 4K | Mapped | 22.9 | 67.8 / 105.5 | 65.0 |
| Desktop GL | 1080p | Sync | 42.7 | 14.6 / 25.3 | 34.5 |
| Desktop GL | 1080p | Staged | 41.7 | 40.5 / 58.1 | 34.1 |
| Desktop GL | 1080p | Mapped | 44.4 | 31.6 / 56.5 | 35.0 |
| Desktop GL | 4K | Sync | 18.1 | 46.0 / 62.7 | 76.3 |
| Desktop GL | 4K | Staged | 16.7 | 109.2 / 154.4 | 88.5 |
| Desktop GL | 4K | Mapped | 15.6 | 113.7 / 174.9 | 98.8 |

Synchronous readback delivered fresher frames on desktop GL. On ANGLE
the PBOs often increased throughput, especially at 4K, but a slow mapping
could erase that gain. In the three 4K ANGLE runs the mapped path ranged
from 9.6 to 25.1 updates/s. Keep the synchronous default until a target
machine shows an acceptable throughput and latency tradeoff.

### Isolated readback and conversion

Run `./gradlew readbackBenchmark` with and without `-PdesktopGL`. The
[harness](../src/test/java/io/tlf/jme/jfx/injfx/processor/ReadbackBenchmark.java)
clears an RGBA8 target with a sequence number at up to 60 Hz. It measures
100 iterations after 20 warmups. The call column includes polling, mapping,
staging where applicable and submission, including empty polls. The total
columns time only completed calls through CPU conversion, executed serially
on the render thread to expose slow mapped reads. No FX scheduling, scene
rendering, upload or presentation is included. PBO calls generally return
a frame from an earlier iteration. Values are medians of three runs.
Completions show the observed range out of 100 iterations.

| Renderer | Size | Mode | Call p50 (ms) | Total p50 / p95 (ms) | Completions |
|---|---|---|---:|---:|---:|
| ANGLE | 1080p | Sync | 2.19 | 4.09 / 6.86 | 100 |
| ANGLE | 1080p | Staged | 0.85 | 3.58 / 7.10 | 100 |
| ANGLE | 1080p | Mapped | 0.11 | 2.21 / 4.25 | 96–100 |
| ANGLE | 4K | Sync | 27.74 | 39.68 / 57.64 | 100 |
| ANGLE | 4K | Staged | 3.53 | 16.98 / 25.32 | 85–100 |
| ANGLE | 4K | Mapped | 0.13 | 13.71 / 18.50 | 100 |
| Desktop GL | 1080p | Sync | 1.80 | 3.79 / 6.83 | 100 |
| Desktop GL | 1080p | Staged | 2.63 | 5.13 / 7.74 | 100 |
| Desktop GL | 1080p | Mapped | 1.81 | 4.00 / 8.38 | 100 |
| Desktop GL | 4K | Sync | 6.48 | 14.02 / 22.63 | 100 |
| Desktop GL | 4K | Staged | 11.57 | 21.79 / 29.47 | 100 |
| Desktop GL | 4K | Mapped | 7.19 | 16.71 / 30.79 | 100 |

A separate BGRA experiment let the CPU copy opaque pixels by row.
On this ANGLE driver it delivered only 50 of 100 samples at 4K and
increased average age to about three renders. The implementation keeps
RGBA readback. Benchmark alternate formats on the actual driver before
assuming a cheaper CPU operation will improve the complete transfer.

## Embedded JavaFX HUD

When JavaFX renders a HUD inside jME, the host requests pixels from
`EmbeddedScene` during the repaint callback. On stock JavaFX, software Prism
first stages the rendered array in a direct buffer. The host then copies
the frame into the next jME texture buffer.

The [OpenJFX fork](https://github.com/8Keep/jfx/commit/af1cd4b612669385c17c646f2bad15ad2ec35d01)
lets the embedded host copy from the current packed software surface while
holding the render lock. That saves one full-frame staging copy and one
direct buffer, about 7.9 MiB at 1080p or 31.6 MiB at 4K. jME still owns
its destination buffer and uploads it to the GPU. Hardware readback and
asynchronous window presentation use their existing paths.

Use JDK 25 with a matching OpenJFX 28 build of the fork. From the jme-jfx
checkout, compare the stock runtime and the local SDK on a desktop with
OpenGL. The HUD smoke test checks the resulting jME pixels and hit tests.
The viewport test checks the opposite direction.

```sh
FX_LIB=/absolute/path/to/jfx/build/sdk/lib
./gradlew -PdesktopGL -PmappedPbo -PprismOrder=sw hudSmoke viewportSmoke
./gradlew -PdesktopGL -PmappedPbo -PprismOrder=sw -PinteropFxLib="$FX_LIB" hudSmoke viewportSmoke
```

The smoke tasks use the SDK's base, graphics and controls jars and its
native library directory. Omit `-PprismOrder` to use automatic pipeline
selection. No shared-texture patch is needed for these tests. The library
keeps its usual JavaFX dependencies.

## Direct Prism texture experiment

Use this path when JavaFX owns the window and the application can dedicate a
jME renderer to each view. Prism allocates the texture, jME attaches the same
GL name to a framebuffer, and Prism samples it when compositing the node.
A final scene draw and presentation still take place.

### Run it

Use Linux, JDK 25, jME 3.10.0-stable (the default) and desktop OpenGL 3.2+.
On X11, the following command uses the project's JavaFX 25 dependencies.
For software testing, prefix it with `xvfb-run -a`.

```sh
./gradlew sharedTextureSmoke glxAdapter
```

For native Wayland, build the OpenJFX 28 SDK from
[8Keep/jfx on master](https://github.com/8Keep/jfx/tree/master).
It supports desktop GL and the optional Mesa Zink check.
Follow the [GTK and EGL prerequisites](https://github.com/8Keep/jfx/tree/master/apps/toys/Wayland)
and run `bash gradlew -PCOMPILE_WAYLAND=true sdk` in that checkout.
Then run these commands in jme-jfx on a Wayland desktop.

```sh
FX_LIB=/absolute/path/to/jfx/build/sdk/lib
env -u DISPLAY ./gradlew -PinteropFxLib="$FX_LIB" -Pwayland sharedTextureSmoke glxAdapter
env -u DISPLAY ./gradlew -PinteropFxLib="$FX_LIB" -Pwayland -Pzink sharedTextureSmoke
```

The first command requires Glass to select Wayland EGL. The second also
requires jME to report Zink. Mesa translates GL to Vulkan and needs a working
Vulkan driver. Both use Prism ES2. Add `-PsharedStress` to request 180 extra
frames with repeated invalidations and size changes. The smoke task forces
ES2 and bypasses Prism's GPU qualification for software testing.

For this experiment, `-PinteropFxLib` selects the module jars and native libraries. `prismPatch` and `glxAdapter` write two classifier jars into `build/libs`.
The historical `glx-adapter` classifier contains both backends. Compile the
patch against the same JavaFX version used at runtime. The standard library
and publication exclude both jars. No JDK or SDK files are modified.

### Embed a scene

Create the [view](../src/openjfx/java/com/sun/prism/es2/SharedTextureView.java)
on the FX thread. The [renderer](../src/interop/java/io/tlf/jme/jfx/interop/SharedJmeRenderer.java)
owns a dedicated jME ViewPort. The callback runs on the Prism render thread
before jME updates the spatials and renders the view.

```java
var renderer = new SharedJmeRenderer((view, seconds) -> {
    if (view.getScenes().isEmpty()) {
        view.attachScene(model);  // Give this renderer exclusive access.
    }
    view.getCamera().setLocation(cameraPosition.get()); // Immutable snapshot
});
var surface = new SharedTextureView(800, 450, renderer);
root.getChildren().add(surface);
```

Call `surface.requestFrame()` on FX after publishing fresh state. Requests
coalesce within a pulse. Keep simulation, asset loading and blocking work off
the Prism thread. Keep the rectangle origin at zero, use whole logical units
and produce opaque or premultiplied color. A 160×90 view on a 2× target gives
the jME camera a 320×180 texture. A new texture generation replaces the jME
framebuffer when the size or render scale changes.

Remove the node on FX, then call `surface.disposeAsync()`. Wait for completion
before exiting JavaFX. Never block the FX thread on this future. The
[example](../src/interop/java/io/tlf/jme/jfx/interop/SharedTextureSmoke.java)
shows two independently disposable views and shutdown.

Put the adapter, jME and LWJGL (including OpenGL and the EGL binding for
Wayland) on the classpath. Use the following VM options with a matching SDK.

```sh
--module-path "$FX_LIB" --add-modules javafx.graphics \
--patch-module javafx.graphics="$PRISM_PATCH_JAR" \
--add-exports javafx.graphics/com.sun.prism.es2=ALL-UNNAMED \
--enable-native-access=ALL-UNNAMED,javafx.graphics -Dprism.order=es2
```

Set `GDK_BACKEND=wayland` in the application environment for native Wayland.

### Check displayed pixels and transfers

The Linux test needs Python 3, Pillow and Weston with its headless backend,
Pixman, kiosk shell and weston-screenshooter. It starts a private compositor
with Wayland capture enabled, unsets DISPLAY and checks the displayed colors,
orientation marker, view boundaries and jME camera dimensions. Five phases
cover two views, updates, resize, hide/show and removal. In this mode the
application takes no JavaFX snapshots. The optional trace check requires
apitrace on PATH and its EGL wrapper.

```sh
python3 scripts/verify-wayland.py "$FX_LIB"
python3 scripts/verify-wayland.py --scale 2 --zink "$FX_LIB"
python3 scripts/verify-wayland.py --scale 2 --egltrace /path/to/egltrace.so "$FX_LIB" -PsharedStress
```

The wrapper intercepts both Prism and LWJGL. On OpenJFX 28
[`97fa71ff5`](https://github.com/8Keep/jfx/commit/97fa71ff51d63b432c92e60b6e98d0f135a86377)
and Mesa 25.0.7 software rendering, all five phases passed at 1× and 2× on
both desktop GL and Zink. A regular trace showed five jME geometry draws
and 12 GPU waits, including the second view's clear. The 2× desktop GL stress
trace showed 185 geometry draws and 372 waits. All fences were deleted and
all four EGL contexts were destroyed. The traces showed no pixel readback,
texture upload, framebuffer blit, texture copy, `glFinish` or client wait.
These are application GL calls. Driver-internal copies and hardware frame
times require separate measurements.

### Ownership and limits

The [EGL adapter](../src/interop/java/io/tlf/jme/jfx/interop/EglContext.java)
borrows Prism's display and configuration for a surfaceless desktop GL
context. Glass retains ownership of the connection and windows. GLX uses a
1×1 pbuffer. Both [synchronize](../src/interop/java/io/tlf/jme/jfx/interop/SharedGlContext.java)
with a flushed GPU fence in each direction, restore Prism's draw and read
surfaces and isolate GL state. Prism rebinds the texture after the wait.
Only Prism may delete the color texture.

The prototype uses private JavaFX APIs and requires unpadded textures and
a stable share group. It cannot import a running SDL or ANGLE renderer or
recover from replacement of Prism's context. For those cases, D3D, Metal
or an unsupported EGL driver, select the stock PixelBuffer processor.
The reverse JavaFX HUD path still uses embedded-scene pixels and a jME upload.
