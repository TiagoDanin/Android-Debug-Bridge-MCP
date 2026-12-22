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
import android.view.Display;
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
 * Request: "dump <quiet-ms> <max-wait-ms>\n". Reply: "OK <bytes>\n<xml>" or "ERR <message>\n".
 */
public final class UiServer {
    private static final int SHELL_UID = 2000;
    private static final int FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 1;

    private static volatile long lastRequest = System.currentTimeMillis();
    private static volatile boolean busy = false;

    private final UiAutomation automation;

    private volatile long lastEvent;

    private UiServer(UiAutomation automation) {
        this.automation = automation;
        automation.setOnAccessibilityEventListener(new UiAutomation.OnAccessibilityEventListener() {
            @Override
            public void onAccessibilityEvent(AccessibilityEvent event) {
                lastEvent = SystemClock.uptimeMillis();
            }
        });
    }

    public static void main(String[] args) throws Exception {
        // Bound before connecting: a second instance fails here instead of
        // fighting the first one for the only UiAutomation slot.
        LocalServerSocket server = new LocalServerSocket(args[0]);
        exitWhenIdle(Long.parseLong(args[1]));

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
            if (parts.length != 3 || !parts[0].equals("dump")) {
                throw new IllegalArgumentException("unknown request");
            }
            body = dump(Long.parseLong(parts[1]), Long.parseLong(parts[2])).getBytes("UTF-8");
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
