package io.tlf.jme.jfx.injfx.processor;

import com.jme3.app.SimpleApplication;
import com.jme3.app.state.AppState;
import com.jme3.material.Material;
import com.jme3.math.ColorRGBA;
import com.jme3.math.Quaternion;
import com.jme3.math.Vector3f;
import com.jme3.scene.Geometry;
import com.jme3.scene.shape.Box;
import com.jme3.system.AppSettings;
import com.jme3.system.JmeContext;
import com.jme3.texture.FrameBuffer;
import com.jme3.texture.Image;
import javafx.application.Platform;
import javafx.scene.Group;
import javafx.scene.Scene;
import javafx.scene.image.ImageView;
import javafx.stage.Stage;
import javafx.stage.StageStyle;

import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/**
 * Time animation update to FX consumption. The ID travels in actual pixels,
 * so missed submissions, pulse delays and older PBO completions count.
 * A post-layout callback precedes composition and display scanout.
 */
public final class ViewportBenchmark extends SimpleApplication {
    private static final int WARMUP = 30;
    private static final int SAMPLES = 100;
    private static final int[] WIDTHS = {1920, 3840};
    private static final PixelBufferProcessor.Readback[] MODES = PixelBufferProcessor.Readback.values();
    private final CompletableFuture<Void> finished = new CompletableFuture<>();
    private final Geometry[] cubes = new Geometry[84];
    private final long[] started = new long[65536];
    private final long[] ages = new long[SAMPLES];
    private final long[] intervals = new long[SAMPLES];
    private final ColorRGBA marker = new ColorRGBA(0, 0, 0, 1);
    private final Quaternion rotation = new Quaternion();
    private PixelBufferProcessor transfer;
    private FrameBuffer output;
    private int sequence;
    private int run;
    private int frames;
    private int previousId;
    private int firstId;
    private long previousPulse;
    private long firstPulse;
    private ImageView image;
    private Stage stage;

    private ViewportBenchmark() {
        super(new AppState[0]);
    }

    public static void main(String[] args) throws Exception {
        var app = new ViewportBenchmark();
        AppSettings settings = new AppSettings(true);
        if (Boolean.getBoolean("desktopGL")) settings.setRenderer(AppSettings.LWJGL_OPENGL32);
        settings.setUseInput(false);
        settings.setAudioRenderer(null);
        settings.setGammaCorrection(false);
        settings.setResolution(128, 128);
        settings.setFrameRate(60);
        app.setSettings(settings);
        app.setShowSettings(false);
        app.setPauseOnLostFocus(false);
        Platform.startup(app::startFx);
        try {
            app.finished.get(220, TimeUnit.SECONDS);
        } finally {
            if (app.getContext() != null) app.stop(true);
            Platform.exit();
        }
    }

    private void startFx() {
        image = new ImageView();
        stage = new Stage(StageStyle.UNDECORATED);
        stage.setScene(new Scene(new Group(image), WIDTHS[0], WIDTHS[0] * 9 / 16));
        stage.setX(0);
        stage.setY(0);
        stage.show();
        stage.getScene().addPostLayoutPulseListener(this::sample);
        start(JmeContext.Type.OffscreenSurface);
    }

    @Override
    public void simpleInitApp() {
        var mesh = new Box(0.34f, 0.34f, 0.34f);
        for (int i = 0; i < cubes.length; i++) {
            var material = new Material(assetManager, "Common/MatDefs/Misc/Unshaded.j3md");
            material.setColor("Color", new ColorRGBA(0.5f, 0.3f + (i % 7) * 0.1f, 1, 1));
            var cube = new Geometry("Cube", mesh);
            cube.setMaterial(material);
            cube.setLocalTranslation((i % 12 - 5.5f) * 1.2f, (i / 12 - 3) * 1.2f, 0);
            rootNode.attachChild(cube);
            cubes[i] = cube;
        }
        cam.setLocation(new Vector3f(0, 0, 10));
        cam.lookAt(Vector3f.ZERO, Vector3f.UNIT_Y);
        configure(0);
    }

