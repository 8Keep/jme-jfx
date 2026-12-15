# jme-jfx

Display a jMonkeyEngine viewport in JavaFX, or use JavaFX controls in a game.
Build this branch with JDK 25. Gradle selects JavaFX 25 and jME 3.10.0-stable
by default. Use `-PjmeVersion=3.9.0-stable` for the GLFW build. Each build
targets one engine version because jME 3.10 switched to SDL and removed OpenCL.

## A jME viewport inside JavaFX

Create the image view on the JavaFX thread and add it to a scene in a showing
stage. Keep the processor so the application can request frames and detach it.

```java
import io.tlf.jme.jfx.injfx.processor.PixelBufferProcessor;
import javafx.scene.image.ImageView;

ImageView image = new ImageView();
PixelBufferProcessor transfer = new PixelBufferProcessor(
        image, PixelBufferProcessor.Mode.CONTINUOUS);
```

On the jME render thread, use a dedicated viewport with a matching camera.
If it already has a resolved output, reuse that framebuffer. Otherwise set
one up before attaching the processor.

```java
FrameBuffer output = new FrameBuffer(width, height, 1);
output.addColorTarget(FrameBuffer.FrameBufferTarget.newTarget(Image.Format.RGBA8));
output.setDepthTarget(FrameBuffer.FrameBufferTarget.newTarget(Image.Format.Depth));
viewPort.getCamera().resize(width, height, true);
viewPort.setOutputFrameBuffer(output);
viewPort.addProcessor(transfer);
```

Install the processor last. Use a full-frame, single-sample target whose bytes
are display-ready straight-alpha RGBA. Resolve MSAA first. Only the specified
viewport is captured. Separate GUI viewports and input forwarding are outside
this processor. The [runnable example](src/test/java/io/tlf/jme/jfx/injfx/processor/ViewportSmoke.java)
uses an offscreen jME application and a JavaFX stage.

- For static scenes choose `Mode.ON_DEMAND`. Call `transfer.requestFrame()`
  after changing the scene on the render thread. The initial frame and size
  changes refresh automatically. Requests coalesce. This saves readbacks
  while the jME update and render loops continue.
- For a live preview, `transfer.setTargetFrameRate(30)` paces new captures
  independently of the jME simulation. Use zero to remove the limit.
  Initial frames and resizes bypass it. Pending PBOs keep draining.
- Transfers stop when the view is detached, the image or an ancestor is
  invisible, the window is hidden or the stage is iconified. Showing the
  view requests fresh pixels even in on-demand mode. The last image stays
  visible until the replacement arrives.
- Resize by replacing the viewport output and resizing its camera in physical
  pixels on the jME thread. The next available frame sets the FX image size.
- On shutdown, call `viewPort.removeProcessor(transfer)` on the jME thread
  before exiting JavaFX. Detach and dispose any output you own separately.
  The image view retains the last image until replaced or cleared.

## Choosing a transfer path

The two-argument constructor keeps synchronous readback. With LWJGL desktop
OpenGL 3.2+ or jME 3.10 ANGLE GLES 3, try asynchronous staging explicitly.

```java
PixelBufferProcessor transfer = new PixelBufferProcessor(
        image, PixelBufferProcessor.Mode.CONTINUOUS,
        PixelBufferProcessor.Readback.PREFER_PBO);
```

