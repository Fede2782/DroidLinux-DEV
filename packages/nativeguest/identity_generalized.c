// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
// Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
// Copyright (C) 2026 DroidDeck contributors, and cortex (https://github.com/ssfuisu/cortex),
// Copyright (C) ssfuisu / cortex contributors (Apache-2.0).
//
// Generalized identity hook for libddnatv-hook.so (Milestone 1).
//
// Key DroidLinux enhancement over upstream DroidDeck:
//   - Never hardcodes user "deck" or home "/root".
//   - Reads the configured real non-root Linux account from environment variables
//     (DL_USER, DL_HOME, DL_GECOS) or /etc/droidlinux/user.conf.
//   - Enumerates all supplementary group memberships from $DDNATV_ROOT/etc/group
//     in getgroups(), __getgroups_chk(), and getgrouplist() so `id`, `groups`,
//     audio/video/render/sudo group checks, and KDE/Wayland tools behave like a
//     standard Ubuntu desktop user.
//   - Preserves shadow password locking (lckpwdf/ulckpwdf) and /etc/shadow lookup.

#ifndef DDNATV_HOST_TEST

uid_t getuid(void)  { return presented_uid(); }
uid_t geteuid(void) { return presented_uid(); }
gid_t getgid(void)  { return presented_gid(); }
gid_t getegid(void) { return presented_gid(); }

static int set_own_ids(int group, uint32_t a, uint32_t b, uint32_t c) {
    if (may_set_ids(group, a, b, c)) return 0;
    errno = EPERM;
    return -1;
}

int setuid(uid_t uid) { return set_own_ids(0, uid, -1, -1); }
int seteuid(uid_t uid) { return set_own_ids(0, uid, -1, -1); }
int setgid(gid_t gid) { return set_own_ids(1, gid, -1, -1); }
int setegid(gid_t gid) { return set_own_ids(1, gid, -1, -1); }
int setreuid(uid_t ruid, uid_t euid) { return set_own_ids(0, ruid, euid, -1); }
int setregid(gid_t rgid, gid_t egid) { return set_own_ids(1, rgid, egid, -1); }
int setresuid(uid_t ruid, uid_t euid, uid_t suid) { return set_own_ids(0, ruid, euid, suid); }
int setresgid(gid_t rgid, gid_t egid, gid_t sgid) { return set_own_ids(1, rgid, egid, sgid); }

struct dl_user_identity {
    char username[64];
    char home[256];
    char gecos[128];
    char shell[64];
};

// Resolve configured user identity from DL_USER/DL_HOME/DL_GECOS or /etc/droidlinux/user.conf.
static void dl_resolve_user_identity(struct dl_user_identity *out) {
    snprintf(out->username, sizeof(out->username), "user");
    snprintf(out->home, sizeof(out->home), "/home/user");
    snprintf(out->gecos, sizeof(out->gecos), "DroidLinux User");
    snprintf(out->shell, sizeof(out->shell), "/bin/bash");

    // 1. Read /etc/droidlinux/user.conf inside the guest rootfs when present.
    char conf_path_buf[PATH_MAX];
    const char *conf_path = rewrite_path("/etc/droidlinux/user.conf", conf_path_buf, sizeof(conf_path_buf));
    static int (*orig_open)(const char *, int, ...) = NULL;
    if (!orig_open) orig_open = (int (*)(const char *, int, ...))dlsym(RTLD_NEXT, "open");
    if (orig_open && conf_path) {
        int fd = orig_open(conf_path, O_RDONLY | O_CLOEXEC);
        if (fd >= 0) {
            char buf[1024];
            ssize_t n = read(fd, buf, sizeof(buf) - 1);
            close(fd);
            if (n > 0) {
                buf[n] = '\0';
                char *line = buf;
                while (*line) {
                    char *nl = strchr(line, '\n');
                    if (nl) *nl = '\0';
                    if (strncmp(line, "username=", 9) == 0 && line[9]) {
                        snprintf(out->username, sizeof(out->username), "%s", line + 9);
                    } else if (strncmp(line, "home=", 5) == 0 && line[5]) {
                        snprintf(out->home, sizeof(out->home), "%s", line + 5);
                    } else if (strncmp(line, "gecos=", 6) == 0 && line[6]) {
                        snprintf(out->gecos, sizeof(out->gecos), "%s", line + 6);
                    } else if (strncmp(line, "shell=", 6) == 0 && line[6]) {
                        snprintf(out->shell, sizeof(out->shell), "%s", line + 6);
                    }
                    if (!nl) break;
                    line = nl + 1;
                }
            }
        }
    }

    // 2. Allow explicit environment variables to take precedence.
    const char *env_user = getenv("DL_USER");
    const char *env_home = getenv("DL_HOME");
    const char *env_gecos = getenv("DL_GECOS");
    if (env_user && env_user[0]) {
        snprintf(out->username, sizeof(out->username), "%s", env_user);
        if (!env_home || !env_home[0]) {
            snprintf(out->home, sizeof(out->home), "/home/%s", env_user);
        }
    }
    if (env_home && env_home[0]) {
        snprintf(out->home, sizeof(out->home), "%s", env_home);
    }
    if (env_gecos && env_gecos[0]) {
        snprintf(out->gecos, sizeof(out->gecos), "%s", env_gecos);
    }
}

