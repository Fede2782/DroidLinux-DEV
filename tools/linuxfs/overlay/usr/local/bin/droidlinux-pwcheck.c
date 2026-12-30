/*
 * DroidLinux - /etc/shadow password verifier helper (droidlinux-pwcheck).
 * Reads a candidate password line from stdin and verifies it against /etc/shadow
 * using libcrypt's crypt_r() (supporting yescrypt $y$, SHA-512 $6$, etc.).
 *
 * Build (guest arm64 glibc):
 *   aarch64-linux-gnu-gcc -O2 -Wall -Wextra -Wl,-z,max-page-size=16384 \
 *       -o droidlinux-pwcheck droidlinux-pwcheck.c -lcrypt
 *
 * Copyright (C) 2026 DroidLinux Contributors
 * Licensed under the GNU General Public License v3.0 or later (GPL-3.0-or-later).
 */

#define _GNU_SOURCE
#include <crypt.h>
#include <errno.h>
#include <shadow.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int ct_equals(const char *a, const char *b) {
    if (!a || !b) return 0;
    size_t la = strlen(a);
    size_t lb = strlen(b);
    if (la != lb || la == 0) return 0;
    unsigned char diff = 0;
    for (size_t i = 0; i < la; i++) {
        diff |= (unsigned char)(a[i] ^ b[i]);
    }
    return diff == 0;
}

static void secure_zero(void *ptr, size_t len) {
    volatile unsigned char *p = (volatile unsigned char *)ptr;
    while (len--) *p++ = 0;
}

int main(int argc, char **argv) {
    if (argc != 2 || !argv[1] || !argv[1][0]) {
        fprintf(stderr, "usage: droidlinux-pwcheck <username>\n");
        return 2;
    }

    char password[1024];
    if (!fgets(password, sizeof(password), stdin)) {
        return 1;
    }
    size_t plen = strlen(password);
    while (plen > 0 && (password[plen - 1] == '\n' || password[plen - 1] == '\r')) {
        password[--plen] = '\0';
    }

    struct spwd sp;
    struct spwd *res = NULL;
    char spbuf[2048];
    if (getspnam_r(argv[1], &sp, spbuf, sizeof(spbuf), &res) != 0 || !res || !res->sp_pwdp) {
        secure_zero(password, sizeof(password));
        return 1;
    }

    const char *stored = res->sp_pwdp;
    if (stored[0] == '\0' || stored[0] == '!' || stored[0] == '*') {
        secure_zero(password, sizeof(password));
        return 1;
    }

    struct crypt_data cdata;
    memset(&cdata, 0, sizeof(cdata));
    char *computed = crypt_r(password, stored, &cdata);
    int ok = (computed != NULL) && ct_equals(computed, stored);

    secure_zero(password, sizeof(password));
    secure_zero(&cdata, sizeof(cdata));
    secure_zero(spbuf, sizeof(spbuf));
    return ok ? 0 : 1;
}
