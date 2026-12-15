package io.tlf.jme.jfx.injfx.transfer.impl;

import com.jme3.renderer.RenderManager;
import com.jme3.renderer.Renderer;
import com.jme3.texture.FrameBuffer;
import com.jme3.texture.Image;
import com.jme3.util.BufferUtils;
import io.tlf.jme.jfx.injfx.transfer.FrameTransfer;
import io.tlf.jme.jfx.util.JfxPlatform;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.PixelWriter;

import java.nio.ByteBuffer;
import java.util.Arrays;

import static io.tlf.jme.jfx.injfx.processor.FrameTransferSceneProcessor.TransferMode;

/**
 * The base implementation of a frame transfer.
 *
 * @param <T> the destination's type.
 * @author JavaSaBr
 */
public abstract class AbstractFrameTransfer<T> implements FrameTransfer {

    private final Object captureLock = new Object();
    private volatile boolean disposed;

    /**
     * The Frame buffer.
     */
    protected final FrameBuffer frameBuffer;

    /**
     * The Pixel writer.
     */
    protected final PixelWriter pixelWriter;

    /**
     * The Frame byte buffer.
     */
    protected final ByteBuffer frameByteBuffer;

    /**
     * The transfer mode.
     */
    protected final TransferMode transferMode;

    /**
     * The byte buffer.
     */
    protected final byte[] byteBuffer;

    /**
     * The image byte buffer.
     */
    protected final byte[] imageByteBuffer;

    /**
     * The prev image byte buffer.
     */
    protected final byte[] prevImageByteBuffer;

    /**
     * How many frames need to write else.
     */
    protected int frameCount;

    /**
     * The width.
     */
    private final int width;

    /**
     * The height.
     */
    private final int height;

    public AbstractFrameTransfer(T destination, int width, int height, TransferMode transferMode) {
        this(destination, transferMode, null, width, height);
    }

    public AbstractFrameTransfer(
            T destination,
            TransferMode transferMode,
            FrameBuffer frameBuffer,
            int width,
            int height
    ) {
        this.transferMode = transferMode;
        this.width = frameBuffer != null ? frameBuffer.getWidth() : width;
        this.height = frameBuffer != null ? frameBuffer.getHeight() : height;
        this.frameCount = 0;

        if (frameBuffer != null) {
            this.frameBuffer = frameBuffer;
        } else {
            this.frameBuffer = new FrameBuffer(width, height, 1);
            this.frameBuffer.setDepthTarget(FrameBuffer.FrameBufferTarget.newTarget(Image.Format.Depth));
            this.frameBuffer.addColorTarget(FrameBuffer.FrameBufferTarget.newTarget(Image.Format.RGBA8));
            this.frameBuffer.setSrgb(true);
        }

        int size = Math.multiplyExact(Math.multiplyExact(this.width, this.height), 4);
        frameByteBuffer = BufferUtils.createByteBuffer(size);
        byteBuffer = new byte[size];
        prevImageByteBuffer = new byte[size];
        imageByteBuffer = new byte[size];
        pixelWriter = getPixelWriter(destination, this.frameBuffer, this.width, this.height);
    }

    @Override
    public void initFor(Renderer renderer, boolean main) {
        if (main) {
            renderer.setMainFrameBufferOverride(frameBuffer);
        }
    }

    /**
     * Get the pixel writer.
     *
     * @param destination the destination.
     * @param frameBuffer the frame buffer.
     * @param width       the width.
     * @param height      the height.
     * @return the pixel writer.
     */
    protected abstract PixelWriter getPixelWriter(T destination, FrameBuffer frameBuffer, int width, int height);

    @Override
    public int getWidth() {
        return width;
    }

    @Override
    public int getHeight() {
        return height;
    }

    @Override
    public void copyFrameBufferToImage(RenderManager renderManager) {

        // Hold the direct buffer until its last byte has reached the heap. Disposal
        // must not free it between GL readback and the CPU copy.
        synchronized (captureLock) {
            if (disposed) return;
            frameByteBuffer.clear();
            renderManager.getRenderer().readFrameBufferWithFormat(frameBuffer, frameByteBuffer, Image.Format.RGBA8);
            synchronized (byteBuffer) {
                frameByteBuffer.get(0, byteBuffer);
                if (transferMode == TransferMode.ON_CHANGES) {
                    byte[] previous = getPrevImageByteBuffer();
                    if (!Arrays.equals(previous, byteBuffer)) {
                        frameCount = 2;
                        System.arraycopy(byteBuffer, 0, previous, 0, byteBuffer.length);
                    }
                    if (frameCount == 0) return;
                    frameCount--;
                }
            }
        }
        JfxPlatform.runInFxThread(this::writeFrame);
    }

    /** FX owns the converted pixels. Pending callbacks can outlive the GL context. */
    protected void writeFrame() {
        if (disposed) return;
        var pixels = getImageByteBuffer();
        synchronized (byteBuffer) {
            System.arraycopy(byteBuffer, 0, pixels, 0, byteBuffer.length);
        }
        for (int i = 0; i < pixels.length; i += 4) {
            byte red = pixels[i];
            pixels[i] = pixels[i + 2];
            pixels[i + 2] = red;
        }
        pixelWriter.setPixels(0, 0, width, height, PixelFormat.getByteBgraInstance(), pixels, 0, width * 4);
    }

    /**
     * Get the image byte buffer.
     *
     * @return the image byte buffer.
     */
    protected byte[] getImageByteBuffer() {
        return imageByteBuffer;
    }

    /**
     * Get the prev image byte buffer.
     *
     * @return the prev image byte buffer.
     */
    protected byte[] getPrevImageByteBuffer() {
        return prevImageByteBuffer;
    }

    @Override
    public void dispose() {
        synchronized (captureLock) {
            if (disposed) return;
            disposed = true;
            disposeImpl();
        }
    }

    /**
     * Dispose.
     */
    protected void disposeImpl() {
        frameBuffer.dispose();
        BufferUtils.destroyDirectBuffer(frameByteBuffer);
    }
}