// Collect primary + supplementary GIDs for username by streaming $DDNATV_ROOT/etc/group line-by-line.
static int dl_collect_user_groups(const char *username, gid_t primary_gid, gid_t *out, int cap) {
    int count = 0;
    if (cap > 0 && out) out[0] = primary_gid;
    count = 1;

    if (!username || !username[0]) return count;

    char path_buf[PATH_MAX];
    const char *grp_path = rewrite_path("/etc/group", path_buf, sizeof(path_buf));
    static int (*orig_open)(const char *, int, ...) = NULL;
    if (!orig_open) orig_open = (int (*)(const char *, int, ...))dlsym(RTLD_NEXT, "open");
    int fd = (orig_open && grp_path) ? orig_open(grp_path, O_RDONLY | O_CLOEXEC) : -1;
    if (fd < 0) return count;

    FILE *f = fdopen(fd, "r");
    if (!f) {
        close(fd);
        return count;
    }

    char line[4096];
    while (fgets(line, sizeof(line), f)) {
        line[strcspn(line, "\r\n")] = '\0';

        // Format: name:pass:gid:member1,member2,...
        char *c1 = strchr(line, ':');
        char *c2 = c1 ? strchr(c1 + 1, ':') : NULL;
        char *c3 = c2 ? strchr(c2 + 1, ':') : NULL;
        if (c1 && c2 && c3) {
            gid_t ggid = (gid_t)strtoul(c2 + 1, NULL, 10);
            char *tok = c3 + 1;
            int is_member = 0;
            while (tok && *tok) {
                char *comma = strchr(tok, ',');
                if (comma) *comma = '\0';
                if (strcmp(tok, username) == 0) {
                    is_member = 1;
                    break;
                }
                tok = comma ? comma + 1 : NULL;
            }
            if (is_member && ggid != primary_gid) {
                int dup = 0;
                for (int i = 0; i < count && i < cap && out; i++) {
                    if (out[i] == ggid) {
                        dup = 1;
                        break;
                    }
                }
                if (!dup) {
                    if (count < cap && out) out[count] = ggid;
                    count++;
                }
            }
        }
    }
    fclose(f);
    return count;
}

int getgroups(int size, gid_t list[]) {
    if (size < 0) {
        errno = EINVAL;
        return -1;
    }
    if (!app_user_mode()) {
        if (size > 0 && list != NULL) list[0] = 0;
        return 1;
    }
    struct dl_user_identity ident;
    dl_resolve_user_identity(&ident);
    gid_t primary = app_gid_now();
    int total = dl_collect_user_groups(ident.username, primary, size > 0 ? list : NULL, size);
    if (size > 0 && total > size) {
        errno = EINVAL;
        return -1;
    }
    return total;
}

extern void __chk_fail(void) __attribute__((__noreturn__));
int __getgroups_chk(int size, gid_t list[], size_t listlen) {
    if (size > 0 && (size_t)size * sizeof(gid_t) > listlen) __chk_fail();
    return getgroups(size, list);
}

int setgroups(size_t size, const gid_t *list) {
    (void)size;
    (void)list;
    if (!app_user_mode()) return 0;
    errno = EPERM;
    return -1;
}

int initgroups(const char *user, gid_t group) {
    (void)user;
    return setgroups(1, &group);
}

int getgrouplist(const char *user, gid_t group, gid_t *groups, int *ngroups) {
    if (!ngroups) {
        errno = EINVAL;
        return -1;
    }
    int cap = *ngroups > 0 ? *ngroups : 0;
    int total = dl_collect_user_groups(user, group, groups, cap);
    *ngroups = total;
    return (total <= cap) ? total : -1;
}

int uname(struct utsname *buf) {
    static int (*orig_uname)(struct utsname *) = NULL;
    if (!orig_uname) orig_uname = (int (*)(struct utsname *))dlsym(RTLD_NEXT, "uname");
    int ret = orig_uname ? orig_uname(buf) : -1;
    if (ret == 0 && buf && g_hostname[0]) {
        ddnatv_copy_cstr(buf->nodename, sizeof(buf->nodename), g_hostname);
        ddnatv_copy_cstr(buf->domainname, sizeof(buf->domainname), "localdomain");
    }
    return ret;
}

int gethostname(char *name, size_t len) {
    static int (*orig_gethostname)(char *, size_t) = NULL;
    if (!orig_gethostname) orig_gethostname = (int (*)(char *, size_t))dlsym(RTLD_NEXT, "gethostname");
    if (!g_hostname[0]) return orig_gethostname ? orig_gethostname(name, len) : -1;
    size_t n = strlen(g_hostname) + 1;
    if (!name || n > len) {
        if (name && len) memcpy(name, g_hostname, len);
        errno = ENAMETOOLONG;
        return -1;
    }
    memcpy(name, g_hostname, n);
    return 0;
}

#endif /* !DDNATV_HOST_TEST */

static uid_t real_uid(void) {
#ifdef DDNATV_HOST_TEST
    return 10000;
#else
    static uid_t (*orig_getuid)(void) = NULL;
    if (!orig_getuid) orig_getuid = (uid_t (*)(void))dlsym(RTLD_NEXT, "getuid");
    return orig_getuid ? orig_getuid() : 0;
#endif
}

static gid_t real_gid(void) {
#ifdef DDNATV_HOST_TEST
    return 10000;
#else
    static gid_t (*orig_getgid)(void) = NULL;
    if (!orig_getgid) orig_getgid = (gid_t (*)(void))dlsym(RTLD_NEXT, "getgid");
    return orig_getgid ? orig_getgid() : 0;
#endif
}

#define DDNATV_NSS_SYM(name) name
#define DDNATV_SHADOW_SYM(name) name

// Shadow lock interception: Android's host /etc is read-only, so redirect /etc/.pwd.lock into rootfs.
static int g_pwd_lock_fd = -1;
static pthread_mutex_t g_pwd_lock_mutex = PTHREAD_MUTEX_INITIALIZER;

