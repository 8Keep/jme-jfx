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
import javafx.beans.value.ChangeListener;
import javafx.geometry.Rectangle2D;
import javafx.scene.Scene;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelBuffer;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import javafx.util.Callback;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Objects;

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
    private volatile long readbackCount;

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
        return readbackCount;
    }

    /** Thread safe. Requests coalesce until the next available render. */
    public void requestFrame() {
        Session current = session;
        if (current != null) current.mailbox.request();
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
        if (current == null || !current.attached) return;
        if (out == null || out.getSamples() > 1 || out.getColorTarget() == null) {
            throw new IllegalArgumentException("Expected a resolved offscreen color framebuffer");
        }
        FrameMailbox mailbox = current.mailbox;
        if (mailbox.ready()) return;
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
        readbackCount++;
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

    // Each attachment gets a fresh mailbox. Delayed callbacks from an old
    // viewport cannot present its pending frame after reinitialization.
    private final class Session {
        final FrameMailbox mailbox = new FrameMailbox(mode == Mode.ON_DEMAND);
        volatile boolean attached;
        private PixelBuffer<IntBuffer> buffer;
        private final Runnable pulse = this::present;
        private final ChangeListener<Scene> listener = (property, old, next) -> move(old, next);
        private final Callback<PixelBuffer<IntBuffer>, Rectangle2D> update = image -> {
            mailbox.copyTo(image.getBuffer());
            return null; // Entire image is dirty.
        };

        void attach() {
            if (session != this) return;
            view.sceneProperty().addListener(listener);
            move(null, view.getScene());
        }

        void detach() {
            view.sceneProperty().removeListener(listener);
            move(view.getScene(), null);
        }

        private void move(Scene old, Scene next) {
            if (old != null) old.removePreLayoutPulseListener(pulse);
            attached = false;
            if (next != null) {
                next.addPreLayoutPulseListener(pulse);
                mailbox.request();
                attached = true;
                Platform.requestNextPulse();
            }
        }

        private void present() {
            if (session != this || !mailbox.ready()) return;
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
