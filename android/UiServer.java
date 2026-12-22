package adbagent;

import android.accessibilityservice.AccessibilityServiceInfo;
import android.app.UiAutomation;
import android.graphics.Point;
import android.graphics.Rect;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.Process;
import android.os.SystemClock;
import android.util.Base64;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.util.concurrent.TimeoutException;

/**
 * Keeps one UiAutomation connection open and answers screen dumps over a local
 * socket. `uiautomator dump` pays for a new VM, a new connection and a full
 * second of enforced silence on every call; here only the tree walk is left.
 *
 * Runs as the shell user through app_process, so nothing is installed.
 * Usage: UiServer <socket-name> <idle-exit-ms>
 *
 * One request line per connection, answered with "OK <bytes>\n<body>" or "ERR <message>\n":
 *   dump <quiet-ms> <max-wait-ms>
 *   act <grace-ms> <quiet-ms> <max-wait-ms> tap <x> <y>
 *                                           swipe <x1> <y1> <x2> <y2> <duration-ms>
 *                                           key <code>...
 *                                           text <base64>
 * "act" returns once the screen reacted and went quiet, or after the grace
 * period when nothing reacted; a grace of 0 does not wait at all. "ERR refused"
 * means no input reached the device.
 */
public final class UiServer {
    private static final int SHELL_UID = 2000;
    private static final int FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 1;
    /** InputManager.INJECT_INPUT_EVENT_MODE_*, hidden from the SDK. */
    private static final int ASYNC = 0;
    private static final int WAIT_FOR_FINISH = 2;

    private static volatile long lastRequest = System.currentTimeMillis();
    private static volatile boolean busy = false;

    /** Events that mean pixels moved. A click or focus event only echoes the input. */
    private static final int SCREEN_CHANGES = AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED
            | AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED
            | AccessibilityEvent.TYPE_WINDOWS_CHANGED
            | AccessibilityEvent.TYPE_VIEW_SCROLLED
            | AccessibilityEvent.TYPE_VIEW_TEXT_CHANGED;

    private final UiAutomation automation;

    private volatile long lastEvent;
    private volatile long lastChange;
    private int injected;

    private UiServer(UiAutomation automation) {
        this.automation = automation;
        automation.setOnAccessibilityEventListener(new UiAutomation.OnAccessibilityEventListener() {
            @Override
            public void onAccessibilityEvent(AccessibilityEvent event) {
                lastEvent = SystemClock.uptimeMillis();
                if ((event.getEventType() & SCREEN_CHANGES) != 0) lastChange = lastEvent;
            }
        });
    }

    private void act(String[] parts) throws Exception {
        long started = SystemClock.uptimeMillis();
        injected = 0;

        try {
            switch (parts[4]) {
                case "tap":
                    swipe(number(parts, 5), number(parts, 6), number(parts, 5), number(parts, 6), 0);
                    break;
                case "swipe":
                    swipe(number(parts, 5), number(parts, 6), number(parts, 7), number(parts, 8), number(parts, 9));
                    break;
                case "key":
                    for (int i = 5; i < parts.length; i++) key(number(parts, i), i == parts.length - 1);
                    break;
                case "text":
                    text(new String(Base64.decode(parts[5], Base64.DEFAULT), "UTF-8"));
                    break;
                default:
                    throw new IllegalArgumentException("unknown action");
            }
        } catch (Exception error) {
            if (injected == 0) throw new Refused(error);
            throw error;
        }

        settle(started, number(parts, 1), number(parts, 2), number(parts, 3));
    }

    private void settle(long started, long graceMs, long quietMs, long maxWaitMs) throws Exception {
        if (graceMs == 0) return;

        long giveUp = SystemClock.uptimeMillis() + graceMs;
        while (lastChange < started) {
            if (SystemClock.uptimeMillis() >= giveUp) return;
            Thread.sleep(5);
        }
        try {
            automation.waitForIdle(quietMs, maxWaitMs);
        } catch (TimeoutException animating) {
            // Good enough: the caller only wants the transition out of the way.
        }
    }

    private static int number(String[] parts, int index) {
        return Integer.parseInt(parts[index]);
    }

    private void swipe(int x1, int y1, int x2, int y2, int durationMs) throws Exception {
        long down = SystemClock.uptimeMillis();
        touch(down, MotionEvent.ACTION_DOWN, x1, y1);

        for (long elapsed = 0; elapsed < durationMs; elapsed = SystemClock.uptimeMillis() - down) {
            float progress = (float) elapsed / durationMs;
            touch(down, MotionEvent.ACTION_MOVE, x1 + (x2 - x1) * progress, y1 + (y2 - y1) * progress);
            Thread.sleep(8);
        }
        if (durationMs > 0) touch(down, MotionEvent.ACTION_MOVE, x2, y2);
        touch(down, MotionEvent.ACTION_UP, x2, y2);
    }

    private void touch(long down, int action, float x, float y) throws Exception {
        float pressure = action == MotionEvent.ACTION_UP ? 0f : 1f;
        MotionEvent event = MotionEvent.obtain(
                down, SystemClock.uptimeMillis(), action, x, y, pressure, 1f, 0, 1f, 1f, 0, 0);
        event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        inject(event, action != MotionEvent.ACTION_MOVE);
        event.recycle();
    }

