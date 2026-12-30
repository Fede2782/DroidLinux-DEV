/*
 * DroidLinux - JNI bridge to libdroidlinuxwayland.so (in-process C Wayland compositor).
 * Adapted from DroidDeck WaylandCompositor.java (GPL-3.0), stripped of VR/framegen/HDR.
 * Copyright (C) 2026 DroidDeck contributors; Modified (C) 2026 DroidLinux Contributors.
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.wayland;

import android.view.Surface;

public final class WaylandCompositor {
    public static final int PTR_MOTION = 0;
    public static final int PTR_BUTTON_DOWN = 1;
    public static final int PTR_BUTTON_UP = 2;
    public static final int PTR_REL_MOTION = 3;

    public static final int BTN_LEFT = 0x110;
    public static final int BTN_RIGHT = 0x111;
    public static final int BTN_MIDDLE = 0x112;

    public static final int TOUCH_DOWN = 0;
    public static final int TOUCH_UP = 1;
    public static final int TOUCH_MOTION = 2;
    public static final int TOUCH_CANCEL = 3;

    public static final int PEN_HOVER = 0;
    public static final int PEN_DOWN = 1;
    public static final int PEN_MOVE = 2;
    public static final int PEN_UP = 3;

    private static volatile boolean libraryLoaded = false;

    private WaylandCompositor() {}

    public static boolean isLoaded() {
        return libraryLoaded;
    }

    public static void ensureLoaded() {
        if (!libraryLoaded) {
            synchronized (WaylandCompositor.class) {
                if (!libraryLoaded) {
                    System.loadLibrary("droidlinuxwayland");
                    libraryLoaded = true;
                }
            }
        }
    }

    public interface ClipboardListener {
        void onClipboardText(byte[] utf8);
    }

    public interface TextInputListener {
        void onTextInput(boolean active, int hint, int purpose);
    }

    public interface PointerLockListener {
        void onPointerLock(boolean locked, int x, int y);
    }

    private static volatile Runnable firstFrameListener;
    private static volatile ClipboardListener clipboardListener;
    private static volatile TextInputListener textInputListener;
    private static volatile PointerLockListener pointerLockListener;

    public static void setFirstFrameListener(Runnable listener) {
        firstFrameListener = listener;
    }

    public static void setClipboardListener(ClipboardListener listener) {
        clipboardListener = listener;
    }

    public static void setTextInputListener(TextInputListener listener) {
        textInputListener = listener;
    }

    public static void setPointerLockListener(PointerLockListener listener) {
        pointerLockListener = listener;
    }

    @SuppressWarnings("unused")
    static void onFirstFramePresented() {
        Runnable l = firstFrameListener;
        if (l != null) l.run();
    }

    @SuppressWarnings("unused")
    static void onClipboardText(byte[] utf8) {
        ClipboardListener l = clipboardListener;
        if (l != null && utf8 != null) l.onClipboardText(utf8);
    }

    @SuppressWarnings("unused")
    static void onTextInput(boolean active, int hint, int purpose) {
        TextInputListener l = textInputListener;
        if (l != null) l.onTextInput(active, hint, purpose);
    }

    @SuppressWarnings("unused")
    static void onPointerLock(boolean locked, int x, int y) {
        PointerLockListener l = pointerLockListener;
        if (l != null) l.onPointerLock(locked, x, y);
    }

    public static native int nativeStartWithSurface(
            Surface surface,
            String xdgRuntimeDir,
            String driverSoPath,
            String keymapUtf8,
            int width,
            int height,
            int scale
    );

    public static native void nativeSetSurface(Surface surface, int width, int height);
    public static native void nativeStop();
    public static native boolean nativeIsRunning();
    public static native void nativeResizeOutput(int width, int height, int scale);
    public static native void nativeVsync(long frameTimeNanos);
    public static native void nativeFrameTimeline(long presentNs, long deadlineNs, long periodNs);
    public static native void nativeSendKey(int evdevCode, boolean pressed, int modifiers);
    public static native void nativeSendPointer(int action, int x, int y, int button);
    public static native void nativeSendScroll(double dx, double dy, int discreteX, int discreteY);
    public static native void nativeSendTouch(int action, int pointerId, double x, double y);
    public static native void nativeSendPen(int action, double x, double y, float pressure, int buttons);
    public static native void nativeSetClipboard(byte[] utf8);
    public static native void nativeCommitText(String utf8);
    public static native void nativeDeleteSurroundingText(int beforeBytes, int afterBytes);
    public static native String nativeGetDisplayDriver();
    public static native String nativeGetCompositorFault();
    public static native String nativeProtocolSummary();
}
