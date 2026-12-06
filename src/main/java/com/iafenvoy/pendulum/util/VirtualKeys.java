package com.iafenvoy.pendulum.util;

import org.lwjgl.glfw.GLFW;

import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Keys that Pendulum is holding down on the agent's behalf.
 * <p>
 * Minecraft asks the real keyboard whether a key is down ({@code InputConstants.isKeyDown},
 * which calls {@code glfwGetKey}) for Shift/Ctrl/Alt checks such as {@code Screen.hasShiftDown()},
 * Forge key modifiers (Ctrl+K style keybinds) and F3 combos. Injected key events never reach
 * that state, so {@code InputConstantsMixin} also answers "down" for the keys in this set.
 * Nothing here touches the operating system: the user's real keyboard is unaffected.
 */
public final class VirtualKeys {
    private static final Set<Integer> HELD = ConcurrentHashMap.newKeySet();

    private VirtualKeys() {
    }

    /** Records a press (action 1) or release (action 0) of an injected key. Repeat (2) changes nothing. */
    public static void update(int glfwKey, int action) {
        if (glfwKey <= 0) return;
        if (action == GLFW.GLFW_PRESS) HELD.add(glfwKey);
        else if (action == GLFW.GLFW_RELEASE) HELD.remove(glfwKey);
    }

    public static boolean isHeld(int glfwKey) {
        return HELD.contains(glfwKey);
    }

    public static boolean isEmpty() {
        return HELD.isEmpty();
    }

    /** GLFW modifier bits (Shift 1, Ctrl 2, Alt 4, Super 8) for the held modifier keys. */
    public static int modifiers() {
        int mods = 0;
        if (isHeld(GLFW.GLFW_KEY_LEFT_SHIFT) || isHeld(GLFW.GLFW_KEY_RIGHT_SHIFT)) mods |= GLFW.GLFW_MOD_SHIFT;
        if (isHeld(GLFW.GLFW_KEY_LEFT_CONTROL) || isHeld(GLFW.GLFW_KEY_RIGHT_CONTROL)) mods |= GLFW.GLFW_MOD_CONTROL;
        if (isHeld(GLFW.GLFW_KEY_LEFT_ALT) || isHeld(GLFW.GLFW_KEY_RIGHT_ALT)) mods |= GLFW.GLFW_MOD_ALT;
        if (isHeld(GLFW.GLFW_KEY_LEFT_SUPER) || isHeld(GLFW.GLFW_KEY_RIGHT_SUPER)) mods |= GLFW.GLFW_MOD_SUPER;
        return mods;
    }

    /** Held GLFW key codes, sorted, for tool output. */
    public static Set<Integer> held() {
        return new TreeSet<>(HELD);
    }
}
