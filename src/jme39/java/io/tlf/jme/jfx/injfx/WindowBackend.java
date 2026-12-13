package io.tlf.jme.jfx.injfx;

import com.jme3.input.lwjgl.GlfwKeyMap;
import com.jme3.opencl.Context;
import com.jme3.system.JmeContext;
import org.lwjgl.glfw.GLFW;

import java.nio.IntBuffer;

public interface WindowBackend extends JmeContext {
    @Override
    default Context getOpenCLContext() {
        return null;
    }

    static String keyName(int key) {
        return GLFW.glfwGetKeyName(GlfwKeyMap.fromJmeKeyCode(key), 0);
    }

    static void size(long window, IntBuffer width, IntBuffer height) {
        GLFW.glfwGetWindowSize(window, width, height);
    }

    static void show(long window) {
        GLFW.glfwShowWindow(window);
    }
}