    // Events are delivered in order, so waiting for the last key covers the rest.
    private void key(int code, boolean last) throws Exception {
        long now = SystemClock.uptimeMillis();
        for (int action : new int[] {KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) {
            inject(new KeyEvent(now, SystemClock.uptimeMillis(), action, code, 0, 0,
                    KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD),
                    last && action == KeyEvent.ACTION_UP);
        }
    }

    private void text(String text) throws Exception {
        KeyEvent[] events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray());
        if (events == null) throw new IllegalArgumentException("no keys for this text");
        for (int i = 0; i < events.length; i++) {
            inject(KeyEvent.changeTimeRepeat(events[i], SystemClock.uptimeMillis(), 0), i == events.length - 1);
        }
    }

    /**
     * UiAutomation syncs with the window manager on every event, about 50ms
     * each: 6 seconds for 60 backspaces. Once per action is enough to aim at the
     * right window; the rest goes the way `adb shell input` does.
     */
    private void inject(InputEvent event, boolean waitUntilHandled) throws Exception {
        boolean accepted = injected == 0
                ? automation.injectInputEvent(event, waitUntilHandled)
                : injectDirectly(event, waitUntilHandled);
        if (!accepted) throw new IllegalStateException("input was not accepted");
        injected++;
    }

    private static boolean injectDirectly(InputEvent event, boolean waitUntilHandled) throws Exception {
        Class<?> manager;
        try {
            manager = Class.forName("android.hardware.input.InputManagerGlobal");
        } catch (ClassNotFoundException beforeApi34) {
            manager = Class.forName("android.hardware.input.InputManager");
        }
        Object instance = manager.getDeclaredMethod("getInstance").invoke(null);
        return (Boolean) manager.getDeclaredMethod("injectInputEvent", InputEvent.class, int.class)
                .invoke(instance, event, waitUntilHandled ? WAIT_FOR_FINISH : ASYNC);
    }

    private static final class Refused extends Exception {
        Refused(Exception cause) {
            super(cause);
        }

        @Override
        public String toString() {
            return "refused: " + getCause();
        }
    }

    public static void main(String[] args) throws Exception {
        // Bound before connecting: a second instance fails here instead of
        // fighting the first one for the only UiAutomation slot.
        LocalServerSocket server = new LocalServerSocket(args[0]);
        exitWhenIdle(Long.parseLong(args[1]));

        // app_process has no main looper, and UiAutomation on Android 16 needs one.
        Looper.prepareMainLooper();

        UiServer ui = new UiServer(connect());

        while (true) {
            LocalSocket client = server.accept();
            busy = true;
            try {
                ui.handle(client);
            } catch (Exception error) {
                System.err.println(error);
            } finally {
                client.close();
                lastRequest = System.currentTimeMillis();
                busy = false;
            }
        }
    }

    /** Only one UiAutomation can exist at a time, so give it back when unused. */
    private static void exitWhenIdle(final long idleMs) {
        Thread watchdog = new Thread() {
            @Override
            public void run() {
                while (busy || System.currentTimeMillis() - lastRequest < idleMs) {
                    try {
                        Thread.sleep(1000);
                    } catch (InterruptedException ignored) {
                        return;
                    }
                }
                System.exit(0);
            }
        };
        watchdog.setDaemon(true);
        watchdog.start();
    }

    private static UiAutomation connect() throws Exception {
        HandlerThread thread = new HandlerThread("ui-automation");
        thread.start();

        Object connection = Class.forName("android.app.UiAutomationConnection")
                .getDeclaredConstructor().newInstance();
        UiAutomation automation = UiAutomation.class
                .getDeclaredConstructor(Looper.class, Class.forName("android.app.IUiAutomationConnection"))
                .newInstance(thread.getLooper(), connection);

        try {
            UiAutomation.class.getDeclaredMethod("connect", int.class)
                    .invoke(automation, FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES);
        } catch (NoSuchMethodException beforeApi24) {
            UiAutomation.class.getDeclaredMethod("connect").invoke(automation);
        }
        return automation;
    }

    private void handle(LocalSocket client) throws Exception {
        // Abstract sockets are open to every app on the device, and this one
        // hands out screen contents: answer adb (shell or root) only.
        int uid = client.getPeerCredentials().getUid();
        if (uid != SHELL_UID && uid != Process.ROOT_UID) return;

        client.setSoTimeout(5000);
        String line = new BufferedReader(new InputStreamReader(client.getInputStream(), "UTF-8")).readLine();
        OutputStream out = client.getOutputStream();
        byte[] body;

        try {
            String[] parts = String.valueOf(line).split(" ");
            if (parts[0].equals("dump")) {
                body = dump(Long.parseLong(parts[1]), Long.parseLong(parts[2])).getBytes("UTF-8");
            } else if (parts[0].equals("act")) {
                act(parts);
                body = new byte[0];
            } else {
                throw new IllegalArgumentException("unknown request");
            }
        } catch (Exception error) {
            out.write(("ERR " + String.valueOf(error).replace('\n', ' ') + "\n").getBytes("UTF-8"));
            return;
        }

        out.write(("OK " + body.length + "\n").getBytes("UTF-8"));
        out.write(body);
        out.flush();
    }

