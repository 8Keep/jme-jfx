package io.tlf.jme.jfx.injfx.processor;

import java.nio.ByteBuffer;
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

    FrameMailbox(boolean onDemand) {
        this.onDemand = onDemand;
    }

    void request() {
        requested.set(true);
    }

    // Render thread only. A resize is itself a request.
    ByteBuffer begin(int w, int h) {
        if (ready) return null;
        if (w <= 0 || h <= 0) throw new IllegalArgumentException("Empty framebuffer");
        boolean resize = w != width || h != height;
        if (onDemand && !requested.getAndSet(false) && !resize) return null;
        if (resize) {
            pixels = ByteBuffer.allocateDirect(Math.multiplyExact(Math.multiplyExact(w, h), 4));
            width = w;
            height = h;
        }
        return destination();
    }

    // The PBO path reserves on submission and writes only after its fence signals.
    ByteBuffer destination() {
        return pixels.clear();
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

    void copyTo(IntBuffer destination) {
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
    }

    void release() {
        ready = false;
    }
}
