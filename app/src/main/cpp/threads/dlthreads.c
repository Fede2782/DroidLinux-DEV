// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
//
// libdlthreads.so: Native JNI helper for:
//   1. GuestWorker pre-exec signal and CPU affinity hygiene (ignoring Android
//      profiler signal 36 and inheriting caller affinity).
//   2. RootSpawner direct-FD process spawning (fork + dup2 + execve) so
//      elevated commands launched via `sudo` / `droidlinux-root` directly
//      inherit the caller's `/dev/pts/N` PTY descriptors (`isatty(0/1/2) == 1`)
//      without Java ProcessBuilder pipes or SELinux-blocked `/proc/self/fd` reopens.

#define _GNU_SOURCE
#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <sched.h>
#include <signal.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <sys/syscall.h>
#include <sys/wait.h>
#include <unistd.h>

#ifndef SYS_close_range
#define SYS_close_range 436
#endif

struct linux_dirent64_raw {
    uint64_t d_ino;
    int64_t d_off;
    unsigned short d_reclen;
    unsigned char d_type;
    char d_name[];
};

static char **copy_java_string_array(JNIEnv *env, jobjectArray arr) {
    jsize len = arr ? (*env)->GetArrayLength(env, arr) : 0;
    char **out = (char **)calloc((size_t)len + 1, sizeof(char *));
    if (!out) return NULL;
    for (jsize i = 0; i < len; i++) {
        jstring item = (jstring)(*env)->GetObjectArrayElement(env, arr, i);
        if (!item) {
            out[i] = strdup("");
            continue;
        }
        const char *utf8 = (*env)->GetStringUTFChars(env, item, NULL);
        out[i] = utf8 ? strdup(utf8) : strdup("");
        if (utf8) (*env)->ReleaseStringUTFChars(env, item, utf8);
        (*env)->DeleteLocalRef(env, item);
        if (!out[i]) {
            for (jsize j = 0; j < i; j++) free(out[j]);
            free(out);
            return NULL;
        }
    }
    return out;
}

static void free_string_array(char **arr) {
    if (!arr) return;
    for (size_t i = 0; arr[i] != NULL; i++) free(arr[i]);
    free(arr);
}

// Async-signal-safe FD cleanup (no malloc / opendir after fork in a multi-threaded JVM).
static void close_fds_above_stderr(void) {
    if (syscall(SYS_close_range, 3U, ~0U, 0U) == 0) {
        return;
    }

    int dir_fd = open("/proc/self/fd", O_RDONLY | O_DIRECTORY | O_CLOEXEC);
    if (dir_fd < 0) {
        for (int fd = 3; fd < 1024; fd++) close(fd);
        return;
    }

    char buf[4096];
    for (;;) {
        long nread = syscall(SYS_getdents64, dir_fd, buf, sizeof(buf));
        if (nread <= 0) break;
        for (long pos = 0; pos < nread; ) {
            const struct linux_dirent64_raw *de = (const struct linux_dirent64_raw *)(buf + pos);
            const char *name = de->d_name;
            if (name[0] >= '0' && name[0] <= '9') {
                int fd = 0;
                int valid = 1;
                for (size_t i = 0; name[i] != '\0'; i++) {
                    if (name[i] < '0' || name[i] > '9') {
                        valid = 0;
                        break;
                    }
                    fd = fd * 10 + (name[i] - '0');
                }
                if (valid && fd > STDERR_FILENO && fd != dir_fd) {
                    close(fd);
                }
            }
            pos += de->d_reclen;
        }
    }
    close(dir_fd);
}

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

// Spawn argv[0] with envp and cwd, binding stdin/stdout/stderr directly to the given open FDs.
JNIEXPORT jint JNICALL Java_org_droidlinux_app_runtime_ThreadSignals_nativeSpawnWithFds(
    JNIEnv *env,
    jclass clazz,
    jobjectArray argv_arr,
    jobjectArray envp_arr,
    jstring cwd_str,
    jint fd_in,
    jint fd_out,
    jint fd_err
) {
    (void)clazz;
    char **argv = copy_java_string_array(env, argv_arr);
    if (!argv || !argv[0]) {
        free_string_array(argv);
        return -1;
    }
    char **envp = copy_java_string_array(env, envp_arr);
    if (!envp) {
        free_string_array(argv);
        return -1;
    }

    char *cwd = NULL;
    if (cwd_str != NULL) {
        const char *utf8 = (*env)->GetStringUTFChars(env, cwd_str, NULL);
        if (utf8) {
            cwd = strdup(utf8);
            (*env)->ReleaseStringUTFChars(env, cwd_str, utf8);
        }
    }

    pid_t pid = fork();
    if (pid == 0) {
        // Child process: unblock inherited signals and ignore Android profiler signal 36.
        sigset_t all_sigs;
        sigfillset(&all_sigs);
        sigprocmask(SIG_UNBLOCK, &all_sigs, NULL);
        signal(SIGPIPE, SIG_DFL);
        struct sigaction ign;
        memset(&ign, 0, sizeof(ign));
        ign.sa_handler = SIG_IGN;
        sigaction(36, &ign, NULL);

        // Stage incoming FDs above 2 so dup2() onto 0/1/2 cannot clobber another incoming FD.
        int src[3] = { (int)fd_in, (int)fd_out, (int)fd_err };
        int staged[3] = { -1, -1, -1 };
        for (int i = 0; i < 3; i++) {
            if (src[i] >= 0) {
                staged[i] = fcntl(src[i], F_DUPFD_CLOEXEC, 10);
            }
        }
        int devnull = -1;
        for (int i = 0; i < 3; i++) {
            int target_src = staged[i];
            if (target_src < 0) {
                if (devnull < 0) devnull = open("/dev/null", O_RDWR | O_CLOEXEC);
                target_src = devnull;
            }
            if (target_src >= 0) {
                dup2(target_src, i);
                fcntl(i, F_SETFD, 0);
            }
        }

        close_fds_above_stderr();
        if (cwd && cwd[0] != '\0') {
            (void)chdir(cwd);
        }
        execve(argv[0], argv, envp);
        _exit(127);
    }

    free_string_array(argv);
    free_string_array(envp);
    free(cwd);
    return (jint)pid;
}

JNIEXPORT jint JNICALL Java_org_droidlinux_app_runtime_ThreadSignals_nativeWaitPid(
    JNIEnv *env,
    jclass clazz,
    jint pid
) {
    (void)env;
    (void)clazz;
    if (pid <= 0) return 1;
    int status = 0;
    while (waitpid((pid_t)pid, &status, 0) < 0) {
        if (errno == EINTR) continue;
        return 1;
    }
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return 1;
}