int DDNATV_SHADOW_SYM(lckpwdf)(void) {
#ifndef DDNATV_HOST_TEST
    init_ddnatv_hook();
    pthread_mutex_lock(&g_pwd_lock_mutex);
    if (g_pwd_lock_fd != -1) {
        pthread_mutex_unlock(&g_pwd_lock_mutex);
        return 0;
    }
    char buf[PATH_MAX];
    const char *target = rewrite_path("/etc/.pwd.lock", buf, sizeof(buf));
    static int (*orig_open)(const char *, int, ...) = NULL;
    if (!orig_open) orig_open = (int (*)(const char *, int, ...))dlsym(RTLD_NEXT, "open");
    if (orig_open && target) {
        g_pwd_lock_fd = orig_open(target, O_WRONLY | O_CREAT | O_CLOEXEC, 0600);
        if (g_pwd_lock_fd >= 0) {
            struct flock fl;
            memset(&fl, 0, sizeof(fl));
            fl.l_type = F_WRLCK;
            fl.l_whence = SEEK_SET;
            if (fcntl(g_pwd_lock_fd, F_SETLK, &fl) != 0) {
                int saved = errno;
                close(g_pwd_lock_fd);
                g_pwd_lock_fd = -1;
                pthread_mutex_unlock(&g_pwd_lock_mutex);
                errno = saved;
                return -1;
            }
        }
    }
    if (g_pwd_lock_fd < 0) g_pwd_lock_fd = -2;
    pthread_mutex_unlock(&g_pwd_lock_mutex);
#endif
    return 0;
}

int DDNATV_SHADOW_SYM(ulckpwdf)(void) {
#ifndef DDNATV_HOST_TEST
    pthread_mutex_lock(&g_pwd_lock_mutex);
    if (g_pwd_lock_fd >= 0) close(g_pwd_lock_fd);
    g_pwd_lock_fd = -1;
    pthread_mutex_unlock(&g_pwd_lock_mutex);
#endif
    return 0;
}

// Serve the configured DroidLinux non-root user when running in app user mode.
static int app_user_passwd(const char *name, uid_t uid, int by_name, struct passwd *pwd, char *buf, size_t buflen) {
    if (!app_user_mode()) return ENOENT;
    struct dl_user_identity ident;
    dl_resolve_user_identity(&ident);

    if (by_name) {
        if (!name || strcmp(name, ident.username) != 0) return ENOENT;
    } else {
        if (uid != app_uid_now()) return ENOENT;
    }

    const char *fields[5] = { ident.username, "x", ident.gecos, ident.home, ident.shell };
    size_t needed = 0;
    for (int i = 0; i < 5; i++) needed += strlen(fields[i]) + 1;
    if (!pwd || !buf || needed > buflen) return ERANGE;

    char *out[5];
    char *cursor = buf;
    for (int i = 0; i < 5; i++) {
        size_t len = strlen(fields[i]) + 1;
        memcpy(cursor, fields[i], len);
        out[i] = cursor;
        cursor += len;
    }

    pwd->pw_name = out[0];
    pwd->pw_passwd = out[1];
    pwd->pw_gecos = out[2];
    pwd->pw_dir = out[3];
    pwd->pw_shell = out[4];
    pwd->pw_uid = app_uid_now();
    pwd->pw_gid = app_gid_now();
    return 0;
}

static int app_user_group(const char *name, gid_t gid, int by_name, struct group *grp, char *buf, size_t buflen) {
    if (!app_user_mode()) return ENOENT;
    struct dl_user_identity ident;
    dl_resolve_user_identity(&ident);

    if (by_name) {
        if (!name || strcmp(name, ident.username) != 0) return ENOENT;
    } else {
        if (gid != app_gid_now()) return ENOENT;
    }

    size_t name_len = strlen(ident.username) + 1;
    size_t ptr_bytes = 2 * sizeof(char *);
    if (!grp || !buf || ptr_bytes + name_len + 2 > buflen) return ERANGE;

    char **members = (char **)buf;
    char *cursor = buf + ptr_bytes;
    memcpy(cursor, ident.username, name_len);
    grp->gr_name = cursor;
    cursor += name_len;
    memcpy(cursor, "x", 2);
    grp->gr_passwd = cursor;
    members[0] = NULL;
    grp->gr_mem = members;
    grp->gr_gid = app_gid_now();
    return 0;
}

