package io.tlf.jme.jfx.interop;

import org.lwjgl.system.MemoryStack;

import static org.lwjgl.egl.EGL14.*;

/**
 * Share Prism's desktop GL objects on its existing EGLDisplay. jME draws
 * exclusively to FBOs, so it needs neither a native window nor a pbuffer.
 * The Wayland connection, display and presentation surfaces stay with Glass.
 */
final class EglContext extends SharedGlContext {
    private final long display = eglGetCurrentDisplay();
    private final long prism = eglGetCurrentContext();
    private final long context;
    private long original, draw, read;

    EglContext() {
        if (display == EGL_NO_DISPLAY || prism == EGL_NO_CONTEXT || eglQueryAPI() != EGL_OPENGL_API) {
            throw new IllegalStateException("Requires a current Prism desktop OpenGL EGL context");
        }
        try (var stack = MemoryStack.stackPush()) {
            var id = stack.mallocInt(1);
            if (!eglQueryContext(display, prism, EGL_CONFIG_ID, id)) throw failure("eglQueryContext");
            var config = stack.mallocPointer(1);
            var count = stack.mallocInt(1);
            if (!eglChooseConfig(display, stack.ints(EGL_CONFIG_ID, id.get(0), EGL_NONE), config, count)
                    || count.get(0) != 1) {
                throw failure("finding Prism's EGL config");
            }
            context = eglCreateContext(display, config.get(0), prism, stack.ints(EGL_NONE));
            if (context == EGL_NO_CONTEXT) throw failure("sharing Prism's EGL context");
        }
    }

    @Override void capture(boolean teardown) {
        original = eglGetCurrentContext();
        if (teardown && original == EGL_NO_CONTEXT) {
            draw = read = EGL_NO_SURFACE;
            return;
        }
        if (original != prism || eglGetCurrentDisplay() != display || eglQueryAPI() != EGL_OPENGL_API) {
            throw new IllegalStateException("Prism EGL context changed");
        }
        // Prism may be current on a different window or on no surface at all.
        draw = eglGetCurrentSurface(EGL_DRAW);
        read = eglGetCurrentSurface(EGL_READ);
    }

    @Override void activate() {
        if (!eglMakeCurrent(display, EGL_NO_SURFACE, EGL_NO_SURFACE, context)) {
            throw failure("activating the surfaceless jME context");
        }
    }

    @Override boolean restore() {
        if (!eglMakeCurrent(display, draw, read, original)) throw failure("restoring Prism");
        return original != EGL_NO_CONTEXT;
    }

    @Override void destroy() {
        if (!eglDestroyContext(display, context)) throw failure("destroying the jME context");
    }

    private static IllegalStateException failure(String operation) {
        return new IllegalStateException(operation + " failed with EGL error 0x" + Integer.toHexString(eglGetError()));
    }
}
