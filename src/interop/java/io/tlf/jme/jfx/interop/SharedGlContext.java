package io.tlf.jme.jfx.interop;

import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GLCapabilities;

import static org.lwjgl.opengl.GL32C.*;

/**
 * One producer context per view. Both contexts run on the Prism thread, but
 * the GPU can still be executing their previous commands concurrently.
 */
abstract class SharedGlContext implements AutoCloseable {
    private final Thread owner = Thread.currentThread();
    private GLCapabilities prismCaps;
    private GLCapabilities jmeCaps;
    private boolean closed;

    /** Save both current surfaces. Allow an unbound Prism context only at teardown. */
    abstract void capture(boolean teardown);
    abstract void activate();
    abstract boolean restore();
    abstract void destroy();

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

    private void checkOwner() {
        if (Thread.currentThread() != owner || closed) {
            throw new IllegalStateException("Shared context is closed or on the wrong thread");
        }
    }

    final void produce(Runnable draw) {
        checkOwner();
        capture(false);
        if (prismCaps == null) prismCaps = GL.createCapabilities();
        else GL.setCapabilities(prismCaps);
        if (!prismCaps.OpenGL32) throw new IllegalStateException("Requires desktop GL 3.2");

        long available = signal();
        long ready = 0;
        boolean switched = false;
        try {
            activate();
            switched = true;
            if (jmeCaps == null) jmeCaps = GL.createCapabilities();
            else GL.setCapabilities(jmeCaps);
            if (!jmeCaps.OpenGL32) throw new IllegalStateException("Producer requires desktop GL 3.2");
            await(available);
            available = 0;
            try {
                draw.run();
            } finally {
                // Even a failing callback may have submitted writes to Prism's texture.
                ready = signal();
            }
        } finally {
            if (switched) restorePrism();
            if (available != 0) glDeleteSync(available);
            if (ready != 0) await(ready);
        }
    }

    final void cleanup(Runnable cleanup) {
        checkOwner();
        capture(true);
        activate();
        try {
            GL.setCapabilities(jmeCaps);
            cleanup.run();
        } finally {
            restorePrism();
        }
    }

    private void restorePrism() {
        boolean bound = false;
        try {
            bound = restore();
        } finally {
            GL.setCapabilities(bound ? prismCaps : null);
        }
    }

    @Override public final void close() {
        if (closed) return;
        checkOwner();
        closed = true;
        destroy();
    }
}
