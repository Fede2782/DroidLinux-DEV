/*
 * DroidLinux - JNI bridge for org.droidlinux.app.wayland.WaylandCompositor.
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

#include "compositor.h"
#include <android/native_window_jni.h>
#include <jni.h>
#include <stddef.h>
#include <stdint.h>

static JavaVM *g_jvm = NULL;
static jclass g_cls = NULL;
static jmethodID g_on_first_frame = NULL;
static jmethodID g_on_clipboard = NULL;
static jmethodID g_on_text_input = NULL;
static jmethodID g_on_pointer_lock = NULL;

static JNIEnv *attach_env(int *attached) {
    *attached = 0;
    if (!g_jvm) return NULL;
    JNIEnv *env = NULL;
    if ((*g_jvm)->GetEnv(g_jvm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        if ((*g_jvm)->AttachCurrentThread(g_jvm, &env, NULL) != JNI_OK) return NULL;
        *attached = 1;
    }
    return env;
}

static void detach_env(int attached) {
    if (attached && g_jvm) (*g_jvm)->DetachCurrentThread(g_jvm);
}

static void cb_first_frame(void) {
    if (!g_cls || !g_on_first_frame) return;
    int attached = 0;
    JNIEnv *env = attach_env(&attached);
    if (!env) return;
    (*env)->CallStaticVoidMethod(env, g_cls, g_on_first_frame);
    detach_env(attached);
}

static void cb_clipboard(const uint8_t *utf8, size_t len) {
    if (!g_cls || !g_on_clipboard || !utf8 || len == 0) return;
    int attached = 0;
    JNIEnv *env = attach_env(&attached);
    if (!env) return;
    jbyteArray arr = (*env)->NewByteArray(env, (jsize)len);
    if (arr) {
        (*env)->SetByteArrayRegion(env, arr, 0, (jsize)len, (const jbyte *)utf8);
        (*env)->CallStaticVoidMethod(env, g_cls, g_on_clipboard, arr);
        (*env)->DeleteLocalRef(env, arr);
    }
    detach_env(attached);
}

static void cb_text_input(bool active, int hint, int purpose) {
    if (!g_cls || !g_on_text_input) return;
    int attached = 0;
    JNIEnv *env = attach_env(&attached);
    if (!env) return;
    (*env)->CallStaticVoidMethod(env, g_cls, g_on_text_input, active ? JNI_TRUE : JNI_FALSE, (jint)hint, (jint)purpose);
    detach_env(attached);
}

static void cb_pointer_lock(bool locked, int x, int y) {
    if (!g_cls || !g_on_pointer_lock) return;
    int attached = 0;
    JNIEnv *env = attach_env(&attached);
    if (!env) return;
    (*env)->CallStaticVoidMethod(env, g_cls, g_on_pointer_lock, locked ? JNI_TRUE : JNI_FALSE, (jint)x, (jint)y);
    detach_env(attached);
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved) {
    (void)reserved;
    g_jvm = vm;
    JNIEnv *env = NULL;
    if ((*vm)->GetEnv(vm, (void **)&env, JNI_VERSION_1_6) == JNI_OK) {
        jclass local = (*env)->FindClass(env, "org/droidlinux/app/wayland/WaylandCompositor");
        if (local) {
            g_cls = (*env)->NewGlobalRef(env, local);
            g_on_first_frame = (*env)->GetStaticMethodID(env, g_cls, "onFirstFramePresented", "()V");
            g_on_clipboard = (*env)->GetStaticMethodID(env, g_cls, "onClipboardText", "([B)V");
            g_on_text_input = (*env)->GetStaticMethodID(env, g_cls, "onTextInput", "(ZII)V");
            g_on_pointer_lock = (*env)->GetStaticMethodID(env, g_cls, "onPointerLock", "(ZII)V");
        }
    }
    return JNI_VERSION_1_6;
}

JNIEXPORT jint JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeStartWithSurface(
    JNIEnv *env, jclass clazz, jobject surface, jstring xdgRuntimeDir,
    jstring driverSoPath, jstring keymapUtf8, jint width, jint height, jint scale) {
    (void)clazz;
    ANativeWindow *win = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
    const char *runtime = xdgRuntimeDir ? (*env)->GetStringUTFChars(env, xdgRuntimeDir, NULL) : NULL;
    const char *driver = driverSoPath ? (*env)->GetStringUTFChars(env, driverSoPath, NULL) : NULL;
    const char *keymap = keymapUtf8 ? (*env)->GetStringUTFChars(env, keymapUtf8, NULL) : NULL;

    dl_compositor_callbacks_t cbs = {
        .on_first_frame = cb_first_frame,
        .on_clipboard_text = cb_clipboard,
        .on_text_input = cb_text_input,
        .on_pointer_lock = cb_pointer_lock,
    };
    int rc = dl_compositor_start(win, runtime, driver, keymap, width, height, scale, &cbs);

    if (keymap) (*env)->ReleaseStringUTFChars(env, keymapUtf8, keymap);
    if (driver) (*env)->ReleaseStringUTFChars(env, driverSoPath, driver);
    if (runtime) (*env)->ReleaseStringUTFChars(env, xdgRuntimeDir, runtime);
    if (win) ANativeWindow_release(win);
    return rc;
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeSetSurface(
    JNIEnv *env, jclass clazz, jobject surface, jint width, jint height) {
    (void)clazz;
    ANativeWindow *win = surface ? ANativeWindow_fromSurface(env, surface) : NULL;
    dl_compositor_set_window(win, width, height);
    if (win) ANativeWindow_release(win);
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeStop(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    dl_compositor_stop();
}

JNIEXPORT jboolean JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeIsRunning(JNIEnv *env, jclass clazz) {
    (void)env; (void)clazz;
    return dl_compositor_is_running() ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeResizeOutput(
    JNIEnv *env, jclass clazz, jint width, jint height, jint scale) {
    (void)env; (void)clazz;
    dl_compositor_resize_output(width, height, scale);
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeVsync(
    JNIEnv *env, jclass clazz, jlong frameTimeNanos) {
    (void)env; (void)clazz;
    dl_compositor_vsync((int64_t)frameTimeNanos);
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeFrameTimeline(
    JNIEnv *env, jclass clazz, jlong presentNs, jlong deadlineNs, jlong periodNs) {
    (void)env; (void)clazz;
    dl_compositor_frame_timeline((int64_t)presentNs, (int64_t)deadlineNs, (int64_t)periodNs);
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeSendKey(
    JNIEnv *env, jclass clazz, jint evdevCode, jboolean pressed, jint modifiers) {
    (void)env; (void)clazz;
    dl_compositor_send_key(evdevCode, pressed == JNI_TRUE, (uint32_t)modifiers);
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeSendPointer(
    JNIEnv *env, jclass clazz, jint action, jint x, jint y, jint button) {
    (void)env; (void)clazz;
    dl_compositor_send_pointer(action, x, y, button);
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeSendScroll(
    JNIEnv *env, jclass clazz, jdouble dx, jdouble dy, jint discreteX, jint discreteY) {
    (void)env; (void)clazz;
    dl_compositor_send_scroll(dx, dy, discreteX, discreteY);
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeSendTouch(
    JNIEnv *env, jclass clazz, jint action, jint pointerId, jdouble x, jdouble y) {
    (void)env; (void)clazz;
    dl_compositor_send_touch(action, pointerId, x, y);
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeSendPen(
    JNIEnv *env, jclass clazz, jint action, jdouble x, jdouble y, jfloat pressure, jint buttons) {
    (void)env; (void)clazz;
    dl_compositor_send_pen(action, x, y, pressure, buttons);
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeSetClipboard(
    JNIEnv *env, jclass clazz, jbyteArray utf8) {
    (void)clazz;
    if (!utf8) return;
    jsize len = (*env)->GetArrayLength(env, utf8);
    if (len <= 0) return;
    jbyte *bytes = (*env)->GetByteArrayElements(env, utf8, NULL);
    if (bytes) {
        dl_compositor_set_clipboard((const uint8_t *)bytes, (size_t)len);
        (*env)->ReleaseByteArrayElements(env, utf8, bytes, JNI_ABORT);
    }
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeCommitText(
    JNIEnv *env, jclass clazz, jstring utf8) {
    (void)clazz;
    if (!utf8) return;
    const char *s = (*env)->GetStringUTFChars(env, utf8, NULL);
    if (s) {
        dl_compositor_commit_text(s);
        (*env)->ReleaseStringUTFChars(env, utf8, s);
    }
}

JNIEXPORT void JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeDeleteSurroundingText(
    JNIEnv *env, jclass clazz, jint beforeBytes, jint afterBytes) {
    (void)env; (void)clazz;
    dl_compositor_delete_surrounding_text((uint32_t)(beforeBytes > 0 ? beforeBytes : 0),
                                          (uint32_t)(afterBytes > 0 ? afterBytes : 0));
}

JNIEXPORT jstring JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeGetDisplayDriver(JNIEnv *env, jclass clazz) {
    (void)clazz;
    return (*env)->NewStringUTF(env, dl_compositor_display_driver());
}

JNIEXPORT jstring JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeGetCompositorFault(JNIEnv *env, jclass clazz) {
    (void)clazz;
    return (*env)->NewStringUTF(env, dl_compositor_fault());
}

JNIEXPORT jstring JNICALL
Java_org_droidlinux_app_wayland_WaylandCompositor_nativeProtocolSummary(JNIEnv *env, jclass clazz) {
    (void)clazz;
    return (*env)->NewStringUTF(env, dl_compositor_protocol_summary());
}
