package io.tlf.jme.jfx.interop;

import com.jme3.renderer.Camera;
import com.jme3.renderer.RenderManager;
import com.jme3.renderer.ViewPort;
import com.jme3.renderer.lwjgl.LwjglGL;
import com.jme3.renderer.lwjgl.LwjglGLExt;
import com.jme3.renderer.lwjgl.LwjglGLFboGL3;
import com.jme3.renderer.opengl.GLRenderer;
import com.jme3.system.NanoTimer;
import com.jme3.texture.FrameBuffer;
import com.jme3.texture.Image;
import com.jme3.texture.Texture2D;
import com.sun.prism.es2.SharedTextureView;

import org.lwjgl.opengl.GL11C;

import java.util.Objects;

/** jME renders into Prism's allocation. The callback runs on the Prism thread. */
public final class SharedJmeRenderer implements SharedTextureView.Producer {
    @FunctionalInterface
    public interface Scene {
        void update(ViewPort view, float seconds);
    }

    private final Scene scene;
    private SharedGlContext context;
    private GLRenderer renderer;
    private RenderManager manager;
    private final NanoTimer timer = new NanoTimer();
    private ViewPort view;
    private long generation;
    private boolean disposed;

    public SharedJmeRenderer(Scene scene) {
        this.scene = Objects.requireNonNull(scene);
    }

    @Override
    public void render(int texture, int width, int height, long generation) {
        if (disposed) throw new IllegalStateException("Renderer is disposed");
        if (context == null) {
            context = SharedTextureView.usesWaylandEgl() ? new EglContext() : new GlxContext();
        }
        context.produce(() -> {
            if (renderer == null) {
                renderer = new GLRenderer(new LwjglGL(), new LwjglGLExt(), new LwjglGLFboGL3());
                renderer.initialize();
                manager = new RenderManager(renderer);
                manager.setTimer(timer);
                view = manager.createMainView("Shared", new Camera(width, height));
                view.setClearFlags(true, true, true);
            }
            if (this.generation != generation) {
                if (!GL11C.glIsTexture(texture)) throw new IllegalStateException("Texture is not shared");
                if (view.getOutputFrameBuffer() != null) view.getOutputFrameBuffer().dispose();
                // Skip jME allocation and registration. Only Prism may delete this texture.
                Texture2D borrowed = new Texture2D(width, height, Image.Format.RGBA8);
                borrowed.getImage().setId(texture);
                borrowed.getImage().clearUpdateNeeded();
                FrameBuffer output = new FrameBuffer(width, height, 1);
                output.addColorTarget(FrameBuffer.FrameBufferTarget.newTarget(borrowed));
                output.setDepthTarget(FrameBuffer.FrameBufferTarget.newTarget(Image.Format.Depth));
                view.getCamera().resize(width, height, true);
                view.setOutputFrameBuffer(output);
                this.generation = generation;
            }
            timer.update();
            float seconds = timer.getTimePerFrame();
            scene.update(view, seconds);
            for (var spatial : view.getScenes()) {
                spatial.updateLogicalState(seconds);
                spatial.updateGeometricState();
            }
            manager.render(seconds, false);
            renderer.postFrame();
        });
    }

    @Override
    public void dispose() {
        disposed = true;
        if (context == null) return;
        try {
            if (renderer != null) context.cleanup(renderer::cleanup);
        } finally {
            context.close();
            context = null;
        }
    }
}
