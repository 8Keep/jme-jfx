package io.tlf.jme.jfx.injfx.processor;

import com.jme3.renderer.RenderManager;
import com.jme3.system.NullRenderer;
import io.tlf.jme.jfx.injfx.transfer.impl.ImageFrameTransfer;
import javafx.application.Platform;
import javafx.geometry.Rectangle2D;
import javafx.scene.image.ImageView;
import javafx.scene.image.PixelBuffer;
import javafx.scene.image.PixelFormat;
import javafx.scene.image.WritableImage;
import javafx.util.Callback;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;

/**
 * Isolates CPU transfer costs with prefilled direct buffers. Both paths run
 * synchronously on FX, without scheduling, GPU readback, upload or presentation.
 */
public final class TransferBenchmark {
    private static final int SAMPLES = 100;

    private static final class Legacy extends ImageFrameTransfer {
        Legacy(int width, int height) {
            super(new ImageView(), FrameTransferSceneProcessor.TransferMode.ALWAYS, width, height);
            fill(frameByteBuffer);
        }
    }

    public static void main(String[] args) throws Exception {
        var completed = new CompletableFuture<Void>();
        Platform.startup(() -> {
            try {
                measure(1920, 1080);
                measure(3840, 2160);
                completed.complete(null);
            } catch (Throwable e) {
                completed.completeExceptionally(e);
            }
        });
        try {
            completed.get();
        } finally {
            Platform.exit();
        }
    }

    private static void fill(ByteBuffer data) {
        for (int i = 0; i < data.capacity(); i += 4) {
            data.put(i, (byte) (i >>> 8));
            data.put(i + 1, (byte) (i >>> 16));
            data.put(i + 2, (byte) i);
            data.put(i + 3, (byte) 255);
        }
    }

    private static void measure(int w, int h) {
        Legacy legacy = new Legacy(w, h);
        RenderManager manager = new RenderManager(new NullRenderer());
        FrameMailbox mailbox = new FrameMailbox(false);
        fill(mailbox.begin(w, h));
        IntBuffer pixels = ByteBuffer.allocateDirect(w * h * 4).order(ByteOrder.nativeOrder()).asIntBuffer();
        PixelBuffer<IntBuffer> buffer = new PixelBuffer<>(w, h, pixels, PixelFormat.getIntArgbPreInstance());
        WritableImage image = new WritableImage(buffer);
        Callback<PixelBuffer<IntBuffer>, Rectangle2D> update = b -> {
            mailbox.copyTo(b.getBuffer());
            return null;
        };
        Runnable baseline = () -> legacy.copyFrameBufferToImage(manager);
        Runnable modern = () -> {
            mailbox.begin(w, h);
            mailbox.publish();
            buffer.updateBuffer(update);
            mailbox.release();
        };
        long[] oldTimes = new long[SAMPLES];
        long[] newTimes = new long[SAMPLES];
        for (int i = -30; i < SAMPLES; i++) {
            // Alternate order to avoid always warming the same path first.
            boolean oldFirst = (i & 1) == 0;
            long start = System.nanoTime();
            (oldFirst ? baseline : modern).run();
            long middle = System.nanoTime();
            (oldFirst ? modern : baseline).run();
            long end = System.nanoTime();
            if (i >= 0) {
                oldTimes[i] = oldFirst ? middle - start : end - middle;
                newTimes[i] = oldFirst ? end - middle : middle - start;
            }
        }
        if (image.getPixelReader().getArgb(0, h - 1) != 0xff000000) throw new AssertionError();
        System.out.println(w + "x" + h + " opaque CPU transfer, " + SAMPLES + " samples");
        report("ImageFrameTransfer", oldTimes);
        report("PixelBuffer", newTimes);
        legacy.dispose();
    }

    private static void report(String name, long[] times) {
        Arrays.sort(times);
        System.out.printf("%-20s p50 %.3f ms  p95 %.3f ms%n", name,
                times[SAMPLES / 2] / 1e6, times[SAMPLES * 95 / 100 - 1] / 1e6);
    }
}
