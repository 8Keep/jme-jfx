# GPU transfers and OpenJFX experiment

## What changes per frame

| Path | Transfers and ownership |
|---|---|
| Synchronous viewport | GL readback into a direct buffer, one conversion pass into FX storage, then Prism upload on accelerated pipelines |
| Fenced viewport | GL readback into a pixel pack buffer, a bulk copy after its fence signals, then the same conversion and upload |
| Shared GLX or EGL texture | jME attaches a Prism-owned texture to its framebuffer. Prism samples it in the compositor. No application pixel buffers |
| Embedded JavaFX HUD | Quantum supplies pixels to a spare direct buffer. jME adopts the newest completed one and uploads it |

### Fenced readback

Two pack buffers allow two outstanding reads. The render thread polls with
zero timeout and consumes only the newest completed slot. A full ring or
occupied FX mailbox applies backpressure before another read. Resize discards
old GL resources and starts a fresh read. Pack row length, alignment, offsets
and buffer binding are restored. The extra CPU copy allows GL unmapping and
teardown on jME without invalidating memory in use on FX. Two pack buffers
add about 63 MiB at 4K to the two CPU buffers. Mapping and submission can
still stall on some drivers.

The latency tradeoff depends on the driver. Run `./gradlew readbackBenchmark`
and repeat with `-PdesktopGL`. The harness clears a single-sample RGBA8
target with a new frame number each iteration. It caps the producer at 60 Hz,
warms up for 20 iterations, then measures 100 calls including polling, mapping,
copying and submission. The sequence in the pixels checks ordering and age.
Time spent rendering, waiting for the next tick, updating FX and displaying
the frame is excluded. Empty polls count in timings, so compare completions
too. The CPU conversion benchmark in the README measures a separate stage.

One Linux Xvfb run with JDK 25, jME 3.10.0-stable and Mesa 25.0.7 software
rendering gave these times in milliseconds. All synchronous samples completed
in the same iteration. PBO results were one render old on average.

| Backend | Pixels | Sync p50 / p95 | PBO p50 / p95 | PBO completions |
|---|---|---|---|---|
| Desktop GL llvmpipe | 1920×1080 | 1.44 / 14.08 | 2.03 / 4.44 | 100/100 |
| Desktop GL llvmpipe | 3840×2160 | 4.36 / 8.42 | 6.86 / 17.04 | 100/100 |
| ANGLE over software Vulkan | 1920×1080 | 1.75 / 3.84 | 0.67 / 1.72 | 98/100 |
| ANGLE over software Vulkan | 3840×2160 | 14.13 / 17.31 | 2.47 / 3.99 | 100/100 |

Repeat on the target GPU under real scene load. Choose by frame age and
tail latency. In particular, desktop GL was slower at 4K with the extra copy.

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

For native Wayland, use a Wayland-enabled OpenJFX 28 SDK. The
[Wayland branch](https://github.com/8Keep/jfx/tree/series/wayland) supports
desktop GL. The [renderer lab](https://github.com/8Keep/jfx/tree/series/renderer-lab)
also supports the Mesa Zink check. Build either fork with
`bash gradlew -PCOMPILE_WAYLAND=true sdk` in its checkout, following the
[GTK and EGL prerequisites](https://github.com/8Keep/jfx/tree/series/renderer-lab/apps/toys/Wayland).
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

`-PinteropFxLib` selects the module jars and native libraries for the experiment
only. `prismPatch` and `glxAdapter` write two classifier jars into `build/libs`.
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
