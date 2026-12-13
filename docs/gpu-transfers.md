# GPU transfers and OpenJFX experiment

## What changes per frame

| Path | Transfers and ownership |
|---|---|
| Synchronous viewport | GL readback into a direct buffer, one conversion pass into FX storage, then Prism upload on accelerated pipelines |
| Fenced viewport | GL readback into a pixel pack buffer, a bulk copy after its fence signals, then the same conversion and upload |
| GLX experiment | jME attaches a Prism-owned texture to its framebuffer. Prism samples it in the compositor. No application pixel buffers |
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

Run `./gradlew sharedTextureSmoke glxAdapter` on Linux X11 with desktop
OpenGL 3.2+ and JavaFX 25. For software testing, prefix with `xvfb-run -a`.
The test forces Prism ES2 and bypasses its hardware qualification for Mesa.
The separate `prismPatch` and `glxAdapter` tasks create classifier jars in
`build/libs`. The normal library and publication exclude both. No installed
JDK or OpenJFX files are changed.

The [OpenJFX addition](../src/openjfx/java/com/sun/prism/es2/SharedTextureView.java)
is compiled into a patch for the named javafx.graphics module. It borrows
Rectangle's geometry and uses a custom render peer. It owns the render target,
flushes queued geometry before lending the texture and rebinds after the
producer's fence. The [GLX adapter](../src/interop/java/io/tlf/jme/jfx/interop/SharedJmeRenderer.java)
creates a separate jME renderer in a sibling context. A borrowed texture ID
skips allocation by jME. Both commands run on the Prism thread, with GPU
waits in both directions. Simulation or blocking work here will delay all FX
rendering. Pass immutable state to this renderer. Do not attach a live scene
graph from another jME thread.

For a standalone experiment put the adapter, jME and LWJGL on the classpath.
Use these VM options with the matching JavaFX SDK and patch paths.

```sh
--module-path "$PATH_TO_FX" --add-modules javafx.graphics \
--patch-module javafx.graphics="$PRISM_PATCH_JAR" \
--add-exports javafx.graphics/com.sun.prism.es2=ALL-UNNAMED \
--enable-native-access=ALL-UNNAMED,javafx.graphics -Dprism.order=es2
```

The [example](../src/interop/java/io/tlf/jme/jfx/interop/SharedTextureSmoke.java)
constructs a SharedTextureView on FX, updates a jME ViewPort in the renderer
callback, checks an asymmetric yellow quad over three different backgrounds,
resizes, removes the node and awaits disposal before toolkit shutdown.
Call `requestFrame()` on FX to invalidate the node. Keep width and height in
whole pixels and the rectangle origin at zero. Use opaque or premultiplied
output. Keep resources local to a single node, display and GL context.

An apitrace capture of the example, tracing both Prism and LWJGL, showed
Prism and jME attaching texture 2 in shared GLX contexts. The three geometry
draws were bracketed by six fence/wait pairs. The three glReadPixels calls
were the test snapshots. No glTexSubImage2D, framebuffer blit or texture-copy
call occurred, and glTexImage2D allocations had null data. These observations
describe GL API calls. They cannot exclude internal driver copies.

This prototype depends on private JavaFX 25 APIs, a working GLX share group,
and unpadded Prism textures. It does not import an existing SDL or ANGLE
context, recover a replaced GLX context, or support D3D, Metal or Wayland
native surfaces. Select the stock PixelBuffer processor for those cases.
The HUD optimization is independent and still uses JavaFX embedded-scene
internals. It does not export a JavaFX GPU target to jME.