// Lookup /etc/group inside $DDNATV_ROOT.
static int ddnatv_lookup_group(const char *search_name, gid_t search_gid, int by_name,
                               struct group *grp, char *buf, size_t buflen) {
    if (!grp || !buf || buflen < 64) return ERANGE;

    int found = 0;
    char found_name[64] = {0};
    char found_pass[32] = {0};
    gid_t found_gid = 0;
    char found_members[512] = {0};

#ifndef DDNATV_HOST_TEST
    char path_buf[PATH_MAX];
    const char *grp_path = rewrite_path("/etc/group", path_buf, sizeof(path_buf));
    static int (*orig_open)(const char *, int, ...) = NULL;
    if (!orig_open) orig_open = (int (*)(const char *, int, ...))dlsym(RTLD_NEXT, "open");
    int fd = (orig_open && grp_path) ? orig_open(grp_path, O_RDONLY | O_CLOEXEC) : -1;
    if (fd >= 0) {
        FILE *f = fdopen(fd, "r");
        if (!f) {
            close(fd);
        } else {
            char line[4096];
            while (!found && fgets(line, sizeof(line), f)) {
                line[strcspn(line, "\r\n")] = '\0';
                char *p1 = strchr(line, ':');
                char *p2 = p1 ? strchr(p1 + 1, ':') : NULL;
                char *p3 = p2 ? strchr(p2 + 1, ':') : NULL;
                if (p1 && p2 && p3) {
                    *p1 = '\0';
                    *p2 = '\0';
                    *p3 = '\0';
                    gid_t ggid = (gid_t)strtoul(p2 + 1, NULL, 10);
                    if ((by_name && search_name && strcmp(line, search_name) == 0) ||
                        (!by_name && ggid == search_gid)) {
                        snprintf(found_name, sizeof(found_name), "%s", line);
                        snprintf(found_pass, sizeof(found_pass), "%s", p1 + 1);
                        found_gid = ggid;
                        snprintf(found_members, sizeof(found_members), "%s", p3 + 1);
                        found = 1;
                    }
                }
            }
            fclose(f);
        }
    }
#endif

    if (!found) {
        if (by_name && search_name && strcmp(search_name, "root") == 0) {
            snprintf(found_name, sizeof(found_name), "root");
            snprintf(found_pass, sizeof(found_pass), "x");
            found_gid = 0;
            found = 1;
        } else if (!by_name && (search_gid == 0 || search_gid == real_gid())) {
            snprintf(found_name, sizeof(found_name), "root");
            snprintf(found_pass, sizeof(found_pass), "x");
            found_gid = search_gid;
            found = 1;
        } else {
            return ENOENT;
        }
    }

    size_t mem_ptr_count = 1;
    for (const char *c = found_members; *c; c++) {
        if (*c == ',') mem_ptr_count++;
    }
    if (found_members[0]) mem_ptr_count++;

    size_t mem_array_bytes = ((mem_ptr_count + 1) * sizeof(char *) + sizeof(void *) - 1) & ~(sizeof(void *) - 1);
    size_t name_len = strlen(found_name) + 1;
    size_t pass_len = strlen(found_pass) + 1;
    size_t mem_str_len = strlen(found_members) + 1;
    if (mem_array_bytes + name_len + pass_len + mem_str_len > buflen) return ERANGE;

    char **mem_array = (char **)buf;
    char *cursor = buf + mem_array_bytes;
    grp->gr_name = cursor;
    memcpy(cursor, found_name, name_len);
    cursor += name_len;
    grp->gr_passwd = cursor;
    memcpy(cursor, found_pass, pass_len);
    cursor += pass_len;
    grp->gr_gid = found_gid;

    size_t idx = 0;
    if (found_members[0]) {
        memcpy(cursor, found_members, mem_str_len);
        char *curr = cursor;
        while (curr && *curr) {
            char *comma = strchr(curr, ',');
            if (comma) *comma = '\0';
            if (*curr) mem_array[idx++] = curr;
            curr = comma ? comma + 1 : NULL;
        }
    }
    mem_array[idx] = NULL;
    grp->gr_mem = mem_array;
    return 0;
}

// Lookup /etc/passwd inside $DDNATV_ROOT.
static int ddnatv_lookup_passwd(const char *search_name, uid_t search_uid, int by_name,
                                struct passwd *pwd, char *buf, size_t buflen) {
    if (!pwd || !buf || buflen < 128) return ERANGE;

    int found = 0;
    char found_name[64] = {0};
    char found_pass[32] = {0};
    uid_t found_uid = 0;
    gid_t found_gid = 0;
    char found_gecos[128] = {0};
    char found_dir[256] = {0};
    char found_shell[64] = {0};

#ifndef DDNATV_HOST_TEST
    char path_buf[PATH_MAX];
    const char *pwd_path = rewrite_path("/etc/passwd", path_buf, sizeof(path_buf));
    static int (*orig_open)(const char *, int, ...) = NULL;
    if (!orig_open) orig_open = (int (*)(const char *, int, ...))dlsym(RTLD_NEXT, "open");
    int fd = (orig_open && pwd_path) ? orig_open(pwd_path, O_RDONLY | O_CLOEXEC) : -1;
    if (fd >= 0) {
        FILE *f = fdopen(fd, "r");
        if (!f) {
            close(fd);
        } else {
            char line[4096];
            while (!found && fgets(line, sizeof(line), f)) {
                line[strcspn(line, "\r\n")] = '\0';
                char *flds[7] = {0};
                char *curr = line;
                int fi = 0;
                while (curr && fi < 7) {
                    flds[fi++] = curr;
                    char *col = strchr(curr, ':');
                    if (col && fi < 7) {
                        *col = '\0';
                        curr = col + 1;
                    } else {
                        break;
                    }
                }
                if (fi >= 7) {
                    uid_t uuid = (uid_t)strtoul(flds[2], NULL, 10);
                    gid_t ugid = (gid_t)strtoul(flds[3], NULL, 10);
                    if ((by_name && search_name && strcmp(flds[0], search_name) == 0) ||
                        (!by_name && uuid == search_uid)) {
                        snprintf(found_name, sizeof(found_name), "%s", flds[0]);
                        snprintf(found_pass, sizeof(found_pass), "%s", flds[1]);
                        found_uid = uuid;
                        found_gid = ugid;
                        snprintf(found_gecos, sizeof(found_gecos), "%s", flds[4]);
                        snprintf(found_dir, sizeof(found_dir), "%s", flds[5]);
                        snprintf(found_shell, sizeof(found_shell), "%s", flds[6]);
                        found = 1;
                    }
                }
            }
            fclose(f);
        }
    }
#endif

    if (!found) {
        if ((by_name && search_name && strcmp(search_name, "root") == 0) ||
            (!by_name && (search_uid == 0 || search_uid == real_uid()))) {
            snprintf(found_name, sizeof(found_name), "root");
            snprintf(found_pass, sizeof(found_pass), "x");
            found_uid = by_name ? 0 : search_uid;
            found_gid = 0;
            snprintf(found_gecos, sizeof(found_gecos), "root");
            snprintf(found_dir, sizeof(found_dir), "/root");
            snprintf(found_shell, sizeof(found_shell), "/bin/bash");
            found = 1;
        } else {
            return ENOENT;
        }
    }

    size_t nl = strlen(found_name) + 1;
    size_t pl = strlen(found_pass) + 1;
    size_t gl = strlen(found_gecos) + 1;
    size_t dl = strlen(found_dir) + 1;
    size_t sl = strlen(found_shell) + 1;
    if (nl + pl + gl + dl + sl > buflen) return ERANGE;

    char *c = buf;
    pwd->pw_name = c;   memcpy(c, found_name, nl);  c += nl;
    pwd->pw_passwd = c; memcpy(c, found_pass, pl);  c += pl;
    pwd->pw_uid = found_uid;
    pwd->pw_gid = found_gid;
    pwd->pw_gecos = c;  memcpy(c, found_gecos, gl); c += gl;
    pwd->pw_dir = c;    memcpy(c, found_dir, dl);   c += dl;
    pwd->pw_shell = c;  memcpy(c, found_shell, sl);
    return 0;
}

