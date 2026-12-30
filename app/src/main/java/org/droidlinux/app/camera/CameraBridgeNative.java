/*
 * DroidLinux - JNI bridge to libdroidlinuxcam.so (memfd triple-buffered ring & cam.sock server).
 * Copyright (C) 2026 DroidLinux Contributors
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

package org.droidlinux.app.camera;

import java.nio.ByteBuffer;

public final class CameraBridgeNative {
    public interface StreamListener {
        void onStreamRequested(int width, int height, int fps, int pixelFormatFourcc);
        void onStreamStopped();
    }

    private static volatile boolean libraryLoaded = false;
    private static volatile StreamListener streamListener;

    private CameraBridgeNative() {}

    public static void ensureLoaded() {
        if (!libraryLoaded) {
            synchronized (CameraBridgeNative.class) {
                if (!libraryLoaded) {
                    System.loadLibrary("droidlinuxcam");
                    libraryLoaded = true;
                }
            }
        }
    }

    public static void setStreamListener(StreamListener listener) {
        streamListener = listener;
    }

    @SuppressWarnings("unused")
    static void onStreamRequested(int width, int height, int fps, int pixelFormatFourcc) {
        StreamListener l = streamListener;
        if (l != null) {
            l.onStreamRequested(width, height, fps, pixelFormatFourcc);
        }
    }

    @SuppressWarnings("unused")
    static void onStreamStopped() {
        StreamListener l = streamListener;
        if (l != null) {
            l.onStreamStopped();
        }
    }

    public static native int nativeStartServer(String socketPath, String cameraName, int activeLens);
    public static native void nativeStopServer();
    public static native void nativeUpdateMetadata(String cameraName, int activeLens, boolean privacyMuted);
    public static native boolean nativeIsClientStreaming();
    public static native boolean nativeWriteYuvFrame(
            ByteBuffer yBuf, int yRowStride, int yPixStride,
            ByteBuffer uBuf, int uRowStride, int uPixStride,
            ByteBuffer vBuf, int vRowStride, int vPixStride,
            int srcWidth, int srcHeight, int rotationDegrees, boolean mirrorX, long timestampNs
    );
    public static native boolean nativeWriteBlackFrame(long timestampNs);
}