    /** Reads again when the screen changed under the read, until maxWaitMs is spent. */
    private String dump(long quietMs, long maxWaitMs) throws Exception {
        long deadline = SystemClock.uptimeMillis() + maxWaitMs;

        while (true) {
            try {
                automation.waitForIdle(quietMs, Math.max(deadline - SystemClock.uptimeMillis(), 1));
            } catch (TimeoutException animating) {
                // A screen that never stops moving can still be read.
            }

            long started = SystemClock.uptimeMillis();
            String xml = read();
            if (lastEvent < started || SystemClock.uptimeMillis() >= deadline) return xml;
        }
    }

    private String read() throws Exception {
        AccessibilityServiceInfo info = automation.getServiceInfo();
        // Without the interactive windows flag the system keeps answering for
        // the previous activity's window, and the root comes back null.
        info.flags |= AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS;

        // Between two activities there is no readable window for a moment.
        AccessibilityNodeInfo root = null;
        for (int attempt = 0; root == null && attempt < 60; attempt++) {
            if (attempt > 0) Thread.sleep(50);
            // Also drops the node cache, which otherwise goes stale on a
            // connection that lives this long.
            automation.setServiceInfo(info);
            root = automation.getRootInActiveWindow();
        }
        if (root == null) throw new IllegalStateException("no active window");

        Display display = display();
        Point size = new Point();
        display.getRealSize(size);

        StringBuilder xml = new StringBuilder(32 * 1024);
        xml.append("<?xml version='1.0' encoding='UTF-8' standalone='yes' ?><hierarchy rotation=\"")
                .append(display.getRotation()).append("\">");
        append(xml, root, 0, new Rect(0, 0, size.x, size.y));
        return xml.append("</hierarchy>").toString();
    }

    private static Display display() throws Exception {
        Class<?> global = Class.forName("android.hardware.display.DisplayManagerGlobal");
        Object instance = global.getDeclaredMethod("getInstance").invoke(null);
        return (Display) global.getDeclaredMethod("getRealDisplay", int.class)
                .invoke(instance, Display.DEFAULT_DISPLAY);
    }

    /** Same nodes, order and attributes as `uiautomator dump`. */
    private static void append(StringBuilder xml, AccessibilityNodeInfo node, int index, Rect screen) {
        Rect bounds = new Rect();
        node.getBoundsInScreen(bounds);
        if (!bounds.intersect(screen)) bounds.setEmpty();

        xml.append("<node");
        attribute(xml, "index", String.valueOf(index));
        attribute(xml, "text", node.getText());
        attribute(xml, "resource-id", node.getViewIdResourceName());
        attribute(xml, "class", node.getClassName());
        attribute(xml, "package", node.getPackageName());
        attribute(xml, "content-desc", node.getContentDescription());
        attribute(xml, "checkable", String.valueOf(node.isCheckable()));
        attribute(xml, "checked", String.valueOf(node.isChecked()));
        attribute(xml, "clickable", String.valueOf(node.isClickable()));
        attribute(xml, "enabled", String.valueOf(node.isEnabled()));
        attribute(xml, "focusable", String.valueOf(node.isFocusable()));
        attribute(xml, "focused", String.valueOf(node.isFocused()));
        attribute(xml, "scrollable", String.valueOf(node.isScrollable()));
        attribute(xml, "long-clickable", String.valueOf(node.isLongClickable()));
        attribute(xml, "password", String.valueOf(node.isPassword()));
        attribute(xml, "selected", String.valueOf(node.isSelected()));
        attribute(xml, "bounds", bounds.toShortString());
        xml.append(">");

        int count = node.getChildCount();
        for (int i = 0; i < count; i++) {
            AccessibilityNodeInfo child = node.getChild(i);
            if (child != null && child.isVisibleToUser()) append(xml, child, i, screen);
        }
        xml.append("</node>");
    }

    private static void attribute(StringBuilder xml, String name, CharSequence value) {
        xml.append(' ').append(name).append("=\"");
        for (int i = 0; value != null && i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '&': xml.append("&amp;"); break;
                case '<': xml.append("&lt;"); break;
                case '>': xml.append("&gt;"); break;
                case '"': xml.append("&quot;"); break;
                case '\n': xml.append("&#10;"); break;
                default:
                    boolean pair = Character.isHighSurrogate(c) && i + 1 < value.length()
                            && Character.isLowSurrogate(value.charAt(i + 1));
                    if (pair) {
                        xml.append(c).append(value.charAt(++i));
                    } else if (c < 0x20 && c != '\t' && c != '\r' || Character.isSurrogate(c) || c >= 0xFFFE) {
                        xml.append('.'); // not valid in XML
                    } else {
                        xml.append(c);
                    }
            }
        }
        xml.append('"');
    }
}