#ifndef DDNATV_HOST_TEST
static int ddnatv_lookup_shadow(const char *name, struct spwd *sp, char *buf, size_t buflen) {
    if (!name || !sp || !buf) return EINVAL;
    char path_buf[PATH_MAX];
    const char *path = rewrite_path("/etc/shadow", path_buf, sizeof(path_buf));
    static int (*orig_open)(const char *, int, ...) = NULL;
    if (!orig_open) orig_open = (int (*)(const char *, int, ...))dlsym(RTLD_NEXT, "open");
    int fd = (orig_open && path) ? orig_open(path, O_RDONLY | O_CLOEXEC) : -1;
    if (fd < 0) return ENOENT;

    FILE *f = fdopen(fd, "r");
    if (!f) {
        close(fd);
        return ENOENT;
    }

    size_t name_len = strlen(name);
    char line[1024];
    int err = ENOENT;
    while (fgets(line, sizeof(line), f)) {
        if (strncmp(line, name, name_len) != 0 || line[name_len] != ':') continue;
        line[strcspn(line, "\r\n")] = '\0';
        char *fields[9] = {0};
        int n = 0;
        char *cursor = line;
        while (n < 9) {
            fields[n++] = cursor;
            char *colon = strchr(cursor, ':');
            if (!colon) break;
            *colon = '\0';
            cursor = colon + 1;
        }
        size_t need = strlen(fields[0]) + 1 + strlen(fields[1] ? fields[1] : "") + 1;
        if (n < 2 || need > buflen) {
            err = n < 2 ? ENOENT : ERANGE;
            break;
        }
        char *out = buf;
        sp->sp_namp = out;
        memcpy(out, fields[0], strlen(fields[0]) + 1);
        out += strlen(fields[0]) + 1;
        sp->sp_pwdp = out;
        memcpy(out, fields[1], strlen(fields[1]) + 1);
        long num[6];
        for (int i = 0; i < 6; i++) {
            const char *v = (2 + i < n) ? fields[2 + i] : NULL;
            num[i] = (v && v[0]) ? strtol(v, NULL, 10) : -1;
        }
        sp->sp_lstchg = num[0];
        sp->sp_min = num[1];
        sp->sp_max = num[2];
        sp->sp_warn = num[3];
        sp->sp_inact = num[4];
        sp->sp_expire = num[5];
        sp->sp_flag = (8 < n && fields[8][0]) ? strtoul(fields[8], NULL, 10) : (unsigned long)-1;
        err = 0;
        break;
    }
    fclose(f);
    return err;
}

int getspnam_r(const char *name, struct spwd *spbuf, char *buf, size_t buflen, struct spwd **result) {
    static int (*orig_getspnam_r)(const char *, struct spwd *, char *, size_t, struct spwd **) = NULL;
    if (!orig_getspnam_r) orig_getspnam_r = (int (*)(const char *, struct spwd *, char *, size_t, struct spwd **))dlsym(RTLD_NEXT, "getspnam_r");
    int ret = ENOENT;
    if (orig_getspnam_r) {
        ret = orig_getspnam_r(name, spbuf, buf, buflen, result);
        if ((ret == 0 && result && *result) || ret == ERANGE) return ret;
    }
    int err = ddnatv_lookup_shadow(name, spbuf, buf, buflen);
    if (err == 0) {
        if (result) *result = spbuf;
        return 0;
    }
    if (result) *result = NULL;
    return err == ENOENT ? (ret != 0 ? ret : ENOENT) : err;
}

struct spwd *getspnam(const char *name) {
    static struct spwd entry;
    static char entry_buf[1024];
    struct spwd *found = NULL;
    int err = getspnam_r(name, &entry, entry_buf, sizeof(entry_buf), &found);
    if (err != 0) {
        errno = err;
        return NULL;
    }
    return found;
}
#endif

static struct group s_grp_storage;
static char s_grp_buf[2048];
static struct passwd s_pwd_storage;
static char s_pwd_buf[2048];

struct group *DDNATV_NSS_SYM(getgrgid)(gid_t gid) {
    if (app_user_group(NULL, gid, 0, &s_grp_storage, s_grp_buf, sizeof(s_grp_buf)) == 0) return &s_grp_storage;
    if (ddnatv_lookup_group(NULL, gid, 0, &s_grp_storage, s_grp_buf, sizeof(s_grp_buf)) == 0) return &s_grp_storage;
    return NULL;
}

