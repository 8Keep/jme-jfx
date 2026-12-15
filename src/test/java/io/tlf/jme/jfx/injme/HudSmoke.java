package io.tlf.jme.jfx.injme;

import com.jme3.app.Application;
import com.jme3.app.SimpleApplication;
import io.tlf.jme.jfx.JavaFxUI;
import io.tlf.jme.jfx.impl.JmeUpdateLoop;
import io.tlf.jme.jfx.impl.SceneNotifier;
import com.jme3.app.state.AppState;
import com.jme3.math.ColorRGBA;
import com.jme3.renderer.RenderManager;
import com.jme3.system.AppSettings;
import com.jme3.system.JmeContext;
import com.jme3.texture.FrameBuffer;
import com.jme3.texture.Image;
import com.sun.javafx.cursor.CursorFrame;
import com.sun.javafx.cursor.CursorType;
import io.tlf.jme.jfx.injme.cursor.CursorDisplayProvider;
import javafx.application.Platform;
import javafx.scene.Group;
import javafx.scene.Scene;
import javafx.scene.paint.Color;
import javafx.scene.shape.Rectangle;

import java.nio.ByteBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Verify actual JavaFX repaint, jME texture upload, blending, and hit testing. */
public final class HudSmoke extends SimpleApplication {
    private final CompletableFuture<Void> finished = new CompletableFuture<>();
    private final ByteBuffer sample = ByteBuffer.allocateDirect(128 * 128 * 4);
    private JmeFxContainerImpl hud;
    private FrameBuffer output;
    private Rectangle square;
    private boolean changed;
    private int phase;
    private boolean dialogsVerified;

    private static final class Dialog extends Rectangle implements SceneNotifier, JmeUpdateLoop {
        int attached;
        int detached;
        @Override public void onAttached(Application app) { attached++; }
        @Override public void onDetached() { detached++; }
        @Override public void update(float tpf) {}
    }

    // Queue several requests from jME before FX has applied them. The barrier runs
    // after the corresponding callbacks have been enqueued on the render thread.
    private void checkDialogs() {
        JavaFxUI.setInstallAdapter(false);
        JavaFxUI.initialize(this);
        JavaFxUI ui = JavaFxUI.getInstance();
        Dialog first = new Dialog();
        Dialog second = new Dialog();
        enqueue(() -> {
            ui.removeDialog();
            ui.showDialog(first);
            ui.showDialog(second, false);
            ui.removeDialog();
            ui.removeDialog();
            ui.showDialog(first);
            ui.removeAllChildren();
            Platform.runLater(() -> {
                if (first.getParent() != null || second.getParent() != null) {
                    finished.completeExceptionally(new AssertionError("Dialog remained attached"));
                }
                enqueue(() -> {
                    if (first.attached != 2 || first.detached != 2 || second.attached != 1 || second.detached != 1) {
                        finished.completeExceptionally(new AssertionError("Unbalanced dialog callbacks"));
                    }
                    dialogsVerified = true;
                });
            });
        });
    }

    private HudSmoke() {
        super(new AppState[0]);
    }

    public static void main(String[] args) throws Exception {
        HudSmoke app = new HudSmoke();
        AppSettings settings = new AppSettings(true);
        if (Boolean.getBoolean("desktopGL")) settings.setRenderer(AppSettings.LWJGL_OPENGL32);
        settings.setAudioRenderer(null);
        settings.setGammaCorrection(false);
        settings.setResolution(128, 128);
        settings.setFrameRate(60);
        app.setSettings(settings);
        app.setShowSettings(false);
        app.setPauseOnLostFocus(false);
        app.start(JmeContext.Type.OffscreenSurface);
        try {
            app.finished.get(20, TimeUnit.SECONDS);
        } finally {
            app.stop(true);
        }
    }

    @Override
    public void simpleInitApp() {
        output = new FrameBuffer(128, 128, 1);
        output.addColorTarget(FrameBuffer.FrameBufferTarget.newTarget(Image.Format.RGBA8));
        guiViewPort.setOutputFrameBuffer(output);
        guiViewPort.setClearFlags(true, true, true);
        guiViewPort.setBackgroundColor(ColorRGBA.Black);
        hud = JmeFxContainerImpl.install(this, guiNode, new CursorDisplayProvider() {
            public void prepare(CursorType type) {}
            public void show(CursorFrame frame) {}
        });
        Platform.runLater(() -> {
            checkDialogs();
            square = new Rectangle(64, 128, Color.RED);
            Group root = new Group(square);
            hud.setScene(new Scene(root, 128, 128, Color.TRANSPARENT), root);
        });
    }

    @Override
    public void simpleUpdate(float tpf) {
        changed = hud.isNeedWriteToJme();
        if (changed) hud.writeToJme();
    }

    @Override
    public void simpleRender(RenderManager manager) {
        if (phase == 2 && dialogsVerified && !finished.isDone()) {
            System.out.println("HUD passed: dialog replacement, repeated close, blending and hit testing");
            finished.complete(null);
        }
        if (!changed || !hud.isCovered(32, 64) || finished.isDone()) return;
        if (hud.isCovered(96, 64)) throw new AssertionError("Transparent hit");
        renderer.readFrameBuffer(output, sample.clear());
        int rgba = sample.getInt((64 * 128 + 32) * 4);
        System.out.printf("HUD sample %08x%n", rgba);
        if (phase == 0 && rgba == 0xff0000ff) {
            phase++;
            Platform.runLater(() -> square.setFill(new Color(0, 0, 1, 0.5)));
        } else if (phase == 1 && Math.abs((rgba >>> 8) - 128) <= 1) {
            phase++;
        }
    }

    @Override
    public void handleError(String message, Throwable error) {
        finished.completeExceptionally(new IllegalStateException(message, error));
    }
}
