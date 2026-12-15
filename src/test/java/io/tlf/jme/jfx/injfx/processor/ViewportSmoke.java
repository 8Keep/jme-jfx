package io.tlf.jme.jfx.injfx.processor;

import com.jme3.app.SimpleApplication;
import com.jme3.app.state.AppState;
import com.jme3.math.ColorRGBA;
import com.jme3.system.AppSettings;
import com.jme3.system.JmeContext;
import com.jme3.texture.FrameBuffer;
import com.jme3.texture.Image;
import io.tlf.jme.jfx.injfx.transfer.impl.ImageFrameTransfer;
import javafx.application.Platform;
import javafx.scene.Group;
import javafx.scene.Scene;
import javafx.scene.image.ImageView;
import javafx.stage.Stage;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** End-to-end rendering check, run in its own JVM so FX can shut down. */
public final class ViewportSmoke extends SimpleApplication {
    private final CompletableFuture<Void> finished = new CompletableFuture<>();
    private PixelBufferProcessor transfer;
    private FrameBuffer output;
    private int idleFrames;
    private int hiddenFrames;
    private long beforeHide;
    private Runnable resume;
    private int phase;

    private ViewportSmoke() {
        super(new AppState[0]);
    }

    public static void main(String[] args) throws Exception {
        ViewportSmoke app = new ViewportSmoke();
        AppSettings settings = new AppSettings(true);
        if (Boolean.getBoolean("desktopGL")) settings.setRenderer(AppSettings.LWJGL_OPENGL32);
        settings.setAudioRenderer(null);
        settings.setUseInput(false);
        settings.setResolution(160, 90);
        settings.setFrameRate(60);
        app.setSettings(settings);
        app.setShowSettings(false);
        app.setPauseOnLostFocus(false);
        Platform.startup(app::startFx);
        try {
            app.finished.get(20, TimeUnit.SECONDS);
        } finally {
            if (app.getContext() != null) app.stop(true);
            Platform.exit();
        }
    }

    private void startFx() {
        Platform.setImplicitExit(false);
        ImageView legacy = new ImageView();
        var frameBuffer = new FrameBuffer(8, 4, 1);
        var legacyTransfer = new ImageFrameTransfer(legacy, FrameTransferSceneProcessor.TransferMode.ALWAYS,
                frameBuffer, 1, 1);
        if (legacy.getImage().getWidth() != 8 || legacy.getImage().getHeight() != 4) {
            throw new AssertionError("Destination must match the supplied framebuffer");
        }
        legacyTransfer.dispose();
        legacyTransfer.dispose();
        legacyTransfer.copyFrameBufferToImage(null); // A stale callback must not access GL after disposal.
        ImageView image = new ImageView();
        var mode = Boolean.getBoolean("mappedPbo") ? PixelBufferProcessor.Readback.PREFER_MAPPED_PBO
                : Boolean.getBoolean("pbo") ? PixelBufferProcessor.Readback.PREFER_PBO
                : PixelBufferProcessor.Readback.SYNCHRONOUS;
        transfer = new PixelBufferProcessor(image, PixelBufferProcessor.Mode.ON_DEMAND, mode);
        transfer.setTargetFrameRate(4);
        Stage stage = new Stage();
        Group parent = new Group(image);
        Scene scene = new Scene(parent, 160, 90);
        stage.setScene(scene);
        stage.show();
        scene.addPostLayoutPulseListener(() -> {
            var frame = image.getImage();
            if (frame == null || finished.isDone()) return;
            int argb = frame.getPixelReader().getArgb(0, 0);
            if (phase == 0 && frame.getWidth() == 160 && argb == 0xffff0000) {
                phase++;
                enqueue(() -> {
                    viewPort.setBackgroundColor(ColorRGBA.Blue);
                    idleFrames = 10;
                });
            } else if (phase == 1 && frame.getWidth() == 160 && argb == 0xff0000ff) {
                phase++;
                enqueue(() -> {
                    FrameBuffer old = output;
                    resizeOutput(80, 45);
                    old.dispose();
                });
            } else if (phase == 2 && frame.getWidth() == 80 && frame.getHeight() == 45 && argb == 0xff0000ff) {
                phase++;
                enqueue(() -> {
                    viewPort.removeProcessor(transfer);
                    viewPort.setBackgroundColor(ColorRGBA.Green);
                    viewPort.addProcessor(transfer);
                });
            } else if (phase == 3 && frame.getWidth() == 80 && argb == 0xff00ff00) {
                phase++;
                parent.setVisible(false);
                checkSuspended(ColorRGBA.Yellow, () -> parent.setVisible(true));
            } else if (phase == 4 && argb == 0xffffff00) {
                phase++;
                stage.hide();
                checkSuspended(ColorRGBA.Magenta, stage::show);
            } else if (phase == 5 && argb == 0xffff00ff) {
                phase++;
                image.setVisible(false);
                checkSuspended(ColorRGBA.Cyan, () -> image.setVisible(true));
            } else if (phase == 6 && argb == 0xff00ffff) {
                System.out.println("Viewport passed: idle, resize, reattach, hidden parent, stage and view");
                finished.complete(null);
            }
        });
        start(JmeContext.Type.OffscreenSurface);
    }

    private void checkSuspended(ColorRGBA next, Runnable show) {
        enqueue(() -> {
            viewPort.setBackgroundColor(next);
            beforeHide = transfer.getReadbackCount();
            hiddenFrames = 12;
            resume = show;
        });
    }

    @Override
    public void simpleInitApp() {
        resizeOutput(160, 90);
        viewPort.setBackgroundColor(ColorRGBA.Red);
        viewPort.addProcessor(transfer);
    }

    @Override
    public void simpleUpdate(float tpf) {
        if (hiddenFrames > 0) {
            if (transfer.getReadbackCount() != beforeHide) {
                finished.completeExceptionally(new AssertionError("Readback while hidden"));
            }
            transfer.requestFrame();
            if (--hiddenFrames == 0) Platform.runLater(resume);
        }
        if (idleFrames > 0 && --idleFrames == 0) {
            if (transfer.isUsingPbo() != (Boolean.getBoolean("pbo") || Boolean.getBoolean("mappedPbo"))) {
                finished.completeExceptionally(new AssertionError("Unexpected readback backend"));
            }
            if (transfer.getReadbackCount() != 1) {
                finished.completeExceptionally(new AssertionError("Unexpected idle readback"));
            }
            transfer.requestFrame();
        }
    }

    private void resizeOutput(int width, int height) {
        output = new FrameBuffer(width, height, 1);
        output.addColorTarget(FrameBuffer.FrameBufferTarget.newTarget(Image.Format.RGBA8));
        viewPort.setOutputFrameBuffer(output);
        cam.resize(width, height, true);
    }

    @Override
    public void destroy() {
        if (viewPort != null) viewPort.removeProcessor(transfer);
        if (output != null) output.dispose();
        super.destroy();
    }

    @Override
    public void handleError(String message, Throwable error) {
        error.printStackTrace();
        finished.completeExceptionally(new IllegalStateException(message, error));
    }
}
