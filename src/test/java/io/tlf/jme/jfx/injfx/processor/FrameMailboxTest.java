package io.tlf.jme.jfx.injfx.processor;

import org.junit.jupiter.api.Test;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;

class FrameMailboxTest {
    @Test
    void mappedStorageCanBeReusedAsSoonAsRevocationReturns() throws Exception {
        var mailbox = new FrameMailbox(false);
        int width = 4096;
        var mapped = ByteBuffer.allocateDirect(width * 4);
        var barrier = new CyclicBarrier(2);
        var reader = CompletableFuture.runAsync(() -> {
            var dest = IntBuffer.allocate(width);
            try {
                for (int frame = 1; frame <= 100; frame++) {
                    barrier.await(5, TimeUnit.SECONDS);
                    if (mailbox.copyTo(dest)) {
                        for (int x = 0; x < width; x++) assertEquals(0xff000000 | frame, dest.get(x));
                    }
                    mailbox.release();
                    barrier.await(5, TimeUnit.SECONDS);
                }
            } catch (Exception e) {
                throw new AssertionError(e);
            }
        });
        for (int frame = 1; frame <= 100; frame++) {
            assertTrue(mailbox.reserve(width, 1));
            for (int x = 0; x < width; x++) mapped.putInt(4 * x, frame << 8 | 255);
            mailbox.borrow(mapped);
            mailbox.publish();
            barrier.await(5, TimeUnit.SECONDS);
            mailbox.revoke();
            for (int x = 0; x < width; x++) mapped.putInt(4 * x, 0);
            barrier.await(5, TimeUnit.SECONDS);
        }
        reader.get(10, TimeUnit.SECONDS);
    }

    @Test
    void pacesSubmissionsAcrossJitterWithoutCatchingUpAfterStalls() {
        FrameMailbox mailbox = new FrameMailbox(false);
        mailbox.setInterval(100);
        assertTrue(mailbox.reserveAt(1, 1, 0));
        assertFalse(mailbox.reserveAt(1, 1, 99));
        assertTrue(mailbox.reserveAt(1, 1, 105));
        assertTrue(mailbox.reserveAt(1, 1, 200));
        assertTrue(mailbox.reserveAt(1, 1, 850));
        assertFalse(mailbox.reserveAt(1, 1, 900));
        assertTrue(mailbox.reserveAt(1, 1, 950));
        mailbox.setInterval(0);
        assertTrue(mailbox.reserveAt(1, 1, 951));
    }

    @Test
    void preservesDemandAcrossRateLimitAndResizesImmediately() {
        FrameMailbox mailbox = new FrameMailbox(true);
        mailbox.setInterval(100);
        assertTrue(mailbox.reserveAt(1, 1, 0));
        mailbox.request();
        assertFalse(mailbox.reserveAt(1, 1, 90));
        assertTrue(mailbox.reserveAt(1, 1, 100));
        assertFalse(mailbox.reserveAt(1, 1, 200));
        assertTrue(mailbox.reserveAt(2, 1, 201));
        assertTrue(mailbox.reserveAt(1, 1, 202));
        assertFalse(mailbox.reserveAt(1, 1, 302));
    }

    @Test
    void borrowsNativeOrderPixelsUntilReleasedAndFallsBackToOwnedStorage() {
        FrameMailbox mailbox = new FrameMailbox(false);
        assertTrue(mailbox.reserve(1, 2));
        assertEquals(8, mailbox.byteCount());
        var mapped = ByteBuffer.allocateDirect(8);
        mapped.putInt(0, 0xff80fe80).putInt(4, 0x010203ff);
        mailbox.borrow(mapped.order(ByteOrder.nativeOrder()));
        mailbox.publish();
        assertFalse(mailbox.reserve(3, 4));
        var dest = IntBuffer.allocate(2);
        assertTrue(mailbox.copyTo(dest));
        assertArrayEquals(new int[]{0xff010203, 0x8080407f}, dest.array());
        mailbox.release();
        mailbox.revoke();
        assertNotSame(mapped, mailbox.begin(1, 2));
    }

    @Test
    void teardownCanRevokeAQueuedFrameWithoutWaitingForAPulse() {
        FrameMailbox mailbox = new FrameMailbox(true);
        assertTrue(mailbox.reserve(1, 1));
        var mapped = ByteBuffer.allocateDirect(4).putInt(0, 0xff0000ff);
        mailbox.borrow(mapped);
        mailbox.publish();
        mailbox.revoke();
        var dest = IntBuffer.wrap(new int[]{0xff123456});
        assertFalse(mailbox.copyTo(dest));
        assertEquals(0xff123456, dest.get(0));
        mailbox.release();
        assertNull(mailbox.begin(1, 1));
        mailbox.request();
        assertNotSame(mapped, mailbox.begin(1, 1));
    }

    @Test
    void cannotReserveAnOverflowingFrame() {
        FrameMailbox mailbox = new FrameMailbox(false);
        assertThrows(ArithmeticException.class, () -> mailbox.reserve(32768, 32768));
        assertThrows(IllegalArgumentException.class, () -> mailbox.reserve(0, 1));
    }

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