struct group *DDNATV_NSS_SYM(getgrnam)(const char *name) {
    if (app_user_group(name, 0, 1, &s_grp_storage, s_grp_buf, sizeof(s_grp_buf)) == 0) return &s_grp_storage;
    if (ddnatv_lookup_group(name, 0, 1, &s_grp_storage, s_grp_buf, sizeof(s_grp_buf)) == 0) return &s_grp_storage;
    return NULL;
}

int DDNATV_NSS_SYM(getgrgid_r)(gid_t gid, struct group *grp, char *buf, size_t buflen, struct group **result) {
    int own = app_user_group(NULL, gid, 0, grp, buf, buflen);
    if (own != ENOENT) {
        if (result) *result = own == 0 ? grp : NULL;
        return own;
    }
    int err = ddnatv_lookup_group(NULL, gid, 0, grp, buf, buflen);
    if (err == 0) {
        if (result) *result = grp;
        return 0;
    }
    if (result) *result = NULL;
    return (err == ERANGE) ? ERANGE : 0;
}

int DDNATV_NSS_SYM(getgrnam_r)(const char *name, struct group *grp, char *buf, size_t buflen, struct group **result) {
    int own = app_user_group(name, 0, 1, grp, buf, buflen);
    if (own != ENOENT) {
        if (result) *result = own == 0 ? grp : NULL;
        return own;
    }
    int err = ddnatv_lookup_group(name, 0, 1, grp, buf, buflen);
    if (err == 0) {
        if (result) *result = grp;
        return 0;
    }
    if (result) *result = NULL;
    return (err == ERANGE) ? ERANGE : 0;
}

struct passwd *DDNATV_NSS_SYM(getpwuid)(uid_t uid) {
    if (app_user_passwd(NULL, uid, 0, &s_pwd_storage, s_pwd_buf, sizeof(s_pwd_buf)) == 0) return &s_pwd_storage;
    if (ddnatv_lookup_passwd(NULL, uid, 0, &s_pwd_storage, s_pwd_buf, sizeof(s_pwd_buf)) == 0) return &s_pwd_storage;
    return NULL;
}

struct passwd *DDNATV_NSS_SYM(getpwnam)(const char *name) {
    if (app_user_passwd(name, 0, 1, &s_pwd_storage, s_pwd_buf, sizeof(s_pwd_buf)) == 0) return &s_pwd_storage;
    if (ddnatv_lookup_passwd(name, 0, 1, &s_pwd_storage, s_pwd_buf, sizeof(s_pwd_buf)) == 0) return &s_pwd_storage;
    return NULL;
}

int DDNATV_NSS_SYM(getpwuid_r)(uid_t uid, struct passwd *pwd, char *buf, size_t buflen, struct passwd **result) {
    int own = app_user_passwd(NULL, uid, 0, pwd, buf, buflen);
    if (own != ENOENT) {
        if (result) *result = own == 0 ? pwd : NULL;
        return own;
    }
    int err = ddnatv_lookup_passwd(NULL, uid, 0, pwd, buf, buflen);
    if (err == 0) {
        if (result) *result = pwd;
        return 0;
    }
    if (result) *result = NULL;
    return (err == ERANGE) ? ERANGE : 0;
}

int DDNATV_NSS_SYM(getpwnam_r)(const char *name, struct passwd *pwd, char *buf, size_t buflen, struct passwd **result) {
    int own = app_user_passwd(name, 0, 1, pwd, buf, buflen);
    if (own != ENOENT) {
        if (result) *result = own == 0 ? pwd : NULL;
        return own;
    }
    int err = ddnatv_lookup_passwd(name, 0, 1, pwd, buf, buflen);
    if (err == 0) {
        if (result) *result = pwd;
        return 0;
    }
    if (result) *result = NULL;
    return (err == ERANGE) ? ERANGE : 0;
}

#ifndef DDNATV_HOST_TEST
// ---------------------------------------------------------------------------
// GNU gettext localization bridge for Native Userland:
// glibc's internal _nl_load_domain() opens .mo message catalogs via internal
// __open_nocancel() using the bound dirname (default "/usr/share/locale"),
// which bypasses LD_PRELOAD open() hooks and fails on Android's host FS.
// Furthermore, binaries like /usr/bin/apt import dgettext() directly without
// calling bindtextdomain(), and Ubuntu language packs install .mo catalogs
// under /usr/share/locale-langpack/ as well as /usr/share/locale/.
//
// Interposing bindtextdomain, textdomain, and all *gettext() entry points to
// resolve each domain once into $DDNATV_ROOT/usr/share/locale[-langpack] makes
// localized Ubuntu packages (apt, libapt-pkg, dpkg, coreutils, bash, nano,
// libc, etc.) display in the user's language identically to PRoot.
// ---------------------------------------------------------------------------
#define DL_INTL_CACHE_SIZE 64
static pthread_mutex_t g_intl_mutex = PTHREAD_MUTEX_INITIALIZER;
static char g_intl_cached_domains[DL_INTL_CACHE_SIZE][64];
static int g_intl_cached_count = 0;
static __thread int t_in_intl = 0;

static char *(*dl_orig_bindtextdomain(void))(const char *, const char *) {
    static char *(*fn)(const char *, const char *) = NULL;
    if (!fn) fn = (char *(*)(const char *, const char *))dlsym(RTLD_NEXT, "bindtextdomain");
    return fn;
}

static char *(*dl_orig_textdomain(void))(const char *) {
    static char *(*fn)(const char *) = NULL;
    if (!fn) fn = (char *(*)(const char *))dlsym(RTLD_NEXT, "textdomain");
    return fn;
}