    private void configure(int index) {
        int w = WIDTHS[index / MODES.length], h = w * 9 / 16;
        if (transfer != null) viewPort.removeProcessor(transfer);
        if (output == null || output.getWidth() != w) {
            if (output != null) output.dispose();
            output = new FrameBuffer(w, h, 1);
            output.addColorTarget(FrameBuffer.FrameBufferTarget.newTarget(Image.Format.RGBA8));
            output.setDepthTarget(FrameBuffer.FrameBufferTarget.newTarget(Image.Format.Depth));
            viewPort.setOutputFrameBuffer(output);
            cam.resize(w, h, false);
            cam.setFrustumPerspective(52, (float) w / h, 1, 100);
        }
        transfer = new PixelBufferProcessor(image, PixelBufferProcessor.Mode.CONTINUOUS,
                MODES[index % MODES.length]);
        transfer.setTargetFrameRate(Integer.getInteger("viewportRate", 0));
        viewPort.addProcessor(transfer);
        sequence = 0;
        marker.b = (index + 1) / 255f;
    }

    @Override
    public void simpleUpdate(float tpf) {
        if (++sequence >= started.length) throw new IllegalStateException("Frame ID overflow");
        started[sequence] = System.nanoTime();
        marker.r = (sequence >>> 8) / 255f;
        marker.g = (sequence & 255) / 255f;
        viewPort.setBackgroundColor(marker);
        for (int i = 0; i < cubes.length; i++) {
            cubes[i].setLocalRotation(rotation.fromAngles(sequence * 0.024f, sequence * 0.031f + i, 0.25f));
        }
    }

    private void sample() {
        if (finished.isDone() || image.getImage() == null) return;
        try {
            var frame = image.getImage();
            int pixel = frame.getPixelReader().getArgb(0, 0);
            if ((pixel & 255) != run + 1) return; // Previous configuration.
            int id = (pixel >>> 8) & 65535;
            if (id == previousId) return; // No new frame on this pulse.
            long now = System.nanoTime();
            int width = WIDTHS[run / MODES.length];
            if (id < previousId || frame.getWidth() != width || frame.getHeight() != width * 9 / 16
                    || frame.getPixelReader().getArgb(width - 1, width * 9 / 16 - 1) != pixel
                    || (frame.getPixelReader().getArgb((int) (width * 0.535), width * 9 / 32) & 255) != 255) {
                throw new AssertionError("Stale or corrupt frame " + id + " in run " + run);
            }
            if (++frames == WARMUP) {
                firstId = id;
                firstPulse = now;
            } else if (frames > WARMUP) {
                int at = frames - WARMUP - 1;
                ages[at] = now - started[id];
                intervals[at] = now - previousPulse;
            }
            previousId = id;
            previousPulse = now;
            if (frames != WARMUP + SAMPLES) return;
            Arrays.sort(ages);
            Arrays.sort(intervals);
            var mode = MODES[run % MODES.length];
            System.out.printf("%dx%d %s %.1f updates/s, FX age p50/p95/p99 %.2f/%.2f/%.2f ms, "
                            + "interval p95 %.2f ms, delivered %d/%d, FX scale %.1f%n",
                    width, width * 9 / 16, mode, SAMPLES * 1e9 / (now - firstPulse),
                    ages[49] / 1e6, ages[94] / 1e6, ages[98] / 1e6, intervals[94] / 1e6,
                    SAMPLES, id - firstId, stage.getRenderScaleX());
            int next = ++run;
            frames = previousId = 0;
            if (next < WIDTHS.length * MODES.length) {
                int w = WIDTHS[next / MODES.length];
                stage.setWidth(w);
                stage.setHeight(w * 9 / 16);
            }
            enqueue(() -> {
                try {
                    if (transfer.isUsingPbo() != (mode != PixelBufferProcessor.Readback.SYNCHRONOUS)) {
                        throw new AssertionError("Unexpected fallback for " + mode);
                    }
                    if (next < WIDTHS.length * MODES.length) configure(next);
                    else finished.complete(null);
                } catch (Throwable error) {
                    finished.completeExceptionally(error);
                }
            });
        } catch (Throwable error) {
            finished.completeExceptionally(error);
        }
    }

    @Override
    public void destroy() {
        if (transfer != null) viewPort.removeProcessor(transfer);
        if (output != null) output.dispose();
        super.destroy();
    }

    @Override
    public void handleError(String message, Throwable error) {
        finished.completeExceptionally(new IllegalStateException(message, error));
    }
}
