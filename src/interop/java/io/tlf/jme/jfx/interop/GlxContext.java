package io.tlf.jme.jfx.interop;

import org.lwjgl.PointerBuffer;
import org.lwjgl.system.linux.X11;

import static org.lwjgl.opengl.GLX13.*;

/**
 * A sibling GLX context keeps jME state out of Prism's state cache. All calls
 * are confined to the Prism renderer thread. The two command streams exchange
 * GPU-side fences. No glFinish or client wait is needed.
 */
final class GlxContext extends SharedGlContext {
    private final long display = glXGetCurrentDisplay();
    private final long prism = glXGetCurrentContext();
    private final long drawable;
    private final long context;
    private long original, draw, read;

    GlxContext() {
        if (display == 0 || prism == 0) throw new IllegalStateException("No current Prism GLX context");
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

    @Override void capture(boolean teardown) {
        original = glXGetCurrentContext();
        if (teardown && original == 0) {
            draw = read = 0;
            return;
        }
        if (original != prism || glXGetCurrentDisplay() != display) {
            throw new IllegalStateException("Prism GLX context changed");
        }
        draw = glXGetCurrentDrawable();
        read = glXGetCurrentReadDrawable();
    }

    @Override void activate() {
        if (!glXMakeContextCurrent(display, drawable, drawable, context)) {
            throw new IllegalStateException("Could not activate jME GLX context");
        }
    }

    @Override boolean restore() {
        if (!glXMakeContextCurrent(display, draw, read, original)) {
            throw new IllegalStateException("Cannot restore Prism GLX context");
        }
        return original != 0;
    }

    @Override void destroy() {
        glXDestroyContext(display, context);
        glXDestroyPbuffer(display, drawable);
    }
}
