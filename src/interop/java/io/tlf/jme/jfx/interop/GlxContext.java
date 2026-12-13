package io.tlf.jme.jfx.interop;

import org.lwjgl.PointerBuffer;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;
import org.lwjgl.system.linux.X11;

import static org.lwjgl.opengl.GLX13.*;
import static org.lwjgl.opengl.GL32C.*;

/**
 * A sibling GLX context keeps jME state out of Prism's state cache. All calls
 * are confined to the Prism renderer thread. The two command streams exchange
 * GPU-side fences. No glFinish or client wait is needed.
 */
final class GlxContext implements AutoCloseable {
    private final long display = glXGetCurrentDisplay();
    private final long prism = glXGetCurrentContext();
    private final long drawable;
    private final long context;
    private final GLCapabilities prismCaps;
    private GLCapabilities jmeCaps;

    GlxContext() {
        if (display == 0 || prism == 0) throw new IllegalStateException("No current Prism GLX context");
        prismCaps = GL.createCapabilities();
        if (!prismCaps.OpenGL32) throw new IllegalStateException("Requires desktop GL 3.2");
        int[] attrs = {GLX_DRAWABLE_TYPE, GLX_PBUFFER_BIT, GLX_RENDER_TYPE, GLX_RGBA_BIT, 0};
        PointerBuffer configs = glXChooseFBConfig(display, X11.XDefaultScreen(display), attrs);
        if (configs == null || !configs.hasRemaining()) throw new IllegalStateException("No GLX pbuffer config");
        try {
            long config = configs.get(0);
            drawable = glXCreatePbuffer(display, config, new int[]{GLX_PBUFFER_WIDTH, 1, GLX_PBUFFER_HEIGHT, 1, 0});
            if (drawable == 0) throw new IllegalStateException("Pbuffer creation failed");
            context = glXCreateNewContext(display, config, GLX_RGBA_TYPE, prism, true);
            if (context == 0) {
                glXDestroyPbuffer(display, drawable);
                throw new IllegalStateException("GLX context sharing failed");
            }
        } finally {
            X11.XFree(configs);
        }
    }

    private static long signal() {
        long fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
        if (fence == 0) throw new IllegalStateException("Could not create GL sync");
        glFlush();
        return fence;
    }

    private static void await(long fence) {
        glWaitSync(fence, 0, GL_TIMEOUT_IGNORED);
        glDeleteSync(fence);
    }

    void produce(Runnable draw) {
        if (glXGetCurrentContext() != prism) throw new IllegalStateException("Prism context changed");
        GL.setCapabilities(prismCaps);
        long previousDraw = glXGetCurrentDrawable();
        long previousRead = glXGetCurrentReadDrawable();
        long available = signal();
        if (!glXMakeContextCurrent(display, drawable, drawable, context)) {
            glDeleteSync(available);
            throw new IllegalStateException("Could not activate jME context");
        }
        long ready = 0;
        try {
            if (jmeCaps == null) jmeCaps = GL.createCapabilities();
            else GL.setCapabilities(jmeCaps);
            await(available);
            draw.run();
            ready = signal();
        } finally {
            restore(previousDraw, previousRead, prism);
            if (ready != 0) await(ready);
        }
    }

    private void restore(long draw, long read, long original) {
        if (!glXMakeContextCurrent(display, draw, read, original)) {
            throw new IllegalStateException("Cannot restore Prism GLX context");
        }
        GL.setCapabilities(original == prism ? prismCaps : null);
    }

    void cleanup(Runnable cleanup) {
        long original = glXGetCurrentContext();
        long draw = glXGetCurrentDrawable();
        long read = glXGetCurrentReadDrawable();
        if (!glXMakeContextCurrent(display, drawable, drawable, context)) {
            throw new IllegalStateException("Cannot activate context for cleanup");
        }
        try {
            GL.setCapabilities(jmeCaps);
            cleanup.run();
        } finally {
            restore(draw, read, original);
        }
    }

    @Override
    public void close() {
        glXDestroyContext(display, context);
        glXDestroyPbuffer(display, drawable);
        GL.setCapabilities(null);
    }
}
