package com.tvspam.agent;

import android.content.ClipData;
import android.os.IBinder;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;

/**
 * Long-lived input injector, run as the adb shell user:
 *   CLASSPATH=agent.jar app_process / com.tvspam.agent.Main
 *
 * `input tap` / `input keyevent` start a JVM per event (~1.5 s on the projector). This
 * starts one JVM per connection and then injects each event in milliseconds.
 *
 * Reads one command per line on stdin and exits when stdin closes:
 *   k CODE [TIMES]   press an Android keycode
 *   h X Y            mouse hover (the vendor launcher focuses the hovered tile)
 *   d|m|u X Y        touch down / move / up, in logical screen pixels
 *   t TEXT           type text
 *   c [X Y [h]]      show the pointer's cursor there, or hide it; h also hovers like a mouse
 *   g [N X,Y,.. TEXT] show calibration points with number N active, or hide them
 *   p                ping, answered with "pong"
 * Prints "ready" once it can inject, and "err ..." when a command fails.
 */
public final class Main {

    private static final int INJECT_ASYNC = 0;
    private static final int INJECT_WAIT_FOR_FINISH = 2;

    private static Object inputManager;
    private static Method inject;
    private static final int HOVER_INTERVAL_MS = 50;

    private static long touchDownTime;
    private static boolean touching;
    private static String lastHover = "";
    private static long lastHoverTime;
    private static final Overlay overlay = new Overlay(1280, 720);

    public static void main(String[] args) throws Exception {
        Class<?> cls = Class.forName("android.hardware.input.InputManager");
        inputManager = cls.getDeclaredMethod("getInstance").invoke(null);
        inject = cls.getMethod("injectInputEvent", InputEvent.class, int.class);
        say("ready");

        BufferedReader in = new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8));
        String line;
        while ((line = in.readLine()) != null) {
            try {
                handle(line);
            } catch (Throwable t) {
                say("err " + line + ": " + t);
            }
        }
        System.exit(0);
    }

    private static void handle(String line) throws Exception {
        if (line.isEmpty()) return;
        String rest = line.length() > 2 ? line.substring(2) : "";
        switch (line.charAt(0)) {
            case 'k': {
                String[] a = rest.split(" ");
                int times = a.length > 1 ? Integer.parseInt(a[1]) : 1;
                for (int i = 0; i < times; i++) press(Integer.parseInt(a[0]), INJECT_ASYNC);
                break;
            }
            case 'h':
                hover(MotionEvent.ACTION_HOVER_MOVE, rest);
                break;
            case 'd':
                touching = true;
                touchDownTime = SystemClock.uptimeMillis();
                touch(MotionEvent.ACTION_DOWN, rest);
                break;
            case 'm':
                touch(MotionEvent.ACTION_MOVE, rest);
                break;
            case 'u':
                touch(MotionEvent.ACTION_UP, rest);
                touching = false;
                break;
            case 'c':
                cursor(rest);
                break;
            case 'g':
                if (rest.isEmpty()) targets(null);
                else targets(rest);
                break;
            case 't':
                type(rest);
                break;
            case 'p':
                say("pong");
                break;
            default:
                say("err unknown command " + line);
        }
    }

    private static void targets(String line) {
        if (line == null) {
            overlay.hideTargets();
            return;
        }
        String[] a = line.split(" ", 3);   // ACTIVE X,Y,X,Y,... TEXT
        String[] numbers = a[1].split(",");
        float[] xy = new float[numbers.length];
        for (int i = 0; i < xy.length; i++) xy[i] = Float.parseFloat(numbers[i]);
        overlay.showTargets(Integer.parseInt(a[0]), xy, a[2]);
    }

    private static void press(int code, int mode) throws Exception {
        long now = SystemClock.uptimeMillis();
        for (int action : new int[]{KeyEvent.ACTION_DOWN, KeyEvent.ACTION_UP}) {
            send(new KeyEvent(now, now, action, code, 0, 0, KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                    InputDevice.SOURCE_KEYBOARD), mode);
        }
    }

    private static void cursor(String xy) throws Exception {
        if (xy.isEmpty()) {
            overlay.hideCursor();
            if (!lastHover.isEmpty()) hover(MotionEvent.ACTION_HOVER_EXIT, lastHover);
            lastHover = "";
            return;
        }
        String[] a = xy.split(" ");
        overlay.moveCursor(Float.parseFloat(a[0]), Float.parseFloat(a[1]));
        // Let apps highlight what's under the cursor, but don't flood them.
        boolean highlight = a.length > 2 && a[2].equals("h");
        if (highlight && !touching && SystemClock.uptimeMillis() - lastHoverTime >= HOVER_INTERVAL_MS) {
            hover(MotionEvent.ACTION_HOVER_MOVE, a[0] + " " + a[1]);
        }
    }

    private static void hover(int action, String xy) throws Exception {
        lastHover = xy;
        lastHoverTime = SystemClock.uptimeMillis();
        pointer(action, lastHoverTime, xy, InputDevice.SOURCE_MOUSE, MotionEvent.TOOL_TYPE_MOUSE);
    }

    private static void touch(int action, String xy) throws Exception {
        pointer(action, touchDownTime, xy, InputDevice.SOURCE_TOUCHSCREEN, MotionEvent.TOOL_TYPE_FINGER);
    }

    private static void pointer(int action, long downTime, String xy, int source, int toolType) throws Exception {
        String[] a = xy.split(" ");
        MotionEvent.PointerProperties p = new MotionEvent.PointerProperties();
        p.id = 0;
        p.toolType = toolType;
        MotionEvent.PointerCoords c = new MotionEvent.PointerCoords();
        c.x = Float.parseFloat(a[0]);
        c.y = Float.parseFloat(a[1]);
        c.pressure = action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_MOVE ? 1f : 0f;
        c.size = 1f;
        MotionEvent e = MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, 1,
                new MotionEvent.PointerProperties[]{p}, new MotionEvent.PointerCoords[]{c},
                0, 0, 1f, 1f, 0, 0, source, 0);
        send(e, INJECT_ASYNC);
        e.recycle();
    }

    private static void type(String text) throws Exception {
        KeyEvent[] events = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD).getEvents(text.toCharArray());
        if (events != null) {
            for (KeyEvent e : events) send(e, INJECT_ASYNC);
        } else {
            // No key combination for some character (e.g. Cyrillic).
            paste(text);
        }
    }

    /** Type via the TV's clipboard. The method signature is the one of Android 10-12. */
    private static void paste(String text) throws Exception {
        Object binder = Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "clipboard");
        Object clipboard = Class.forName("android.content.IClipboard$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, binder);
        Class.forName("android.content.IClipboard")
                .getMethod("setPrimaryClip", ClipData.class, String.class, int.class)
                .invoke(clipboard, ClipData.newPlainText("tvspam", text), "com.android.shell", 0);
        // Let the app read the clipboard before the next paste replaces it. Browsers read it
        // a little after they handled the key, hence the pause.
        press(KeyEvent.KEYCODE_PASTE, INJECT_WAIT_FOR_FINISH);
        Thread.sleep(150);
    }

    private static void send(InputEvent e, int mode) throws Exception {
        if (!(Boolean) inject.invoke(inputManager, e, mode)) {
            throw new IllegalStateException("injection rejected");
        }
    }

    private static void say(String s) {
        System.out.println(s);
        System.out.flush();
    }

    private Main() {
    }
}
