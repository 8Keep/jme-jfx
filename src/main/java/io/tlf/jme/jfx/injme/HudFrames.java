package io.tlf.jme.jfx.injme;

import com.jme3.texture.Image;
import com.jme3.texture.image.ColorSpace;
import com.sun.javafx.embed.EmbeddedSceneInterface;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;

/**
 * One set per surface size. Prism writes into a spare while jME holds the
 * displayed buffer. The middle slot can be replaced before the next upload.
 * Only references change hands under the monitor, never a pixel copy or a
 * call into Quantum (which takes its own render lock).
 */
final class HudFrames {
    private static final class Slot {
        final ByteBuffer bytes;
        final IntBuffer ints;

        Slot(int size) {
            bytes = ByteBuffer.allocateDirect(size).order(ByteOrder.nativeOrder());
            ints = bytes.asIntBuffer();
        }
    }

    final Image image;
    private Slot front;
    private Slot middle;
    private Slot back;
    private volatile boolean pending;

    HudFrames(Image.Format format, int width, int height) {
        int size = Math.multiplyExact(Math.multiplyExact(width, height), 4);
        front = new Slot(size);
        middle = new Slot(size);
        back = new Slot(size);
        image = new Image(format, width, height, front.bytes, ColorSpace.sRGB);
    }

    // Called by the embedded scene's repaint notification on the Prism thread.
    void capture(EmbeddedSceneInterface scene) {
        Slot writing;
        synchronized (this) {
            // A repaint can re-enter capture. Only one writer may own the back slot.
            writing = back;
            if (writing == null) return;
            back = null;
        }
        boolean complete = false;
        try {
            complete = scene.getPixels(writing.ints.clear(), image.getWidth(), image.getHeight());
        } finally {
            synchronized (this) {
                if (complete) {
                    writing.bytes.clear();
                    back = middle;
                    middle = writing;
                    pending = true;
                } else {
                    back = writing;
                }
            }
        }
    }

    boolean pending() {
        return pending;
    }

    // jME render thread only. setData marks the texture for upload.
    synchronized void present() {
        if (!pending) return;
        image.setData(0, middle.bytes);
        Slot previous = front;
        front = middle;
        middle = previous;
        pending = false;
    }

    synchronized boolean covered(int x, int y) {
        if (x < 0 || y < 0 || x >= image.getWidth() || y >= image.getHeight()) return false;
        int alpha = image.getFormat() == Image.Format.ARGB8 ? 0 : 3;
        return front.bytes.get(4 * (y * image.getWidth() + x) + alpha) != 0;
    }
}