// Test whether <base>/<lang>/LC_MESSAGES/<domain>.mo exists without re-entering open() hooks.
static int dl_mo_exists(const char *base_dir, const char *lang, const char *domain) {
    char candidate[PATH_MAX];
    int n = snprintf(candidate, sizeof(candidate), "%s/%s/LC_MESSAGES/%s.mo", base_dir, lang, domain);
    if (n <= 0 || (size_t)n >= sizeof(candidate)) return 0;
    return call_orig_syscall(SYS_faccessat, (unsigned long)AT_FDCWD, (unsigned long)candidate, R_OK, 0, 0, 0) == 0;
}

// Check if domain.mo exists under base_dir for any active language tag in LANGUAGE / LC_ALL / LC_MESSAGES / LANG.
static int dl_catalog_in_dir(const char *base_dir, const char *domain) {
    if (!domain || !domain[0]) return 0;

    // 1. Check LANGUAGE colon-separated fallback list (e.g. "fr_FR:fr:en_US:en").
    const char *language = getenv("LANGUAGE");
    if (language && language[0]) {
        char copy[256];
        snprintf(copy, sizeof(copy), "%s", language);
        char *save = NULL;
        for (char *tok = strtok_r(copy, ":", &save); tok; tok = strtok_r(NULL, ":", &save)) {
            if (!tok[0] || strcmp(tok, "C") == 0 || strcmp(tok, "POSIX") == 0) continue;
            if (dl_mo_exists(base_dir, tok, domain)) return 1;
            char *under = strchr(tok, '_');
            if (under) {
                char short_lang[32];
                size_t len = (size_t)(under - tok);
                if (len > 0 && len < sizeof(short_lang)) {
                    memcpy(short_lang, tok, len);
                    short_lang[len] = '\0';
                    if (dl_mo_exists(base_dir, short_lang, domain)) return 1;
                }
            }
        }
    }

    // 2. Check LC_ALL / LC_MESSAGES / LANG (e.g. "fr_FR.UTF-8" -> "fr_FR", "fr").
    const char *loc = getenv("LC_ALL");
    if (!loc || !loc[0]) loc = getenv("LC_MESSAGES");
    if (!loc || !loc[0]) loc = getenv("LANG");
    if (loc && loc[0] && strcmp(loc, "C") != 0 && strcmp(loc, "POSIX") != 0) {
        char base[64];
        snprintf(base, sizeof(base), "%s", loc);
        base[strcspn(base, ".@")] = '\0';
        if (base[0] && dl_mo_exists(base_dir, base, domain)) return 1;
        char *under = strchr(base, '_');
        if (under) {
            *under = '\0';
            if (base[0] && dl_mo_exists(base_dir, base, domain)) return 1;
        }
    }
    return 0;
}

// Resolve guest dirname (e.g. "/usr/share/locale") to the best host catalog directory under $DDNATV_ROOT.
static const char *dl_resolve_locale_dir(const char *domain, const char *dirname, char *buf, size_t cap) {
    init_ddnatv_hook();
    if (g_ddnatv_root[0] == '\0' || !dirname || dirname[0] != '/') return dirname;
    size_t rlen = strlen(g_ddnatv_root);
    if (strncmp(dirname, g_ddnatv_root, rlen) == 0 &&
        (dirname[rlen] == '/' || dirname[rlen] == '\0')) {
        return dirname;
    }

    // For Ubuntu's default /usr/share/locale, prefer /usr/share/locale-langpack when
    // the domain's .mo catalog lives in Ubuntu's language-pack directory.
    if (strcmp(dirname, "/usr/share/locale") == 0 || strcmp(dirname, "/usr/share/locale/") == 0) {
        char std_dir[PATH_MAX];
        char pack_dir[PATH_MAX];
        const char *host_std = rewrite_path("/usr/share/locale", std_dir, sizeof(std_dir));
        const char *host_pack = rewrite_path("/usr/share/locale-langpack", pack_dir, sizeof(pack_dir));
        if (host_pack && domain && dl_catalog_in_dir(host_pack, domain)) {
            snprintf(buf, cap, "%s", host_pack);
            return buf;
        }
        if (host_std && host_std[0] != '\0') {
            snprintf(buf, cap, "%s", host_std);
            return buf;
        }
    }

    const char *mapped = rewrite_path(dirname, buf, cap);
    return (mapped && mapped[0] != '\0') ? mapped : dirname;
}

static int dl_domain_already_cached(const char *domain) {
    int found = 0;
    pthread_mutex_lock(&g_intl_mutex);
    for (int i = 0; i < g_intl_cached_count; i++) {
        if (strcmp(g_intl_cached_domains[i], domain) == 0) {
            found = 1;
            break;
        }
    }
    pthread_mutex_unlock(&g_intl_mutex);
    return found;
}

static void dl_cache_domain(const char *domain) {
    pthread_mutex_lock(&g_intl_mutex);
    for (int i = 0; i < g_intl_cached_count; i++) {
        if (strcmp(g_intl_cached_domains[i], domain) == 0) {
            pthread_mutex_unlock(&g_intl_mutex);
            return;
        }
    }
    if (g_intl_cached_count < DL_INTL_CACHE_SIZE) {
        snprintf(g_intl_cached_domains[g_intl_cached_count],
                 sizeof(g_intl_cached_domains[0]), "%s", domain);
        g_intl_cached_count++;
    }
    pthread_mutex_unlock(&g_intl_mutex);
}

