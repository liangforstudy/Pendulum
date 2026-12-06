package com.iafenvoy.pendulum.util;

import net.minecraft.client.gui.components.AbstractSelectionList;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.ObjectSelectionList;
import net.minecraft.network.chat.Component;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

/**
 * Rows of Minecraft's scrolling lists (Language, Mods, Key Binds, world list...). Rows are
 * {@code AbstractSelectionList.Entry} objects, not widgets: they have no message, position or
 * size of their own. This reads their text, works out where each row is drawn, scrolls a row
 * into view and selects it. Protected members are found by name, Mojang name first, then SRG.
 */
public final class ListEntries {
    private ListEntries() {
    }

    /** The visible text of a row: its narration, else the text fields it holds. */
    public static String text(Object entry) {
        if (entry instanceof ObjectSelectionList.Entry<?> e) {
            try {
                String narration = e.getNarration().getString();
                if (!narration.isBlank()) return stripNarratorPrefix(narration);
            } catch (Exception ignored) {
            }
        }
        List<String> parts = new ArrayList<>();
        for (Class<?> c = entry.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(entry);
                    if (v instanceof Component comp) addPart(parts, comp.getString());
                    else if (v instanceof String s) addPart(parts, s);
                    else if (v != null && !(v instanceof AbstractWidget) && hasDisplayName(v)) addPart(parts, displayName(v));
                } catch (Exception ignored) {
                }
            }
        }
        return String.join(" | ", parts);
    }

    private static void addPart(List<String> parts, String s) {
        if (s != null && !s.isBlank() && !parts.contains(s)) parts.add(s);
    }

    // Forge's mod list keeps an IModInfo; read its getDisplayName() without depending on Forge.
    private static boolean hasDisplayName(Object v) {
        try {
            return v.getClass().getMethod("getDisplayName").getReturnType() == String.class;
        } catch (NoSuchMethodException e) {
            return false;
        }
    }

    private static String displayName(Object v) {
        try {
            return (String) v.getClass().getMethod("getDisplayName").invoke(v);
        } catch (Exception e) {
            return null;
        }
    }

    // "Selected: Español (España)" -> "Español (España)"; harmless if there is no prefix.
    private static String stripNarratorPrefix(String s) {
        int colon = s.indexOf(": ");
        return colon > 0 && colon < 20 ? s.substring(colon + 2) : s;
    }

    public static int rowTop(AbstractSelectionList<?> list, int index) {
        Object r = call(list, new String[]{"getRowTop", "m_7610_"}, new Class<?>[]{int.class}, index);
        return r instanceof Integer i ? i : -1;
    }

    public static int itemHeight(AbstractSelectionList<?> list) {
        Object r = field(list, "itemHeight", "f_93387_");
        return r instanceof Integer i ? i : 0;
    }

    /** True if the row is drawn inside the list's visible area. */
    public static boolean visible(AbstractSelectionList<?> list, int index) {
        int top = rowTop(list, index);
        int h = itemHeight(list);
        var r = list.getRectangle();
        return top >= r.top() && top + h - 4 <= r.top() + r.height();
    }

    public static void scrollTo(AbstractSelectionList<?> list, Object entry) {
        callAny(list, new String[]{"centerScrollOn", "m_93494_"}, entry);
    }

    /** Scrolls the row into view and selects it the way a click does. */
    @SuppressWarnings("rawtypes")
    public static void select(AbstractSelectionList list, Object entry) {
        scrollTo(list, entry);
        int index = list.children().indexOf(entry);
        int x = list.getRowLeft() + 2;
        int y = rowTop(list, index) + 2;
        // Rows select themselves (and their screen reacts) in mouseClicked; setSelected covers rows that don't.
        boolean handled = false;
        if (entry instanceof net.minecraft.client.gui.components.events.GuiEventListener e) handled = e.mouseClicked(x, y, 0);
        if (!handled) callAny(list, new String[]{"setSelected", "m_6987_"}, entry);
    }

    /**
     * Finds the first list row (in any list on the screen, nested lists included) whose text
     * contains {@code target} (lower case), scrolls to it and selects it. Game thread only.
     * Returns JSON: {"selected":true,"text":...,"index":n} or {"error":...}.
     */
    @SuppressWarnings("rawtypes")
    public static String selectByText(List<?> children, String target) {
        List<String> seen = new ArrayList<>();
        String result = find(children, target, seen);
        if (result != null) return result;
        StringBuilder sb = new StringBuilder("{\"error\":\"list item not found: ").append(esc(target)).append("\",\"rows\":[");
        for (int i = 0; i < Math.min(seen.size(), 40); i++) sb.append(i > 0 ? "," : "").append('"').append(esc(seen.get(i))).append('"');
        return sb.append("]}").toString();
    }

    @SuppressWarnings("rawtypes")
    private static String find(List<?> children, String target, List<String> seen) {
        for (Object child : children) {
            if (child instanceof AbstractSelectionList list) {
                List<?> entries = list.children();
                for (int i = 0; i < entries.size(); i++) {
                    Object entry = entries.get(i);
                    String t = entry instanceof AbstractWidget w ? w.getMessage().getString() : text(entry);
                    seen.add(t);
                    if (t.toLowerCase().contains(target)) {
                        select(list, entry);
                        return "{\"selected\":true,\"text\":\"" + esc(t) + "\",\"index\":" + i + "}";
                    }
                }
            }
            if (child instanceof net.minecraft.client.gui.components.events.ContainerEventHandler c && !(child instanceof AbstractSelectionList)) {
                String r = find(c.children(), target, seen);
                if (r != null) return r;
            }
        }
        return null;
    }

    public static String esc(String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ");
    }

    /** Calls a one-argument method by name (the parameter type may be a protected class). */
    private static Object callAny(Object target, String[] names, Object arg) {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getParameterCount() != 1) continue;
                for (String n : names) {
                    if (!m.getName().equals(n) || !m.getParameterTypes()[0].isInstance(arg)) continue;
                    try {
                        m.setAccessible(true);
                        return m.invoke(target, arg);
                    } catch (Exception e) {
                        return null;
                    }
                }
            }
        }
        return null;
    }

    private static Object call(Object target, String[] names, Class<?>[] params, Object... args) {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            for (String n : names) {
                try {
                    Method m = c.getDeclaredMethod(n, params);
                    m.setAccessible(true);
                    return m.invoke(target, args);
                } catch (NoSuchMethodException ignored) {
                } catch (Exception e) {
                    return null;
                }
            }
        }
        return null;
    }

    private static Object field(Object target, String... names) {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            for (String n : names) {
                try {
                    Field f = c.getDeclaredField(n);
                    f.setAccessible(true);
                    return f.get(target);
                } catch (NoSuchFieldException ignored) {
                } catch (Exception e) {
                    return null;
                }
            }
        }
        return null;
    }
}
