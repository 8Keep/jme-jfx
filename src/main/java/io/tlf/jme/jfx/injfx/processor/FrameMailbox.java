package io.tlf.jme.jfx.injfx.processor;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Single producer (jME), single consumer (FX). The volatile handoff in both
 * directions keeps the producer out of the buffer for the entire FX update.
 * When the display falls behind, skip readback instead of queuing stale frames.
 */
final class FrameMailbox {
    private final boolean onDemand;
    private final AtomicBoolean requested = new AtomicBoolean(true);
    private volatile boolean ready;
    private ByteBuffer pixels;
    private int width;
    private int height;
    private int bytes;
    private long interval;
    private long deadline;
    private boolean pacing;

    FrameMailbox(boolean onDemand) {
        this.onDemand = onDemand;
    }

    void request() {
        requested.set(true);
    }

    // Render thread only. Changing the rate starts a new schedule.
    void setInterval(long nanos) {
        if (nanos != interval) {
            interval = nanos;
            pacing = false;
        }
    }

    // Render thread only. A resize is itself a request.
    ByteBuffer begin(int w, int h) {
        return reserve(w, h) ? destination() : null;
    }

    // PBO submissions need the size and request, but no CPU allocation.
    boolean reserve(int w, int h) {
        return reserveAt(w, h, interval == 0 ? 0 : System.nanoTime());
    }

    boolean reserveAt(int w, int h, long now) {
        if (ready) return false;
        if (w <= 0 || h <= 0) throw new IllegalArgumentException("Empty framebuffer");
        boolean resize = w != width || h != height;
        // Pace new submissions only. Never consume an on-demand request early.
        if (pacing && !resize && now - deadline < 0) return false;
        if (onDemand && !requested.getAndSet(false) && !resize) return false;
        if (resize) {
            bytes = Math.multiplyExact(Math.multiplyExact(w, h), 4);
            pixels = null;
            width = w;
            height = h;
        }
        if (interval != 0) {
            // Preserve cadence across tick jitter. Drop missed periods after a stall.
            if (!pacing || resize || now - deadline >= interval) deadline = now;
            deadline += interval;
            pacing = true;
        }
        return true;
    }

    int byteCount() {
        return bytes;
    }

    // The PBO path reserves on submission and writes only after its fence signals.
    ByteBuffer destination() {
        if (pixels == null) pixels = ByteBuffer.allocateDirect(bytes);
        return pixels.clear();
    }

    void borrow(ByteBuffer mapped) {
        // LWJGL returns native-order views. Keep the scalar converter's
        // RRGGBBAA layout identical on both readback paths.
        pixels = mapped.order(ByteOrder.BIG_ENDIAN);
    }

    // A detach can race a pending FX pulse. Wait only for the actual memory
    // access, never for JavaFX callbacks, layout, or the next pulse.
    synchronized void revoke() {
        pixels = null;
    }

    void publish() {
        ready = true;
    }

    boolean ready() {
        return ready;
    }

    // FX thread only, between observing ready and releasing.
    int width() {
        return width;
    }

    int height() {
        return height;
    }

    synchronized boolean copyTo(IntBuffer destination) {
        if (pixels == null) return false; // Detach revoked the mapping before this pulse.
        // Absolute big-endian reads give RRGGBBAA on every CPU. Rotate to
        // AARRGGBB, invert the OpenGL row order, and premultiply in one pass.
        for (int y = 0; y < height; y++) {
            int from = (height - 1 - y) * width * 4;
            int to = y * width;
            for (int x = 0; x < width; x++) {
                int rgba = pixels.getInt(from + 4 * x);
                int alpha = rgba & 255;
                int argb = Integer.rotateRight(rgba, 8);
                if (alpha != 255) {
                    int r = ((rgba >>> 24) * alpha + 127) / 255;
                    int g = (((rgba >>> 16) & 255) * alpha + 127) / 255;
                    int b = (((rgba >>> 8) & 255) * alpha + 127) / 255;
                    argb = alpha << 24 | r << 16 | g << 8 | b;
                }
                destination.put(to + x, argb);
            }
        }
        return true;
    }

    void release() {
        ready = false;
    }
}
