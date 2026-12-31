// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
// Adapted from Termux terminal-view (https://github.com/termux/termux-app),
// Copyright (C) Fredrik Fornwall & Termux contributors, and DroidDeck.
//
// Rebuilt natively with NDK r27 and -Wl,-z,max-page-size=16384 so the PTY JNI
// library satisfies Android 15-17 16 KiB ELF alignment requirements.

#define _GNU_SOURCE
#include <dirent.h>
#include <fcntl.h>
#include <jni.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#define DL_UNUSED(x) x __attribute__((__unused__))

static int throw_runtime_exception(JNIEnv *env, const char *message) {
    jclass ex_class = (*env)->FindClass(env, "java/lang/RuntimeException");
    if (ex_class != NULL) {
        (*env)->ThrowNew(env, ex_class, message);
    }
    return -1;
}

// Allocate a PTY master/slave pair, configure UTF-8 mode and window size, and fork+exec.
static int create_pty_subprocess(
    JNIEnv *env,
    const char *cmd,
    const char *cwd,
    char *const argv[],
    char **envp,
    int *pid_out,
    jint rows,
    jint columns
) {
    int ptm = open("/dev/ptmx", O_RDWR | O_CLOEXEC);
    if (ptm < 0) return throw_runtime_exception(env, "Cannot open /dev/ptmx");

    char devname[64];
    if (grantpt(ptm) != 0 || unlockpt(ptm) != 0 || ptsname_r(ptm, devname, sizeof(devname)) != 0) {
        close(ptm);
        return throw_runtime_exception(env, "Cannot configure PTY slave on /dev/ptmx");
    }

    struct termios tios;
    if (tcgetattr(ptm, &tios) == 0) {
        tios.c_iflag |= IUTF8;
        tios.c_iflag &= ~(IXON | IXOFF);
        tcsetattr(ptm, TCSANOW, &tios);
    }

    struct winsize ws = {
        .ws_row = (unsigned short)rows,
        .ws_col = (unsigned short)columns,
    };
    ioctl(ptm, TIOCSWINSZ, &ws);

    pid_t pid = fork();
    if (pid < 0) {
        close(ptm);
        return throw_runtime_exception(env, "fork() failed while creating terminal session");
    }
    if (pid > 0) {
        *pid_out = (int)pid;
        return ptm;
    }

    // Child process: reset signal mask, attach to new session & PTY slave, close extra FDs.
    sigset_t all_signals;
    sigfillset(&all_signals);
    sigprocmask(SIG_UNBLOCK, &all_signals, NULL);

    close(ptm);
    setsid();

    int pts = open(devname, O_RDWR);
    if (pts < 0) _exit(126);

    dup2(pts, STDIN_FILENO);
    dup2(pts, STDOUT_FILENO);
    dup2(pts, STDERR_FILENO);

    DIR *fd_dir = opendir("/proc/self/fd");
    if (fd_dir != NULL) {
        int dir_fd = dirfd(fd_dir);
        struct dirent *entry;
        while ((entry = readdir(fd_dir)) != NULL) {
            int fd = atoi(entry->d_name);
            if (fd > STDERR_FILENO && fd != dir_fd) {
                close(fd);
            }
        }
        closedir(fd_dir);
    }

    clearenv();
    if (envp != NULL) {
        for (; *envp != NULL; ++envp) {
            putenv(*envp);
        }
    }

    if (cwd != NULL && cwd[0] != '\0' && chdir(cwd) != 0) {
        perror("chdir");
        fflush(stderr);
    }

    execvp(cmd, argv);
    perror("execvp");
    _exit(127);
}

JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_createSubprocess(
    JNIEnv *env,
    jclass DL_UNUSED(clazz),
    jstring cmd,
    jstring cwd,
    jobjectArray args,
    jobjectArray env_vars,
    jintArray process_id_array,
    jint rows,
    jint columns
) {
    jsize argc = args ? (*env)->GetArrayLength(env, args) : 0;
    char **argv = NULL;
    if (argc > 0) {
        argv = (char **)calloc((size_t)argc + 1, sizeof(char *));
        if (!argv) return throw_runtime_exception(env, "Out of memory allocating argv");
        for (int i = 0; i < argc; i++) {
            jstring item = (jstring)(*env)->GetObjectArrayElement(env, args, i);
            const char *utf8 = (*env)->GetStringUTFChars(env, item, NULL);
            if (!utf8) {
                (*env)->DeleteLocalRef(env, item);
                for (int j = 0; j < i; j++) free(argv[j]);
                free(argv);
                return throw_runtime_exception(env, "GetStringUTFChars failed for argv");
            }
            argv[i] = strdup(utf8);
            (*env)->ReleaseStringUTFChars(env, item, utf8);
            (*env)->DeleteLocalRef(env, item);
        }
    }

    jsize envc = env_vars ? (*env)->GetArrayLength(env, env_vars) : 0;
    char **envp = NULL;
    if (envc > 0) {
        envp = (char **)calloc((size_t)envc + 1, sizeof(char *));
        if (!envp) {
            if (argv) {
                for (int i = 0; i < argc; i++) free(argv[i]);
                free(argv);
            }
            return throw_runtime_exception(env, "Out of memory allocating envp");
        }
        for (int i = 0; i < envc; i++) {
            jstring item = (jstring)(*env)->GetObjectArrayElement(env, env_vars, i);
            const char *utf8 = (*env)->GetStringUTFChars(env, item, NULL);
            if (!utf8) {
                (*env)->DeleteLocalRef(env, item);
                for (int j = 0; j < i; j++) free(envp[j]);
                free(envp);
                if (argv) {
                    for (int j = 0; j < argc; j++) free(argv[j]);
                    free(argv);
                }
                return throw_runtime_exception(env, "GetStringUTFChars failed for envp");
            }
            envp[i] = strdup(utf8);
            (*env)->ReleaseStringUTFChars(env, item, utf8);
            (*env)->DeleteLocalRef(env, item);
        }
    }

    int proc_id = 0;
    const char *cmd_utf8 = (*env)->GetStringUTFChars(env, cmd, NULL);
    const char *cwd_utf8 = (*env)->GetStringUTFChars(env, cwd, NULL);
    int ptm = create_pty_subprocess(env, cmd_utf8, cwd_utf8, argv, envp, &proc_id, rows, columns);
    (*env)->ReleaseStringUTFChars(env, cmd, cmd_utf8);
    (*env)->ReleaseStringUTFChars(env, cwd, cwd_utf8);

    if (argv) {
        for (int i = 0; i < argc; i++) free(argv[i]);
        free(argv);
    }
    if (envp) {
        for (int i = 0; i < envc; i++) free(envp[i]);
        free(envp);
    }

    if (ptm >= 0 && process_id_array != NULL) {
        jint *pid_ptr = (jint *)(*env)->GetPrimitiveArrayCritical(env, process_id_array, NULL);
        if (!pid_ptr) {
            close(ptm);
            return throw_runtime_exception(env, "Failed to update processIdArray");
        }
        *pid_ptr = proc_id;
        (*env)->ReleasePrimitiveArrayCritical(env, process_id_array, pid_ptr, 0);
    }
    return ptm;
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_setPtyWindowSize(
    JNIEnv *DL_UNUSED(env),
    jclass DL_UNUSED(clazz),
    jint fd,
    jint rows,
    jint cols
) {
    struct winsize ws = {
        .ws_row = (unsigned short)rows,
        .ws_col = (unsigned short)cols,
    };
    ioctl(fd, TIOCSWINSZ, &ws);
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_setPtyUTF8Mode(
    JNIEnv *DL_UNUSED(env),
    jclass DL_UNUSED(clazz),
    jint fd
) {
    struct termios tios;
    if (tcgetattr(fd, &tios) == 0 && (tios.c_iflag & IUTF8) == 0) {
        tios.c_iflag |= IUTF8;
        tcsetattr(fd, TCSANOW, &tios);
    }
}

JNIEXPORT jint JNICALL Java_com_termux_terminal_JNI_waitFor(
    JNIEnv *DL_UNUSED(env),
    jclass DL_UNUSED(clazz),
    jint pid
) {
    int status = 0;
    waitpid(pid, &status, 0);
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return -WTERMSIG(status);
    return 0;
}

JNIEXPORT void JNICALL Java_com_termux_terminal_JNI_close(
    JNIEnv *DL_UNUSED(env),
    jclass DL_UNUSED(clazz),
    jint fd
) {
    close(fd);
}
