package io.tlf.jme.jfx.injfx.processor;

import com.jme3.post.SceneProcessor;
import com.jme3.profile.AppProfiler;
import com.jme3.renderer.RenderManager;
import com.jme3.renderer.Renderer;
import com.jme3.renderer.ViewPort;
import com.jme3.renderer.queue.RenderQueue;
import com.jme3.texture.FrameBuffer;
import com.jme3.texture.Image;
import javafx.application.Platform;
import javafx.beans.InvalidationListener;
import javafx.beans.Observable;
import javafx.geometry.Rectangle2D;
import javafx.scene.Node;
import javafx.scene.Scene;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelBuffer;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import javafx.stage.Stage;
import javafx.stage.Window;
import javafx.util.Callback;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Presents one dedicated jME viewport in an ImageView. Install last, after
 * resolving multisampling, with a full-size, straight-alpha RGBA8 output.
 * The caller owns the framebuffer and must remove the processor on shutdown.
 * Start JavaFX before attaching. Only the FX thread touches the ImageView.
 */
public final class PixelBufferProcessor implements SceneProcessor {
    public enum Mode { CONTINUOUS, ON_DEMAND }

    public enum Readback {
        SYNCHRONOUS,
        PREFER_PBO,
        /**
         * FX reads the completed GL mapping directly. Remove this processor
         * on the render thread before restarting or destroying the GL context.
         * This includes application shutdown. Use PREFER_PBO when the context
         * lifetime cannot be controlled.
         */
        PREFER_MAPPED_PBO
    }

    private final Readback readback;
    private PboReadback pbo;
    private final ImageView view;
    private final Mode mode;
    private Renderer renderer;
    private volatile Session session;
    private final AtomicLong readbackCount = new AtomicLong();
    private volatile long interval;

    public PixelBufferProcessor(ImageView view, Mode mode) {
        this(view, mode, Readback.SYNCHRONOUS);
    }

    public PixelBufferProcessor(ImageView view, Mode mode, Readback readback) {
        this.readback = Objects.requireNonNull(readback);
        this.view = Objects.requireNonNull(view);
        this.mode = Objects.requireNonNull(mode);
    }

    /** Inspect on the render thread after initialization. */
    public boolean isUsingPbo() {
        return pbo != null;
    }

    /** Frames published to FX, excluding superseded PBO submissions. Includes reattachments. */
    public long getReadbackCount() {
        return readbackCount.get();
    }

    /**
     * Set a target rate for new readbacks, or zero for unrestricted delivery
     * (the default). Does not throttle jME rendering or polling pending PBOs.
     * Initial frames and resizes bypass pacing. Safe from any thread.
     */
    public void setTargetFrameRate(int framesPerSecond) {
        if (framesPerSecond < 0) throw new IllegalArgumentException("Negative frame rate");
        interval = framesPerSecond == 0 ? 0 : Math.max(1, 1_000_000_000L / framesPerSecond);
    }

    /** Thread safe. Requests coalesce until the next available render. */
    public void requestFrame() {
        Session current = session;
        FrameMailbox mailbox = current == null ? null : current.mailbox;
        if (mailbox != null) mailbox.request();
    }

    @Override
    public void initialize(RenderManager manager, ViewPort viewport) {
        if (isInitialized()) throw new IllegalStateException("Already attached");
        renderer = manager.getRenderer();
        if (readback != Readback.SYNCHRONOUS) {
            pbo = PboReadback.create(renderer, readback == Readback.PREFER_MAPPED_PBO);
        }
        Session next = new Session();
        session = next;
        Platform.runLater(next::attach);
    }

    @Override
    public boolean isInitialized() {
        return session != null;
    }

