package io.tlf.jme.jfx.interop;

import com.jme3.material.Material;
import com.jme3.math.ColorRGBA;
import com.jme3.math.Vector3f;
import com.jme3.scene.Geometry;
import com.jme3.scene.shape.Quad;
import com.jme3.system.JmeSystem;
import com.sun.prism.es2.SharedTextureView;
import javafx.animation.AnimationTimer;
import javafx.application.Platform;
import javafx.scene.Group;
import javafx.scene.Scene;
import javafx.stage.Stage;
import javafx.stage.StageStyle;
import org.lwjgl.opengl.GL11C;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Use external compositor captures when requested. Otherwise check JavaFX snapshots. */
public final class SharedTextureSmoke {
    private static final CompletableFuture<Void> done = new CompletableFuture<>();
    private static volatile int phase;
    private static volatile int renderWidth, renderHeight;
    private static final int[] COLORS = {0xffff0000, 0xff0000ff, 0xff00ff00, 0xffff00ff, 0xff00ffff};
    private static final int[] WIDTHS = {160, 160, 80, 160, 120};
    private static final int[] HEIGHTS = {90, 90, 90, 120, 80};

    public static void main(String[] args) throws Exception {
        Platform.startup(() -> {
            try {
                start();
            } catch (Throwable failure) {
                done.completeExceptionally(failure);
            }
        });
        try {
            done.get(30, TimeUnit.SECONDS);
        } finally {
            Platform.exit();
        }
    }

    private static void start() {
        boolean egl = SharedTextureView.usesWaylandEgl();
        System.out.println("Shared context: " + (egl ? "Wayland EGL" : "GLX"));
        if (Boolean.getBoolean("shared.requireEgl") && !egl) {
            throw new AssertionError("Expected an OpenJFX build with Wayland EGL enabled");
        }
        Platform.setImplicitExit(false);
        String capture = System.getenv("JME_SHARED_CAPTURE");
        Path folder = capture == null ? null : Path.of(capture);
        int expectedScale = Integer.parseInt(System.getenv().getOrDefault("JME_SHARED_SCALE", "1"));
        var assets = JmeSystem.newAssetManager(JmeSystem.getPlatformAssetConfigURL());
        var material = new Material(assets, "Common/MatDefs/Misc/Unshaded.j3md");
        material.setColor("Color", ColorRGBA.Yellow);
        var marker = new Geometry("Upper left", new Quad(0.5f, 0.5f));
        marker.setLocalTranslation(-0.75f, 0.25f, 0);
        marker.setMaterial(material);
        var draws = new AtomicInteger();
        var renderer = new SharedJmeRenderer((view, seconds) -> {
            if (view.getScenes().isEmpty()) {
                if (Boolean.getBoolean("prism.es2.requireZink")) {
                    String driver = GL11C.glGetString(GL11C.GL_RENDERER);
                    if (driver == null || !driver.toLowerCase(Locale.ROOT).startsWith("zink")) {
                        done.completeExceptionally(new AssertionError("Expected Zink, got " + driver));
                    }
                }
                view.attachScene(marker);
            }
            var camera = view.getCamera();
            renderWidth = camera.getWidth();
            renderHeight = camera.getHeight();
            camera.setLocation(new Vector3f(0, 0, 5));
            camera.lookAt(Vector3f.ZERO, Vector3f.UNIT_Y);
            camera.setParallelProjection(true);
            camera.setFrustum(1, 10, -1, 1, 1, -1);
            view.setBackgroundColor(switch (phase) {
                case 0 -> ColorRGBA.Red;
                case 1 -> ColorRGBA.Blue;
                case 2 -> ColorRGBA.Green;
                case 3 -> ColorRGBA.Magenta;
                default -> ColorRGBA.Cyan;
            });
            draws.incrementAndGet();
        });
        var surface = new SharedTextureView(WIDTHS[0], HEIGHTS[0], renderer);
        // Two independent share-group members exercise LWJGL capability switching.
        var other = new SharedTextureView(96, 80, new SharedJmeRenderer((view, seconds) ->
                view.setBackgroundColor(ColorRGBA.White)));
        other.setTranslateX(200);
        var stage = new Stage(StageStyle.UNDECORATED);
        var root = new Group(surface, other);
        stage.setScene(new Scene(root, 320, 180, javafx.scene.paint.Color.BLACK));
        stage.show();
        new AnimationTimer() {
            private int remaining = Boolean.getBoolean("shared.stress") ? 180 : 0;
            private int previous;
            private int ticks;
            private boolean waiting;
            private CompletableFuture<Void> otherDisposed;

            @Override public void handle(long now) {
                try {
                    // Count producer callbacks, not FX pulses. Reuse the FBO on
                    // most frames and force a new allocation every ten frames.
                    int count = draws.get();
                    if (previous == count) return;
                    if (remaining > 0) {
                        previous = count;
                        remaining--;
                        surface.setWidth((remaining / 10) % 2 == 0 ? WIDTHS[0] : 128);
                        surface.requestFrame();
                        surface.requestFrame();
                        return;
                    }
                    if (++ticks < 5) return;
                    if (phase == 0 && previous != 0 && ticks == 5) {
                        System.out.println("Shared stress completed after " + count + " draws");
                    }
                    if (folder != null) {
                        // Keep presenting the same image until the compositor
                        // acknowledges it. Do not force a JavaFX snapshot.
                        if (!waiting) {
                            if (renderWidth != WIDTHS[phase] * expectedScale
                                    || renderHeight != HEIGHTS[phase] * expectedScale) {
                                throw new AssertionError("Unexpected jME camera size " + renderWidth + "x"
                                        + renderHeight + " at " + expectedScale + "x in phase " + phase);
                            }
                            Files.createFile(folder.resolve("ready-" + phase));
                            waiting = true;
                        }
                        if (!Files.exists(folder.resolve("resume-" + phase))) return;
                        waiting = false;
                    } else {
                        var pixels = stage.getScene().snapshot(null).getPixelReader();
                        int w = WIDTHS[phase], h = HEIGHTS[phase];
                        if (pixels.getArgb(w / 2, h / 2) != COLORS[phase]
                                || pixels.getArgb(w / 4, h / 4) != 0xffffff00
                                || pixels.getArgb(w + 8, 40) != 0xff000000
                                || pixels.getArgb(240, 40) != (phase == 4 ? 0xff000000 : 0xffffffff)) {
                            throw new AssertionError("Unexpected shared pixels in phase " + phase);
                        }
                    }
                    System.out.printf("Shared phase %d: %08x%n", phase, COLORS[phase]);
                    previous = count;
                    ticks = 0;
                    if (++phase == COLORS.length) {
                        stop();
                        root.getChildren().clear();
                        CompletableFuture.allOf(otherDisposed, surface.disposeAsync())
                                .whenComplete((nothing, failure) -> {
                                    if (failure != null) done.completeExceptionally(failure);
                                    else done.complete(null);
                                });
                        return;
                    }
                    if (phase == 3) stage.hide();
                    if (phase == 4) {
                        root.getChildren().remove(other);
                        otherDisposed = other.disposeAsync();
                    }
                    surface.setWidth(WIDTHS[phase]);
                    surface.setHeight(HEIGHTS[phase]);
                    surface.requestFrame();
                    if (phase == 3) stage.show();
                } catch (Throwable failure) {
                    stop();
                    done.completeExceptionally(failure);
                }
            }
        }.start();
    }
}