static void dl_ensure_textdomain_mapped(const char *domainname) {
    if (t_in_intl) return;
    t_in_intl = 1;

    char *(*orig_bind)(const char *, const char *) = dl_orig_bindtextdomain();
    char *(*orig_td)(const char *) = dl_orig_textdomain();
    const char *dom = domainname;
    if ((!dom || !dom[0]) && orig_td) {
        dom = orig_td(NULL);
    }

    if (orig_bind && dom && dom[0] && !dl_domain_already_cached(dom)) {
        init_ddnatv_hook();
        if (g_ddnatv_root[0] != '\0') {
            const char *cur = orig_bind(dom, NULL);
            size_t rlen = strlen(g_ddnatv_root);
            if (cur && cur[0] == '/' &&
                !(strncmp(cur, g_ddnatv_root, rlen) == 0 && (cur[rlen] == '/' || cur[rlen] == '\0'))) {
                char mapped[PATH_MAX];
                const char *host_dir = dl_resolve_locale_dir(dom, cur, mapped, sizeof(mapped));
                if (host_dir && host_dir[0] != '\0') {
                    orig_bind(dom, host_dir);
                }
            }
            dl_cache_domain(dom);
        }
    }

    // Also map glibc's built-in "libc" domain once so strerror()/perror() localize too.
    if (orig_bind && !dl_domain_already_cached("libc")) {
        init_ddnatv_hook();
        if (g_ddnatv_root[0] != '\0') {
            const char *cur = orig_bind("libc", NULL);
            if (cur && strcmp(cur, "/usr/share/locale") == 0) {
                char mapped[PATH_MAX];
                const char *host_dir = dl_resolve_locale_dir("libc", cur, mapped, sizeof(mapped));
                if (host_dir && host_dir[0] != '\0') {
                    orig_bind("libc", host_dir);
                }
            }
            dl_cache_domain("libc");
        }
    }

    t_in_intl = 0;
}

char *bindtextdomain(const char *domainname, const char *dirname) {
    char *(*orig)(const char *, const char *) = dl_orig_bindtextdomain();
    if (!orig) return NULL;
    if (dirname && dirname[0] == '/' && !t_in_intl) {
        t_in_intl = 1;
        char mapped[PATH_MAX];
        const char *host_dir = dl_resolve_locale_dir(domainname, dirname, mapped, sizeof(mapped));
        char *ret = orig(domainname, host_dir);
        if (domainname && domainname[0]) dl_cache_domain(domainname);
        t_in_intl = 0;
        return ret;
    }
    return orig(domainname, dirname);
}

char *textdomain(const char *domainname) {
    char *(*orig)(const char *) = dl_orig_textdomain();
    if (!orig) return NULL;
    char *res = orig(domainname);
    if (domainname && domainname[0] != '\0') {
        dl_ensure_textdomain_mapped(domainname);
    }
    return res;
}

char *dcgettext(const char *domainname, const char *msgid, int category) {
    static char *(*orig)(const char *, const char *, int) = NULL;
    if (!orig) orig = (char *(*)(const char *, const char *, int))dlsym(RTLD_NEXT, "dcgettext");
    if (!orig) return (char *)msgid;
    dl_ensure_textdomain_mapped(domainname);
    return orig(domainname, msgid, category);
}

char *__dcgettext(const char *domainname, const char *msgid, int category) {
    return dcgettext(domainname, msgid, category);
}

char *dgettext(const char *domainname, const char *msgid) {
    static char *(*orig)(const char *, const char *) = NULL;
    if (!orig) orig = (char *(*)(const char *, const char *))dlsym(RTLD_NEXT, "dgettext");
    if (!orig) return (char *)msgid;
    dl_ensure_textdomain_mapped(domainname);
    return orig(domainname, msgid);
}

char *__dgettext(const char *domainname, const char *msgid) {
    return dgettext(domainname, msgid);
}

char *gettext(const char *msgid) {
    static char *(*orig)(const char *) = NULL;
    if (!orig) orig = (char *(*)(const char *))dlsym(RTLD_NEXT, "gettext");
    if (!orig) return (char *)msgid;
    dl_ensure_textdomain_mapped(NULL);
    return orig(msgid);
}

char *dcngettext(const char *domainname, const char *msgid1, const char *msgid2,
                 unsigned long int n, int category) {
    static char *(*orig)(const char *, const char *, const char *, unsigned long int, int) = NULL;
    if (!orig) {
        orig = (char *(*)(const char *, const char *, const char *, unsigned long int, int))
            dlsym(RTLD_NEXT, "dcngettext");
    }
    if (!orig) return (char *)(n == 1 ? msgid1 : msgid2);
    dl_ensure_textdomain_mapped(domainname);
    return orig(domainname, msgid1, msgid2, n, category);
}

char *dngettext(const char *domainname, const char *msgid1, const char *msgid2,
                unsigned long int n) {
    static char *(*orig)(const char *, const char *, const char *, unsigned long int) = NULL;
    if (!orig) {
        orig = (char *(*)(const char *, const char *, const char *, unsigned long int))
            dlsym(RTLD_NEXT, "dngettext");
    }
    if (!orig) return (char *)(n == 1 ? msgid1 : msgid2);
    dl_ensure_textdomain_mapped(domainname);
    return orig(domainname, msgid1, msgid2, n);
}

char *ngettext(const char *msgid1, const char *msgid2, unsigned long int n) {
    static char *(*orig)(const char *, const char *, unsigned long int) = NULL;
    if (!orig) {
        orig = (char *(*)(const char *, const char *, unsigned long int))dlsym(RTLD_NEXT, "ngettext");
    }
    if (!orig) return (char *)(n == 1 ? msgid1 : msgid2);
    dl_ensure_textdomain_mapped(NULL);
    return orig(msgid1, msgid2, n);
}
#endif /* !DDNATV_HOST_TEST */