    @Override
    public void postFrame(FrameBuffer out) {
        Session current = session;
        FrameMailbox mailbox = current == null ? null : current.mailbox;
        if (mailbox == null) {
            if (pbo != null) pbo.close();
            return;
        }
        if (out == null || out.getSamples() > 1 || out.getColorTarget() == null) {
            throw new IllegalArgumentException("Expected a resolved offscreen color framebuffer");
        }
        if (mailbox.ready()) return;
        mailbox.setInterval(interval);
        if (pbo != null) {
            try {
                if (pbo.pump(renderer, out, mailbox)) publish(mailbox);
                return;
            } catch (PboReadback.Failure failure) {
                System.getLogger(getClass().getName()).log(System.Logger.Level.WARNING,
                        "Switching to synchronous readback", failure);
                pbo.close();
                pbo = null;
                mailbox.request();
            }
        }
        ByteBuffer target = mailbox.begin(out.getWidth(), out.getHeight());
        if (target == null) return;
        try {
            renderer.readFrameBufferWithFormat(out, target, Image.Format.RGBA8);
        } catch (RuntimeException | Error failure) {
            mailbox.request();
            throw failure;
        }
        publish(mailbox);
    }

    private void publish(FrameMailbox mailbox) {
        readbackCount.incrementAndGet();
        mailbox.publish();
        Platform.requestNextPulse();
    }

    @Override
    public void cleanup() {
        Session old = session;
        session = null;
        if (pbo != null) {
            pbo.close();
            pbo = null;
        }
        renderer = null;
        if (old != null) Platform.runLater(old::detach);
    }

    @Override public void reshape(ViewPort vp, int width, int height) { requestFrame(); }
    @Override public void preFrame(float tpf) {}
    @Override public void postQueue(RenderQueue queue) {}
    @Override public void setProfiler(AppProfiler profiler) {}

    // Only FX follows the visibility chain. The render thread needs just
    // a volatile read and cannot publish an old frame into a resumed view.
    private final class Session {
        volatile FrameMailbox mailbox;
        private Scene active;
        private final ArrayList<Observable> watched = new ArrayList<>();
        private final InvalidationListener visibility = ignored -> attach();
        private PixelBuffer<IntBuffer> buffer;
        private final Runnable pulse = this::present;
        private final Callback<PixelBuffer<IntBuffer>, Rectangle2D> update = image -> {
            mailbox.copyTo(image.getBuffer());
            return null; // Entire image is dirty.
        };

        void attach() {
            if (session != this) return;
            detach();
            watch(view.sceneProperty());
            Scene scene = view.getScene();
            if (scene == null) return;
            watch(scene.windowProperty());
            Window window = scene.getWindow();
            if (window == null) return;
            watch(window.showingProperty());
            if (!window.isShowing()) return;
            if (window instanceof Stage stage) {
                watch(stage.iconifiedProperty());
                if (stage.isIconified()) return;
            }
            for (Node node = view; node != null; node = node.getParent()) {
                watch(node.visibleProperty());
                if (!node.isVisible()) return;
                watch(node.parentProperty());
            }
            active = scene;
            scene.addPreLayoutPulseListener(pulse);
            mailbox = new FrameMailbox(mode == Mode.ON_DEMAND);
            Platform.requestNextPulse();
        }

        private void watch(Observable property) {
            property.addListener(visibility);
            watched.add(property);
        }

        void detach() {
            mailbox = null;
            if (active != null) active.removePreLayoutPulseListener(pulse);
            active = null;
            for (Observable property : watched) property.removeListener(visibility);
            watched.clear();
        }

        private void present() {
            // An image listener can hide or reparent the view during setImage.
            FrameMailbox mailbox = this.mailbox;
            if (session != this || mailbox == null || !mailbox.ready()) return;
            try {
                int width = mailbox.width();
                int height = mailbox.height();
                if (buffer == null || buffer.getWidth() != width || buffer.getHeight() != height) {
                    IntBuffer pixels = ByteBuffer.allocateDirect(width * height * 4)
                            .order(ByteOrder.nativeOrder()).asIntBuffer();
                    buffer = new PixelBuffer<>(width, height, pixels, PixelFormat.getIntArgbPreInstance());
                    if (mailbox.copyTo(pixels) && session == this) {
                        view.setImage(new WritableImage(buffer));
                    }
                } else {
                    buffer.updateBuffer(update);
                }
            } finally {
                mailbox.release();
            }
        }
    }
}