For a renderer whose lifetime you control, try
`Readback.PREFER_MAPPED_PBO` in the same constructor. It removes one full
CPU copy and saves 31.6 MiB per 4K viewport. JavaFX converts pixels directly
from a completed mapping into its own PixelBuffer. **Remove the processor
on the jME thread before any GL context restart or destruction**, including
application shutdown. Otherwise JavaFX could read an invalid native pointer.
The [sample's destroy method](src/test/java/io/tlf/jme/jfx/injfx/processor/ViewportSmoke.java)
shows the shutdown order. Keep the staged path if you cannot guarantee this.

Check `isUsingPbo()` on the render thread after initialization. The processor
falls back to synchronous readback when the renderer lacks the required caps
or a buffer/fence operation fails. Keep processing the viewport until any
on-demand read has completed. A stopped render loop cannot poll its fences.
Remove the processor with the GL context current before destroying it.

The [GPU transfer notes](docs/gpu-transfers.md) cover memory, latency and
measured readback times. For a JavaFX-hosted scene on Linux, the
[experimental shared texture](docs/gpu-transfers.md#direct-prism-texture-experiment)
lets jME render directly into a Prism texture on X11/GLX or Wayland/EGL.
It needs a separate module patch and a matching OpenJFX build. The stock
PixelBuffer modes work without the patch.

## Transfer costs

In synchronous mode the render thread reads RGBA into one reusable direct buffer. If the preceding
frame is pending, the processor skips readback. A JavaFX pre-layout pulse
listener copies the frame into a second direct buffer backing a WritableImage.
It flips rows, reorders channels and premultiplies alpha during that pass.
The two buffers use about 63 MiB at 4K, excluding renderer resources. A slow
pulse can display an older pending frame. There is no queue of later frames.
Accelerated JavaFX can still upload the image in all three PixelBuffer modes.
Use `getReadbackCount()` to check how many frames reached the FX mailbox. The existing
`ImageFrameTransfer`, Canvas and JavaFX-in-jME transfer paths are separate.

## Verification

```sh
./gradlew build reviewBridge
./gradlew viewportSmoke
./gradlew viewportSmoke -PdesktopGL
./gradlew test viewportSmoke -PjmeVersion=3.9.0-stable
./gradlew viewportSmoke -Ppbo
./gradlew viewportSmoke -PmappedPbo
./gradlew hudSmoke
./gradlew transferBenchmark
./gradlew readbackBenchmark
./gradlew readbackBenchmark -PdesktopGL
./gradlew viewportBenchmark
./gradlew viewportBenchmark -PdesktopGL
./gradlew viewportBenchmark -PviewportRate=30
```

`reviewBridge` runs SpotBugs on the main classes, interop and OpenJFX
adapters. CI publishes the HTML and XML from `build/reports/spotbugs/`.
The report includes mutable references. Check ownership before adding a
defensive copy, especially for live JavaFX nodes and render targets.

The smoke tests and benchmarks require a display. On Linux CI use
`xvfb-run -a` before the command. ANGLE also needs a working Vulkan driver
on Linux. The smoke test checks the image pixels, idle readback count,
resizing, reattachment and visibility changes. For the live 4K benchmark
use a display large enough for the stage, for example
`xvfb-run -a -s "-screen 0 4096x2304x24" ./gradlew viewportBenchmark`.
See the [benchmark results](docs/gpu-transfers.md#live-viewport-benchmark)
for the throughput and frame age measurements.

`transferBenchmark` uses opaque, prefilled buffers on the FX thread, a null
renderer and 30 warmup iterations. It alternates the order of the two paths
for 100 timed samples. The baseline uses the existing ImageFrameTransfer in
ALWAYS mode. The new path includes row inversion. Times exclude GPU work,
scheduling, scene composition and display. One Linux cloud run on JDK 25
and JavaFX 25 gave these CPU times in milliseconds.

| Size | Existing median | Existing p95 | PixelBuffer median | PixelBuffer p95 |
|---|---:|---:|---:|---:|
| 1920 × 1080 | 7.38 | 10.41 | 1.09 | 2.58 |
| 3840 × 2160 | 28.12 | 44.96 | 7.86 | 14.29 |

## JavaFX controls inside jME

Prism repaints now go straight into reusable direct buffers. jME adopts
the newest completed buffer on update. The bridge performs no further
full-image CPU copies. JavaFX still copies its embedded pixels, and jME
still uploads the texture. Static controls require no repeated uploads.
The HUD test verifies transparent hit testing and premultiplied blending.

The original JavaSaBr and Jayfella integration supports FXML and CSS.
The following setup uses a local snapshot built with
`./gradlew publishToMavenLocal`. Include `mavenLocal()` and `mavenCentral()`
in your application's repositories. Keep the jME version aligned with the
one used to build the snapshot.

**Gradle**
``` groovy

// add the openjfx plugin so you can use javafx
plugins {
    id 'org.openjfx.javafxplugin' version '0.1.0'
}

// choose the javafx modules you want to import.
javafx {
    version = "25"
    modules = [ 'javafx.controls', 'javafx.fxml' ]
}

// import the jme-jfx dependency
dependencies {
    implementation 'io.tlf.jme:jme-jfx:2.0.0-SNAPSHOT'
}
```


**Integrate it into your game**
-
``` java

public class Main extends SimpleApplication {

    public static void main(String... args) {
        Main main = new Main();
        main.start();
    }

    TestJavaFx() {
        super(new StatsAppState());
    }


    @Override
    public void simpleInitApp() {

        JavaFxUI.initialize(this);
        
        Button button = new Button("Click Me");
        JavaFxUI.getInstance().attachChild(button);
    }
}

```

**Controls**
-
You may create any JavaFX object that extends **javafx.scene.Node** in either code or fxml.
Controllers and loading fxml from resources are all supported.

Controls are added and removed similar to the jmonkey workflow via the JavaFxUI static class.

``` java

// add a control
JavaFxUI.getInstance().attachChild(javafx.scene.Node node);

// remove a control
JavaFxUI.getInstance().detachChild(javafx.scene.Node node);
JavaFxUI.getInstance().detachChild(String fxId);

// get a control
JavaFxUI.getInstance().getChild(String fxId);

```

Since all JavaFX controls run in the JavaFX thread, you may need to alternate between the JME thread and
the JavaFX thread. There are two convenience methods provided to do this.

``` java

// do something in the JavaFX thread (such as update a label text)
JavaFxUI.getInstance().runInJavaFxThread(() -> {
    myLabel.setText("changed text");
});

// do something in the JME thread (such as manipulate the scene)
JavaFxUI.getInstance().runInJmeThread(() -> {
    someJmeNode.setLocalTranslation(x, y, z);
});

```

Although JavaFX alerts are supported, you may wish to display an in-game custom dialog.
These dialogs allow you to dim the background and stop background objects being clicked.

``` java

// display a javafx control that is centered in the screen with a dimmed background.
JavaFxUI.getInstance().showDialog(myJavaFxControl)

// display a javafx control that is centered and NOT dimmed.
JavaFxUI.getInstance().showDialog(myJavaFxControl, false);

// remove the dialog
JavaFxUI.getInstance().removeDialog();

```

**Update Loops**
-
If you need an update loop in your control, implement the JmeUpdateLoop interface and you will be provided with a
 `update(float tpf)` method that will be called every frame.

``` java
public class MyControl implements JmeUpdateLoop {
    @Override
    public void update(float tpf) {
        // update logic goes here...
    }
}
```

**Add and Remove Notifications**
-
If your control requires notification that it has been added or removed, implement the SceneNotifier interface.
You will be provided with an `onAttached(Application app)` and `void onDetached()` method that is called when it is added and removed from the scene.

``` java
public class MyControl implements SceneNotifier {
    @Override
    public void onAttached(Application app) {
        // called whenever you add this control to the JavaFX scene.
    }

    @Override
    public void onDetached() {
        // called whenever this control is removed from the scene.
    }

}
```
