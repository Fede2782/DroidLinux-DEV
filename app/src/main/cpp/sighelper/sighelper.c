/*
 * DroidLinux - Signal & thread affinity JNI helpers (libsighelper.so).
 *
 * Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
 * app/src/main/cpp/sdnative/sdnative.c, Copyright (C) 2026 DroidDeck contributors.
 * Modified for DroidLinux, Copyright (C) 2026 DroidLinux Contributors.
 *
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

#define _GNU_SOURCE
#include <errno.h>
#include <jni.h>
#include <sched.h>
#include <signal.h>
#include <stdint.h>
#include <string.h>
#include <sys/syscall.h>
#include <unistd.h>

JNIEXPORT jint JNICALL
Java_org_droidlinux_app_runtime_ThreadSignals_tgkill(JNIEnv *env, jclass clazz, jint tgid, jint tid, jint sig) {
    (void)env;
    (void)clazz;
    return syscall(SYS_tgkill, tgid, tid, sig) == 0 ? 0 : errno;
}

JNIEXPORT jint JNICALL
Java_org_droidlinux_app_runtime_ThreadSignals_ignoreSignal(JNIEnv *env, jclass clazz, jint sig) {
    (void)env;
    (void)clazz;
    if (sig <= 0 || sig > 64 || sig == SIGKILL || sig == SIGSTOP) return EINVAL;
#if defined(__aarch64__) || defined(__x86_64__)
    /*
     * Bypass Bionic's sigaction wrapper (which rejects Android's reserved RT profiler
     * signal 36) so the kernel disposition is SIG_IGN across the following execve().
     */
    struct {
        void (*handler)(int);
        unsigned long flags;
        void (*restorer)(void);
        uint64_t mask;
    } ksa = { SIG_IGN, 0, NULL, 0 };
    return syscall(SYS_rt_sigaction, sig, &ksa, NULL, sizeof(ksa.mask)) == 0 ? 0 : errno;
#else
    struct sigaction sa;
    memset(&sa, 0, sizeof(sa));
    sa.sa_handler = SIG_IGN;
    return sigaction(sig, &sa, NULL) == 0 ? 0 : errno;
#endif
}

JNIEXPORT jint JNICALL
Java_org_droidlinux_app_runtime_ThreadSignals_setAffinity(JNIEnv *env, jclass clazz, jbyteArray mask) {
    (void)clazz;
    if (!mask) return EINVAL;
    jsize len = (*env)->GetArrayLength(env, mask);
    if (len <= 0 || len > 128) return EINVAL;
    jbyte buf[128];
    (*env)->GetByteArrayRegion(env, mask, 0, len, buf);
    return syscall(SYS_sched_setaffinity, 0, (size_t)len, buf) == 0 ? 0 : errno;
}
