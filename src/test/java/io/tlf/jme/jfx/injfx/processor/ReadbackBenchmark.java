package io.tlf.jme.jfx.injfx.processor;

import com.jme3.app.SimpleApplication;
import com.jme3.app.state.AppState;
import com.jme3.math.ColorRGBA;
import com.jme3.system.AppSettings;
import com.jme3.system.JmeContext;
import com.jme3.texture.FrameBuffer;
import com.jme3.texture.Image;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.LockSupport;

/**
 * Isolate GL readback and staging from FX. Encode a sequence number into the
 * clear color to detect stale completions, skipped submissions and pipeline age.
 */
public final class ReadbackBenchmark extends SimpleApplication {
    private static final int WARMUP = 20;
    private static final int SAMPLES = 100;
    private final CompletableFuture<Void> finished = new CompletableFuture<>();

    private ReadbackBenchmark() {
        super(new AppState[0]);
    }

    public static void main(String[] args) throws Exception {
        var app = new ReadbackBenchmark();
        AppSettings settings = new AppSettings(true);
        if (Boolean.getBoolean("desktopGL")) settings.setRenderer(AppSettings.LWJGL_OPENGL32);
        settings.setUseInput(false);
        settings.setAudioRenderer(null);
        settings.setGammaCorrection(false);
        settings.setResolution(128, 128);
        app.setSettings(settings);
        app.setShowSettings(false);
        app.setPauseOnLostFocus(false);
        app.start(JmeContext.Type.OffscreenSurface);
        try {
            app.finished.get(90, TimeUnit.SECONDS);
        } finally {
            app.stop(true);
        }
    }

    @Override
    public void simpleInitApp() {
        try {
            for (int width : new int[]{1920, 3840}) {
                var output = new FrameBuffer(width, width * 9 / 16, 1);
                output.addColorTarget(FrameBuffer.FrameBufferTarget.newTarget(Image.Format.RGBA8));
                renderer.setFrameBuffer(output);
                measure(output, null, "sync");
                for (boolean mapped : new boolean[]{false, true}) {
                    try (var ring = PboReadback.create(renderer, mapped)) {
                        if (ring == null) throw new IllegalStateException("PBO backend unavailable");
                        measure(output, ring, mapped ? "mapped" : "staged");
                    }
                }
                renderer.setFrameBuffer(null);
                output.dispose();
            }
            finished.complete(null);
        } catch (Throwable failure) {
            finished.completeExceptionally(failure);
        }
    }

    private void measure(FrameBuffer output, PboReadback ring, String mode) {
        FrameMailbox mailbox = new FrameMailbox(false);
        int age = 0, delivered = 0, last = 0;
        long[] times = new long[SAMPLES];
        long[] converted = new long[SAMPLES];
        var pixels = ByteBuffer.allocateDirect(output.getWidth() * output.getHeight() * 4)
                .order(ByteOrder.nativeOrder()).asIntBuffer();
        ColorRGBA color = new ColorRGBA(0, 0, 0, 1);
        // Model a 60 Hz producer. An uncapped empty scene can exhaust all
        // 100 iterations before even the first asynchronous transfer signals.
        long next = System.nanoTime();
        for (int n = 1; n <= WARMUP + SAMPLES; n++) {
            long delay;
            while ((delay = next - System.nanoTime()) > 0) LockSupport.parkNanos(delay);
            next = System.nanoTime() + 1_000_000_000L / 60;
            color.r = n / 255f;
            renderer.setBackgroundColor(color);
            renderer.clearBuffers(true, false, false);
            long start = System.nanoTime();
            boolean complete;
            if (ring == null) {
                var dest = mailbox.begin(output.getWidth(), output.getHeight());
                renderer.readFrameBufferWithFormat(output, dest, Image.Format.RGBA8);
                complete = true;
            } else {
                complete = ring.pump(renderer, output, mailbox);
            }
            long elapsed = System.nanoTime() - start;
            if (n > WARMUP) times[n - WARMUP - 1] = elapsed;
            if (complete) {
                mailbox.publish();
                mailbox.copyTo(pixels);
                mailbox.release();
                long total = System.nanoTime() - start;
                int id = (pixels.get(0) >>> 16) & 255;
                int expected = 0xff000000 | id << 16;
                if (pixels.get(0) != expected || pixels.get(pixels.capacity() - 1) != expected) {
                    throw new AssertionError("Corrupt frame " + id);
                }
                if (id <= last || id > n || (ring == null && id != n)) {
                    throw new AssertionError("Unexpected sequence " + id + " after " + last + " at " + n);
                }
                last = id;
                if (n > WARMUP) {
                    converted[delivered] = total;
                    age += n - id;
                    delivered++;
                }
            }
        }
        if (delivered == 0) throw new AssertionError("No completed frames");
        Arrays.sort(times);
        Arrays.sort(converted, 0, delivered);
        System.out.printf("%dx%d %s p50 %.3f ms p95 %.3f ms with conversion %.3f/%.3f ms "
                        + "delivered %d/%d mean age %.2f renders%n",
                output.getWidth(), output.getHeight(), mode, times[49] / 1e6, times[94] / 1e6,
                converted[(delivered - 1) / 2] / 1e6, converted[(95 * delivered - 1) / 100] / 1e6,
                delivered, SAMPLES, (double) age / delivered);
    }

    @Override
    public void handleError(String message, Throwable error) {
        finished.completeExceptionally(new IllegalStateException(message, error));
    }
}
