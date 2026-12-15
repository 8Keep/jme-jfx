package io.tlf.jme.jfx.injme;

import com.jme3.texture.Image;
import com.sun.javafx.embed.EmbeddedSceneInterface;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Proxy;
import java.nio.IntBuffer;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;

class HudFramesTest {
    @Test
    void nestedCaptureCannotPublishAPartialFrameOrStealTheWritersSlot() {
        var frames = new HudFrames(Image.Format.BGRA8, 1, 1);
        frames.capture(source(pixels -> {
            assertFalse(Thread.holdsLock(frames));
            pixels.put(0x11223344);
            frames.capture(source(nested -> {
                nested.put(0x55667788);
                return true;
            }));
            assertFalse(frames.pending());
            return true;
        }));
        frames.present();
        assertEquals(0x11223344, frames.image.getData(0).getInt(0));
    }

    @Test
    void captureReleasesItsSlotWhenThePainterThrows() {
        var frames = new HudFrames(Image.Format.BGRA8, 1, 1);
        assertThrows(IllegalStateException.class, () -> frames.capture(source(pixels -> {
            throw new IllegalStateException("Surface lost");
        })));
        assertFalse(frames.pending());
        frames.capture(source(pixels -> {
            pixels.put(-1);
            return true;
        }));
        frames.present();
        assertTrue(frames.covered(0, 0));
    }

    private static EmbeddedSceneInterface source(Predicate<IntBuffer> writer) {
        return (EmbeddedSceneInterface) Proxy.newProxyInstance(HudFramesTest.class.getClassLoader(),
                new Class<?>[]{EmbeddedSceneInterface.class}, (proxy, method, args) -> {
                    assertEquals("getPixels", method.getName());
                    return writer.test((IntBuffer) args[0]);
                });
    }

    @Test
    void publishesOnlyLatestSuccessfulPaintAndPreservesFront() {
        var frames = new HudFrames(Image.Format.BGRA8, 2, 1);
        var initial = frames.image.getData(0);
        for (int i = 1; i <= 100; i++) {
            int color = i;
            frames.capture(source(pixels -> {
                assertTrue(pixels.isDirect());
                assertEquals(0, pixels.position());
                pixels.put(color).put(-1);
                return true;
            }));
            assertSame(initial, frames.image.getData(0));
            assertEquals(0, initial.getInt(0));
        }
        frames.capture(source(pixels -> {
            pixels.put(-1);
            return false;
        }));
        assertTrue(frames.pending());
        frames.present();
        assertFalse(frames.pending());
        assertEquals(100, frames.image.getData(0).getInt(0));
        frames.image.clearUpdateNeeded();
        frames.present();
        assertFalse(frames.image.isUpdateNeeded());
    }

    @Test
    void hitTestingUsesFormatAndDoesNotModifyUploadBounds() {
        for (var format : new Image.Format[]{Image.Format.BGRA8, Image.Format.ARGB8}) {
            var frames = new HudFrames(format, 1, 1);
            var data = frames.image.getData(0);
            assertFalse(frames.covered(0, 0));
            data.put(format == Image.Format.BGRA8 ? 3 : 0, (byte) 128);
            assertTrue(frames.covered(0, 0));
            assertFalse(frames.covered(1, 0));
            assertEquals(4, data.limit());
            assertEquals(0, data.position());
        }
    }
}
