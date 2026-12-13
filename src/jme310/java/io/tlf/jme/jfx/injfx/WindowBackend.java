package io.tlf.jme.jfx.injfx;

import com.jme3.input.lwjgl.SdlKeyMap;
import com.jme3.system.JmeContext;
import org.lwjgl.sdl.SDLKeyboard;
import org.lwjgl.sdl.SDLVideo;

import java.nio.IntBuffer;

public interface WindowBackend extends JmeContext {
    static String keyName(int key) {
        int scanCode = SdlKeyMap.fromJmeKeyCode(key);
        return scanCode == 0 ? null : SDLKeyboard.SDL_GetScancodeName(scanCode);
    }

    static void size(long window, IntBuffer width, IntBuffer height) {
        if (!SDLVideo.SDL_GetWindowSize(window, width, height)) {
            throw new IllegalStateException("Could not query SDL window dimensions");
        }
    }

    static void show(long window) {
        SDLVideo.SDL_ShowWindow(window);
    }
}
