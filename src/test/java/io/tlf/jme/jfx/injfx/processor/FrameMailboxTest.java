package io.tlf.jme.jfx.injfx.processor;

import org.junit.jupiter.api.Test;

import java.nio.IntBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class FrameMailboxTest {
    @Test
    void flipsRowsAndPremultipliesStraightRgba() {
        FrameMailbox mailbox = new FrameMailbox(false);
        mailbox.begin(2, 2).putInt(0xff0000ff).putInt(0x00ff00ff)
                .putInt(0xff80fe80).putInt(0xffffff00);
        mailbox.publish();
        IntBuffer pixels = IntBuffer.allocate(4);
        mailbox.copyTo(pixels);
        assertArrayEquals(new int[]{0x8080407f, 0, 0xffff0000, 0xff00ff00}, pixels.array());
    }

    @Test
    void requestDuringReadbackSurvivesBackpressureAndCoalesces() {
        FrameMailbox mailbox = new FrameMailbox(true);
        var first = mailbox.begin(1, 1);
        assertTrue(first.isDirect());
        mailbox.request();
        mailbox.publish();
        assertNull(mailbox.begin(1, 1));
        mailbox.request();
        mailbox.release();
        assertSame(first, mailbox.begin(1, 1));
        mailbox.publish();
        mailbox.release();
        assertNull(mailbox.begin(1, 1));
        assertEquals(8, mailbox.begin(2, 1).capacity());
    }

    @Test
    void busyConsumerProtectsPixelsEvenAcrossResize() {
        FrameMailbox mailbox = new FrameMailbox(false);
        mailbox.begin(1, 1).putInt(0x123456ff);
        mailbox.publish();
        assertNull(mailbox.begin(2, 3));
        assertEquals(1, mailbox.width());
        IntBuffer pixel = IntBuffer.allocate(1);
        mailbox.copyTo(pixel);
        assertEquals(0xff123456, pixel.get(0));
        mailbox.release();
        assertEquals(24, mailbox.begin(2, 3).capacity());
    }

    @Test
    void transfersWholeFramesAcrossThreads() throws Exception {
        FrameMailbox mailbox = new FrameMailbox(false);
        int count = 5000;
        var producer = CompletableFuture.runAsync(() -> {
            for (int i = 1; i <= count; i++) {
                var data = mailbox.begin(64, 1);
                while (data == null) {
                    Thread.onSpinWait();
                    data = mailbox.begin(64, 1);
                }
                for (int j = 0; j < 64; j++) data.putInt((i << 8) | 255);
                mailbox.publish();
            }
        });
        var consumer = CompletableFuture.runAsync(() -> {
            IntBuffer pixels = IntBuffer.allocate(64);
            for (int i = 1; i <= count; i++) {
                while (!mailbox.ready()) Thread.onSpinWait();
                mailbox.copyTo(pixels);
                mailbox.release();
                for (int j = 0; j < 64; j++) assertEquals(0xff000000 | i, pixels.get(j));
            }
        });
        CompletableFuture.allOf(producer, consumer).get(10, TimeUnit.SECONDS);
    }
}
