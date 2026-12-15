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
    // Layout is published with the pixels by the volatile ready flag, once per resize.
    private record Layout(int width, int height, int bytes) {}
    private Layout layout = new Layout(0, 0, 0);
    private final Schedule schedule = new Schedule();

    /** Render-thread state. FX never reads or changes the capture clock. */
    private static final class Schedule {
        private long interval;
        private long deadline;
        private boolean pacing;

        void setInterval(long nanos) {
            if (nanos != interval) {
                interval = nanos;
                pacing = false;
            }
        }

        boolean early(long now) {
            return pacing && now - deadline < 0;
        }

        void submitted(long now, boolean resize) {
            if (interval == 0) return;
            // Preserve cadence across tick jitter. Drop missed periods after a stall.
            if (!pacing || resize || now - deadline >= interval) deadline = now;
            deadline += interval;
            pacing = true;
        }
    }

    FrameMailbox(boolean onDemand) {
        this.onDemand = onDemand;
    }

    void request() {
        requested.set(true);
    }

    void setInterval(long nanos) {
        schedule.setInterval(nanos);
    }

    // Render thread only. A resize is itself a request.
    ByteBuffer begin(int w, int h) {
        return reserve(w, h) ? destination() : null;
    }

    // PBO submissions need the size and request, but no CPU allocation.
    boolean reserve(int w, int h) {
        return reserveAt(w, h, schedule.interval == 0 ? 0 : System.nanoTime());
    }

    boolean reserveAt(int w, int h, long now) {
        if (ready) return false;
        if (w <= 0 || h <= 0) throw new IllegalArgumentException("Empty framebuffer");
        boolean resize = w != layout.width || h != layout.height;
        // Pace new submissions only. Never consume an on-demand request early.
        if (!resize && schedule.early(now)) return false;
        if (onDemand && !requested.getAndSet(false) && !resize) return false;
        if (resize) {
            layout = new Layout(w, h, Math.multiplyExact(Math.multiplyExact(w, h), 4));
            pixels = null;
        }
        schedule.submitted(now, resize);
        return true;
    }

    int byteCount() {
        return layout.bytes;
    }

    // The PBO path reserves on submission and writes only after its fence signals.
    ByteBuffer destination() {
        if (pixels == null) pixels = ByteBuffer.allocateDirect(layout.bytes);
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
        return layout.width;
    }

    int height() {
        return layout.height;
    }

    synchronized boolean copyTo(IntBuffer destination) {
        if (pixels == null) return false; // Detach revoked the mapping before this pulse.
        // Absolute big-endian reads give RRGGBBAA on every CPU. Rotate to
        // AARRGGBB, invert the OpenGL row order, and premultiply in one pass.
        int width = layout.width;
        int height = layout.height;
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
