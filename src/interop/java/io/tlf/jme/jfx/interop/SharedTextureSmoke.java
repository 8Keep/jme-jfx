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

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** The only readback is the test's final JavaFX snapshot for each assertion. */
public final class SharedTextureSmoke {
    private static final CompletableFuture<Void> done = new CompletableFuture<>();
    private static volatile int phase;

    public static void main(String[] args) throws Exception {
        Platform.startup(() -> {
            try {
                start();
            } catch (Throwable failure) {
                done.completeExceptionally(failure);
            }
        });
        try {
            done.get(15, TimeUnit.SECONDS);
        } finally {
            Platform.exit();
        }
    }

    private static void start() {
        int[] expected = {0xffff0000, 0xff0000ff, 0xff00ff00};
        var assets = JmeSystem.newAssetManager(JmeSystem.getPlatformAssetConfigURL());
        var material = new Material(assets, "Common/MatDefs/Misc/Unshaded.j3md");
        material.setColor("Color", ColorRGBA.Yellow);
        var marker = new Geometry("Upper left", new Quad(0.5f, 0.5f));
        marker.setLocalTranslation(-0.75f, 0.25f, 0);
        marker.setMaterial(material);
        var renderer = new SharedJmeRenderer((view, seconds) -> {
            if (view.getScenes().isEmpty()) view.attachScene(marker);
            var camera = view.getCamera();
            camera.setLocation(new Vector3f(0, 0, 5));
            camera.lookAt(Vector3f.ZERO, Vector3f.UNIT_Y);
            camera.setParallelProjection(true);
            camera.setFrustum(1, 10, -1, 1, 1, -1);
            view.setBackgroundColor(switch (phase) {
                case 0 -> ColorRGBA.Red;
                case 1 -> ColorRGBA.Blue;
                default -> ColorRGBA.Green;
            });
        });
        var surface = new SharedTextureView(160, 90, renderer);
        var stage = new Stage();
        var root = new Group(surface);
        stage.setScene(new Scene(root, 160, 90));
        stage.show();
        new AnimationTimer() {
            private int ticks;
            @Override public void handle(long now) {
                if (++ticks < 4) return;
                ticks = 0;
                try {
                    var image = root.snapshot(null, null);
                    int pixel = image.getPixelReader().getArgb((int) image.getWidth() / 2, 45);
                    int yellow = image.getPixelReader().getArgb((int) image.getWidth() / 4, 22);
                    if (yellow != 0xffffff00) {
                        throw new AssertionError("Expected upper-left yellow quad, got " + Integer.toHexString(yellow));
                    }
                    System.out.printf("Shared phase %d: %08x%n", phase, pixel);
                    if (pixel != expected[phase] || image.getWidth() != surface.getWidth()) {
                        throw new AssertionError("Unexpected shared surface");
                    }
                    if (++phase == expected.length) {
                        stop();
                        root.getChildren().clear();
                        surface.disposeAsync().whenComplete((nothing, failure) -> {
                            if (failure != null) done.completeExceptionally(failure);
                            else done.complete(null);
                        });
                    } else {
                        if (phase == 2) surface.setWidth(80);
                        surface.requestFrame();
                    }
                } catch (Throwable failure) {
                    stop();
                    done.completeExceptionally(failure);
                }
            }
        }.start();
    }
}
