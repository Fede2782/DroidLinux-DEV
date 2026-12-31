// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
//
// libdlthreads.so: Minimal JNI helper for GuestWorker pre-exec signal and CPU
// affinity hygiene. In particular, Android zygote installs a handler for signal
// 36 (SIGRTMIN+4 profiler signal); execve() resets caught handlers to SIG_DFL,
// so GuestWorker explicitly sets SIG_IGN before execve() to prevent spurious
// guest crashes when Android profiles the app.

#define _GNU_SOURCE
#include <jni.h>
#include <sched.h>
#include <signal.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

JNIEXPORT jboolean JNICALL Java_org_droidlinux_app_runtime_ThreadSignals_nativeIgnoreSignal(
    JNIEnv *env,
    jclass clazz,
    jint sig
) {
    (void)env;
    (void)clazz;
    if (sig <= 0 || sig >= NSIG) return JNI_FALSE;

    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = SIG_IGN;
    return sigaction((int)sig, &sa, NULL) == 0 ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jbyteArray JNICALL Java_org_droidlinux_app_runtime_ThreadSignals_nativeGetAffinity(
    JNIEnv *env,
    jclass clazz,
    jint pid
) {
    (void)clazz;
    if (pid < 0) return NULL;

    unsigned char buf[128];
    memset(buf, 0, sizeof(buf));
    long rc = syscall(SYS_sched_getaffinity, (pid_t)pid, sizeof(buf), buf);
    if (rc <= 0 || rc > (long)sizeof(buf)) return NULL;

    jbyteArray out = (*env)->NewByteArray(env, (jsize)rc);
    if (out == NULL) return NULL;
    (*env)->SetByteArrayRegion(env, out, 0, (jsize)rc, (const jbyte *)buf);
    return out;
}

JNIEXPORT jboolean JNICALL Java_org_droidlinux_app_runtime_ThreadSignals_nativeSetAffinity(
    JNIEnv *env,
    jclass clazz,
    jbyteArray mask_array
) {
    (void)clazz;
    if (mask_array == NULL) return JNI_FALSE;

    jsize len = (*env)->GetArrayLength(env, mask_array);
    if (len <= 0 || len > 1024) return JNI_FALSE;

    jbyte *bytes = (*env)->GetByteArrayElements(env, mask_array, NULL);
    if (bytes == NULL) return JNI_FALSE;

    long rc = syscall(SYS_sched_setaffinity, 0, (size_t)len, bytes);
    (*env)->ReleaseByteArrayElements(env, mask_array, bytes, JNI_ABORT);
    return rc == 0 ? JNI_TRUE : JNI_FALSE;
}
