package com.sun.prism.es2;

import com.sun.javafx.scene.DirtyBits;
import com.sun.javafx.scene.NodeHelper;
import com.sun.javafx.scene.shape.RectangleHelper;
import com.sun.javafx.sg.prism.NGNode;
import com.sun.javafx.sg.prism.NGRectangle;
import com.sun.javafx.tk.RenderJob;
import com.sun.javafx.tk.Toolkit;
import com.sun.prism.Graphics;
import com.sun.prism.ResourceFactory;
import com.sun.prism.Texture;
import javafx.application.Platform;
import javafx.scene.Node;
import javafx.scene.shape.Rectangle;

import java.util.Objects;
import java.util.concurrent.CompletableFuture;

/**
 * Experimental javafx.graphics patch for OpenJFX 25. Prism owns the texture.
 * A producer borrows it on the render thread and must order writes against
 * previous and subsequent sampling before returning. No JavaFX calls there.
 */
public final class SharedTextureView extends Rectangle {
    public interface Producer {
        void render(int texture, int width, int height, long generation);
        void dispose();
    }

    private static final class Helper extends RectangleHelper {
        static void install(SharedTextureView node) {
            setHelper(node, new Helper());
        }

        @Override
        protected NGNode createPeerImpl(Node node) {
            return ((SharedTextureView) node).surface;
        }

        @Override
        protected void updatePeerImpl(Node node) {
            super.updatePeerImpl(node);
            SharedTextureView view = (SharedTextureView) node;
            view.surface.update((int) view.getWidth(), (int) view.getHeight());
        }
    }

    private final Surface surface;

    public SharedTextureView(int width, int height, Producer producer) {
        super(width, height);
        surface = new Surface(Objects.requireNonNull(producer));
        Helper.install(this);
    }

    /** Invalidate on FX. Multiple invalidations may be coalesced into one pulse. */
    public void requestFrame() {
        if (!Platform.isFxApplicationThread()) throw new IllegalStateException("Requires FX thread");
        NodeHelper.markDirty(this, DirtyBits.NODE_CONTENTS);
    }

    /** Call after removing the node and before shutting down the toolkit. */
    public CompletableFuture<Void> disposeAsync() {
        if (!Platform.isFxApplicationThread()) throw new IllegalStateException("Requires FX thread");
        Toolkit.getToolkit().addRenderJob(new RenderJob(surface::dispose));
        return surface.disposed;
    }

    private static final class Surface extends NGRectangle {
        final CompletableFuture<Void> disposed = new CompletableFuture<>();
        private final Producer producer;
        private ES2RTTexture target;
        private ResourceFactory factory;
        private int width, height;
        private long generation;
        private boolean dirty;

        Surface(Producer producer) {
            this.producer = producer;
        }

        void update(int width, int height) {
            this.width = width;
            this.height = height;
            dirty = true;
            visualsChanged();
        }

        @Override protected boolean supportsOpaqueRegions() { return false; }

        @Override
        protected void renderContent(Graphics g) {
            if (disposed.isDone() || width < 1 || height < 1) return;
            if (!(g instanceof ES2Graphics)) throw new IllegalStateException("Requires Prism ES2");
            if (target != null) {
                target.lock();
                if (target.isSurfaceLost() || factory != g.getResourceFactory()
                        || target.getContentWidth() != width || target.getContentHeight() != height) {
                    target.unlock();
                    target.dispose();
                    target = null;
                }
            }
            if (target == null) {
                factory = g.getResourceFactory();
                target = (ES2RTTexture) factory.createRTTexture(width, height, Texture.WrapMode.CLAMP_NOT_NEEDED, false);
                if (target == null) throw new IllegalStateException("Prism texture allocation failed");
                generation++;
                dirty = true;
            }
            try {
                if (target.getContentX() != 0 || target.getContentY() != 0
                        || target.getPhysicalWidth() != width || target.getPhysicalHeight() != height) {
                    throw new IllegalStateException("Prototype requires an unpadded texture");
                }
                if (dirty) {
                    // Submit any earlier draws that reference this texture before the producer fence.
                    target.context.flushVertexBuffer();
                    producer.render(target.getNativeSourceHandle(), width, height, generation);
                    // GL shared-object visibility requires a rebind after the wait,
                    // even if Prism already has this texture cached as current.
                    GLContext gl = target.context.getGLContext();
                    int bound = gl.getBoundTexture();
                    gl.setBoundTexture(target.getNativeSourceHandle());
                    if (bound != target.getNativeSourceHandle()) gl.setBoundTexture(bound);
                    dirty = false;
                }
                g.drawTexture(target, 0, 0, width, height, 0, height, width, 0);
            } finally {
                target.unlock();
            }
        }

        void dispose() {
            if (disposed.isDone()) return;
            try {
                try {
                    producer.dispose();
                } finally {
                    if (target != null) target.dispose();
                    target = null;
                }
                disposed.complete(null);
            } catch (Throwable failure) {
                disposed.completeExceptionally(failure);
            }
        }
    }
}
