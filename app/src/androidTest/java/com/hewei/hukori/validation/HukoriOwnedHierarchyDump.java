package com.hewei.hukori.validation;

import android.app.UiAutomation;
import android.graphics.Rect;
import android.os.Handler;
import android.os.HandlerThread;
import android.view.accessibility.AccessibilityNodeInfo;
import android.util.Xml;
import org.xmlpull.v1.XmlSerializer;
import java.io.StringWriter;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Shell-side, owned UI evidence only. Never runs product actions or changes system settings. */
public final class HukoriOwnedHierarchyDump {
    private static final String PACKAGE = "com.hewei.hukori.applicationsetshewei.editorcheck";
    private static int remaining = 3000;

    private static String text(CharSequence value) {
        if (value == null) return "";
        // XML 1.0 excludes these controls; do not let a label corrupt the capture.
        return value.toString().replaceAll("[\\x00-\\x08\\x0B\\x0C\\x0E-\\x1F]", "");
    }

    private static void node(XmlSerializer xml, AccessibilityNodeInfo value, int depth) throws Exception {
        if (--remaining < 0 || depth > 80) throw new IllegalStateException("Owned hierarchy budget exceeded");
        if (!PACKAGE.equals(String.valueOf(value.getPackageName()))) throw new IllegalStateException("Foreign hierarchy node");
        Rect rect = new Rect(); value.getBoundsInScreen(rect);
        xml.startTag(null, "node");
        xml.attribute(null, "package", PACKAGE);
        xml.attribute(null, "text", text(value.getText()));
        xml.attribute(null, "content-desc", text(value.getContentDescription()));
        xml.attribute(null, "bounds", "[" + rect.left + "," + rect.top + "][" + rect.right + "," + rect.bottom + "]");
        xml.attribute(null, "visible-to-user", Boolean.toString(value.isVisibleToUser()));
        xml.attribute(null, "clickable", Boolean.toString(value.isClickable()));
        for (int i = 0; i < value.getChildCount(); i++) {
            AccessibilityNodeInfo child = value.getChild(i);
            if (child == null) throw new IllegalStateException("Hierarchy changed during capture");
            try { node(xml, child, depth + 1); } finally { child.recycle(); }
        }
        xml.endTag(null, "node");
    }

    public static void main(String[] args) {
        Thread.setDefaultUncaughtExceptionHandler((thread, error) -> {
            error.printStackTrace(System.err); System.err.flush(); Runtime.getRuntime().halt(2);
        });
        Object wrapper = null;
        Class<?> wrapperClass = null;
        UiAutomation automation = null;
        HandlerThread clock = null;
        Handler handler = null;
        boolean connected = false;
        int exit = 0;
        try {
            if (android.os.Process.myUid() != 2000 || args.length != 1 || !PACKAGE.equals(args[0]))
                throw new IllegalArgumentException("Explicit ADB shell / isolated application package required");
            // Exact AOSP uiautomator wrapper, loaded from the device's own uiautomator.jar.
            wrapperClass = Class.forName("com.android.uiautomator.core.UiAutomationShellWrapper");
            wrapper = wrapperClass.getConstructor().newInstance();
            wrapperClass.getMethod("connect").invoke(wrapper); connected = true;
            automation = (UiAutomation) wrapperClass.getMethod("getUiAutomation").invoke(wrapper);
            wrapperClass.getMethod("setCompressedLayoutHierarchy", boolean.class).invoke(wrapper, true);
            clock = new HandlerThread("hukori-owned-hierarchy-deadline"); clock.start();
            handler = new Handler(clock.getLooper());
            Handler ownedHandler = handler;
            CountDownLatch settled = new CountDownLatch(1);
            Runnable complete = settled::countDown;
            automation.setOnAccessibilityEventListener(event -> {
                if (PACKAGE.equals(String.valueOf(event.getPackageName()))) {
                    ownedHandler.removeCallbacks(complete);
                    ownedHandler.postDelayed(complete, 500);
                }
            });
            // One event-reset deadline, not repeated state queries. System clock and
            // other packages cannot prevent the owned page from reaching this point.
            handler.postDelayed(complete, 500);
            if (!settled.await(10, TimeUnit.SECONDS)) throw new IllegalStateException("Owned page did not settle");
            AccessibilityNodeInfo root = automation.getRootInActiveWindow();
            if (root == null) throw new IllegalStateException("Owned accessibility root unavailable");
            try {
                StringWriter buffer = new StringWriter();
                XmlSerializer xml = Xml.newSerializer(); xml.setOutput(buffer);
                xml.startDocument("UTF-8", true); xml.startTag(null, "hierarchy");
                xml.attribute(null, "source", "owned-package-events");
                node(xml, root, 0); xml.endTag(null, "hierarchy"); xml.endDocument();
                System.out.println(buffer);
            } finally { root.recycle(); }
        } catch (Throwable error) { error.printStackTrace(System.err); exit = 1; }
        finally {
            if (automation != null) automation.setOnAccessibilityEventListener(null);
            if (handler != null) handler.removeCallbacksAndMessages(null);
            if (clock != null) { clock.quitSafely(); try { clock.join(2000); } catch (InterruptedException error) { exit = 1; } }
            if (connected) try { wrapperClass.getMethod("disconnect").invoke(wrapper); }
                catch (Throwable error) { error.printStackTrace(System.err); exit = 1; }
        }
        System.out.flush(); System.err.flush(); System.exit(exit);
    }
}
