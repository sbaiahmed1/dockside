package dev.dockside.a11y;

import android.app.UiAutomation;
import android.content.res.Resources;
import android.graphics.Rect;
import android.os.HandlerThread;
import android.os.Looper;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Prints the accessibility nodes of the active window as JSON, the way TalkBack sees them.
 * Unlike `uiautomator dump` it does not wait for the screen to be idle, so it works while
 * something animates. Run with:
 *   CLASSPATH=/data/local/tmp/dockside-a11y.jar app_process /system/bin dev.dockside.a11y.Dump
 * The UiAutomation connection is made the way uiautomator's UiAutomationShellWrapper does
 * (hidden APIs, reached by reflection; app_process is not subject to hidden API restrictions).
 */
public final class Dump {
    private static final int FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 1;

    public static void main(String[] args) throws Exception {
        // AccessibilityInteractionClient posts to the main looper, which app_process does not create.
        if (Looper.getMainLooper() == null) Looper.prepareMainLooper();
        HandlerThread thread = new HandlerThread("dockside-a11y");
        thread.start();
        UiAutomation automation = create(thread.getLooper());
        try {
            connect(automation);
            // "focus": only the node TalkBack (or another screen reader) has focused, or null.
            if (args.length > 0 && args[0].equals("focus")) {
                AccessibilityNodeInfo focused = null;
                for (int attempt = 0; attempt < 5 && focused == null; attempt++) {
                    focused = automation.findFocus(AccessibilityNodeInfo.FOCUS_ACCESSIBILITY);
                    if (focused == null) Thread.sleep(60);
                }
                StringBuilder out = new StringBuilder();
                out.append("{\"density\":").append(Resources.getSystem().getDisplayMetrics().densityDpi);
                writeDisplay(out);
                out.append(",\"nodes\":[");
                if (focused != null) {
                    boolean[] first = {true};
                    writeNode(focused, 0, out, first);
                }
                out.append("]}");
                System.out.println(out);
                System.out.flush();
                System.exit(0);
            }
            AccessibilityNodeInfo root = null;
            for (int attempt = 0; attempt < 20 && root == null; attempt++) {
                root = automation.getRootInActiveWindow();
                if (root == null) Thread.sleep(100);
            }
            StringBuilder out = new StringBuilder();
            out.append("{\"density\":").append(Resources.getSystem().getDisplayMetrics().densityDpi);
            writeDisplay(out);
            out.append(",\"nodes\":[");
            boolean[] first = {true};
            if (root != null) write(root, 0, out, first);
            out.append("]}");
            System.out.println(out);
        } finally {
            try {
                UiAutomation.class.getMethod("disconnect").invoke(automation);
            } catch (Throwable ignored) {
                // already gone
            }
            thread.quitSafely();
        }
        System.exit(0);
    }

    /**
     * The size of the whole display as it is turned now, which the window that is read may be smaller than (a dialog).
     * The system's own display metrics are empty here, as no app runs. Left out when it cannot be told.
     */
    private static void writeDisplay(StringBuilder out) {
        try {
            Class<?> global = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object info = global.getMethod("getDisplayInfo", int.class).invoke(global.getMethod("getInstance").invoke(null), 0);
            int width = info.getClass().getField("logicalWidth").getInt(info);
            int height = info.getClass().getField("logicalHeight").getInt(info);
            out.append(",\"width\":").append(width).append(",\"height\":").append(height);
        } catch (Throwable ignored) {
            // The window's own bounds are used instead.
        }
    }

    private static UiAutomation create(Looper looper) throws Exception {
        Class<?> connectionClass = Class.forName("android.app.UiAutomationConnection");
        Class<?> connectionInterface = Class.forName("android.app.IUiAutomationConnection");
        Object connection = connectionClass.getConstructor().newInstance();
        for (Constructor<?> c : UiAutomation.class.getDeclaredConstructors()) {
            Class<?>[] p = c.getParameterTypes();
            if (p.length == 2 && p[0] == Looper.class && p[1] == connectionInterface) {
                c.setAccessible(true);
                return (UiAutomation) c.newInstance(looper, connection);
            }
        }
        throw new IllegalStateException("No UiAutomation(Looper, IUiAutomationConnection) constructor");
    }

    private static void connect(UiAutomation automation) throws Exception {
        try {
            Method connect = UiAutomation.class.getDeclaredMethod("connect", int.class);
            connect.setAccessible(true);
            connect.invoke(automation, FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
        } catch (NoSuchMethodException e) {
            Method connect = UiAutomation.class.getDeclaredMethod("connect");
            connect.setAccessible(true);
            connect.invoke(automation);
        }
    }

    private static void write(AccessibilityNodeInfo node, int depth, StringBuilder out, boolean[] first) {
        if (depth > 80) return;
        if (node.isVisibleToUser()) writeNode(node, depth, out, first);
        for (int i = 0; i < node.getChildCount(); i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null) write(child, depth + 1, out, first);
        }
    }

    private static void writeNode(AccessibilityNodeInfo node, int depth, StringBuilder out, boolean[] first) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        {
            if (!first[0]) out.append(',');
            first[0] = false;
            out.append("{\"depth\":").append(depth);
            field(out, "class", node.getClassName());
            field(out, "text", node.getText());
            field(out, "contentDescription", node.getContentDescription());
            field(out, "hint", node.getHintText());
            field(out, "stateDescription", node.getStateDescription());
            field(out, "paneTitle", node.getPaneTitle());
            field(out, "resourceId", node.getViewIdResourceName());
            field(out, "package", node.getPackageName());
            flag(out, "clickable", node.isClickable());
            flag(out, "longClickable", node.isLongClickable());
            flag(out, "checkable", node.isCheckable());
            flag(out, "checked", node.isChecked());
            flag(out, "selected", node.isSelected());
            flag(out, "enabled", node.isEnabled());
            flag(out, "focusable", node.isFocusable());
            flag(out, "screenReaderFocusable", node.isScreenReaderFocusable());
            flag(out, "heading", node.isHeading());
            flag(out, "important", node.isImportantForAccessibility());
            out.append(",\"bounds\":[").append(bounds.left).append(',').append(bounds.top).append(',')
                .append(bounds.right).append(',').append(bounds.bottom).append(']');
            List<AccessibilityNodeInfo.AccessibilityAction> actions = node.getActionList();
            out.append(",\"actions\":[");
            boolean firstAction = true;
            for (AccessibilityNodeInfo.AccessibilityAction action : actions) {
                if (action.getLabel() == null) continue;
                if (!firstAction) out.append(',');
                firstAction = false;
                quote(out, action.getLabel());
            }
            out.append("]}");
        }
    }

    private static void field(StringBuilder out, String name, CharSequence value) {
        if (value == null) return;
        out.append(",\"").append(name).append("\":");
        quote(out, value);
    }

    private static void flag(StringBuilder out, String name, boolean value) {
        if (value) out.append(",\"").append(name).append("\":true");
    }

    private static void quote(StringBuilder out, CharSequence value) {
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"': out.append("\\\""); break;
                case '\\': out.append("\\\\"); break;
                case '\n': out.append("\\n"); break;
                case '\r': out.append("\\r"); break;
                case '\t': out.append("\\t"); break;
                default:
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
            }
        }
        out.append('"');
    }
}
