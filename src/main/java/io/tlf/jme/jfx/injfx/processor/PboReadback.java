package io.tlf.jme.jfx.injfx.processor;

import com.jme3.renderer.Caps;
import com.jme3.renderer.Renderer;
import com.jme3.renderer.opengl.GLRenderer;
import com.jme3.texture.FrameBuffer;
import org.lwjgl.opengl.GL32C;
import org.lwjgl.opengles.GLES30;

import java.nio.ByteBuffer;

import static org.lwjgl.opengl.GL32C.*;

/**
 * Two pixel pack buffers, owned exclusively by the current jME GL context.
 * Poll with zero timeout. In mapped mode a completed slot stays mapped until
 * FX releases the mailbox. All GL operations still run on the render thread.
 */
final class PboReadback implements AutoCloseable {
    static final class Failure extends RuntimeException {
        Failure(String message) { super(message); }
    }

    private static final class Slot {
        int id;
        long fence;
        ByteBuffer mapping;
    }

    private final Slot[] slots = {new Slot(), new Slot()};
    private final boolean es;
    private final boolean mapped;
    private Slot held;
    private FrameMailbox owner;
    private int first, pending, width, height;

    static PboReadback create(Renderer renderer, boolean mapped) {
        if (!(renderer instanceof GLRenderer)) return null;
        if (renderer.getCaps().contains(Caps.OpenGLES30)) return new PboReadback(true, mapped);
        if (renderer.getCaps().contains(Caps.OpenGL32)) return new PboReadback(false, mapped);
        return null;
    }

    private PboReadback(boolean es, boolean mapped) {
        this.es = es;
        this.mapped = mapped;
    }

    boolean pump(Renderer renderer, FrameBuffer out, FrameMailbox mailbox) {
        if (mailbox.ready()) return false;
        int w = out.getWidth(), h = out.getHeight();
        if (owner != mailbox || w != width || h != height) {
            close();
            owner = mailbox;
            width = w;
            height = h;
            mailbox.request();
        }
        // A pending demand must drain even when no new frames are requested.
        boolean submit = pending < slots.length && mailbox.reserve(w, h);
        if (!submit && pending == 0 && held == null) return false;
        int original = get(GL_PIXEL_PACK_BUFFER_BINDING);
        try {
            if (held != null) {
                owner.revoke();
                bind(held.id);
                held = null;
                unmap();
            }
            int completed = 0;
            while (completed < pending && signalled(slots[(first + completed) % slots.length])) {
                completed++;
            }
            if (completed > 0) {
                for (int i = 0; i < completed; i++) {
                    Slot slot = slots[first];
                    deleteFence(slot);
                    if (i == completed - 1) deliver(slot, mailbox);
                    first = (first + 1) % slots.length;
                    pending--;
                }
            }
            if (submit) {
                renderer.setFrameBuffer(out);
                submit(slots[(first + pending) % slots.length], mailbox.byteCount());
                pending++;
            }
            return completed > 0;
        } finally {
            bind(original);
        }
    }

    private void submit(Slot slot, int bytes) {
        if (slot.id == 0) {
            slot.id = es ? GLES30.glGenBuffers() : glGenBuffers();
            if (slot.id == 0) throw new Failure("PBO allocation failed");
            bind(slot.id);
            if (es) GLES30.glBufferData(GL_PIXEL_PACK_BUFFER, bytes, GL_STREAM_READ);
            else glBufferData(GL_PIXEL_PACK_BUFFER, bytes, GL_STREAM_READ);
            check("allocate");
        } else {
            bind(slot.id);
        }
        int alignment = get(GL_PACK_ALIGNMENT);
        int rowLength = get(GL_PACK_ROW_LENGTH);
        int rows = get(GL_PACK_SKIP_ROWS);
        int pixels = get(GL_PACK_SKIP_PIXELS);
        boolean resetPack = alignment != 4 || rowLength != 0 || rows != 0 || pixels != 0;
        try {
            if (resetPack) pack(4, 0, 0, 0);
            if (es) {
                GLES30.glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
                slot.fence = GLES30.glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
                GLES30.glFlush();
            } else {
                glReadPixels(0, 0, width, height, GL_RGBA, GL_UNSIGNED_BYTE, 0L);
                slot.fence = glFenceSync(GL_SYNC_GPU_COMMANDS_COMPLETE, 0);
                glFlush();
            }
            check("read");
            if (slot.fence == 0) throw new Failure("Missing readback fence");
        } finally {
            if (resetPack) pack(alignment, rowLength, rows, pixels);
        }
    }

    private boolean signalled(Slot slot) {
        int status = es ? GLES30.glClientWaitSync(slot.fence, 0, 0L)
                        : glClientWaitSync(slot.fence, 0, 0L);
        if (status == GL_WAIT_FAILED) throw new Failure("Fence polling failed");
        return status == GL_ALREADY_SIGNALED || status == GL_CONDITION_SATISFIED;
    }

    private void deliver(Slot slot, FrameMailbox mailbox) {
        bind(slot.id);
        int bytes = mailbox.byteCount();
        slot.mapping = es
                ? GLES30.glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, bytes, GL_MAP_READ_BIT, slot.mapping)
                : glMapBufferRange(GL_PIXEL_PACK_BUFFER, 0, bytes, GL_MAP_READ_BIT, slot.mapping);
        if (slot.mapping == null) throw new Failure("Could not map PBO");
        if (mapped) {
            held = slot;
            mailbox.borrow(slot.mapping);
            return;
        }
        try {
            mailbox.destination().put(0, slot.mapping, 0, bytes);
        } finally {
            unmap();
        }
    }

    private void unmap() {
        boolean valid = es ? GLES30.glUnmapBuffer(GL_PIXEL_PACK_BUFFER) : glUnmapBuffer(GL_PIXEL_PACK_BUFFER);
        if (!valid) throw new Failure("Invalid PBO contents");
    }

    private void check(String operation) {
        int error = es ? GLES30.glGetError() : glGetError();
        if (error != GL_NO_ERROR) throw new Failure(operation + " produced GL error " + error);
    }

    private void pack(int alignment, int length, int rows, int pixels) {
        store(GL_PACK_ALIGNMENT, alignment);
        store(GL_PACK_ROW_LENGTH, length);
        store(GL_PACK_SKIP_ROWS, rows);
        store(GL_PACK_SKIP_PIXELS, pixels);
    }

    private void store(int key, int value) {
        if (es) GLES30.glPixelStorei(key, value);
        else glPixelStorei(key, value);
    }

    private int get(int key) {
        return es ? GLES30.glGetInteger(key) : GL32C.glGetInteger(key);
    }

    private void bind(int id) {
        if (es) GLES30.glBindBuffer(GL_PIXEL_PACK_BUFFER, id);
        else glBindBuffer(GL_PIXEL_PACK_BUFFER, id);
    }

    private void deleteFence(Slot slot) {
        if (es) GLES30.glDeleteSync(slot.fence);
        else glDeleteSync(slot.fence);
        slot.fence = 0;
    }

    @Override
    public void close() {
        if (owner == null) return;
        if (held != null) {
            // Deleting a mapped GL buffer implicitly unmaps it. Revoke access
            // first, even if FX never schedules another pulse.
            owner.revoke();
            held = null;
        }
        owner = null;
        for (Slot slot : slots) {
            if (slot.fence != 0) deleteFence(slot);
            if (slot.id != 0) {
                if (es) GLES30.glDeleteBuffers(slot.id);
                else glDeleteBuffers(slot.id);
                slot.id = 0;
                slot.mapping = null;
            }
        }
        first = pending = 0;
    }
}
