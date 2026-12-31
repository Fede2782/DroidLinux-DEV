// SPDX-License-Identifier: GPL-3.0-only
// Copyright (C) 2026 Fede2782
// Adapted from DroidDeck (https://gitlab.com/droiddeck/DroidDeck),
// Copyright (C) 2026 DroidDeck contributors.
//
// libddexec.so: Freestanding static PIE ELF loader for Android targetSdk >= 29.
//
// Usage: libddexec.so <elf-file> <argv0> [args...]
//
// Why this exists:
// Android's SELinux policy blocks execve() of files residing in app-private data
// directories when targetSdk >= 29, yet permits executing binaries extracted from
// the APK's jniLibs directory and permits mmap(PROT_EXEC) on app-private files.
// libddexec.so is packaged as a shared library (useLegacyPackaging = true) and
// invoked directly via execve(). It maps the target AArch64 ELF binary (plus its
// PT_INTERP dynamic linker when present), builds a kernel-compatible initial stack
// (argc, argv, envp, auxv), and transfers execution to the entry point.

#include <elf.h>
#include <stddef.h>
#include <stdint.h>

// Raw AArch64 Linux syscall numbers (freestanding: no bionic libc linked).
#define SYS_faccessat   48
#define SYS_openat      56
#define SYS_close       57
#define SYS_write       64
#define SYS_pread64     67
#define SYS_exit_group  94
#define SYS_getpid      172
#define SYS_munmap      215
#define SYS_mmap        222
#define SYS_mprotect    226

#define AT_FDCWD_       (-100)
#define O_RDONLY_       0
#define O_CLOEXEC_      02000000
#define PROT_READ_      1
#define PROT_WRITE_     2
#define PROT_EXEC_      4
#define MAP_PRIVATE_    0x02
#define MAP_FIXED_      0x10
#define MAP_ANONYMOUS_  0x20
#define MAX_PHDRS       64
#define STACK_GAP       65536

// Execute a raw 6-argument AArch64 Linux syscall via svc #0.
static long sys6(long nr, long a0, long a1, long a2, long a3, long a4, long a5) {
    register long x8 __asm__("x8") = nr;
    register long x0 __asm__("x0") = a0;
    register long x1 __asm__("x1") = a1;
    register long x2 __asm__("x2") = a2;
    register long x3 __asm__("x3") = a3;
    register long x4 __asm__("x4") = a4;
    register long x5 __asm__("x5") = a5;
    __asm__ volatile(
        "svc #0"
        : "+r"(x0)
        : "r"(x8), "r"(x1), "r"(x2), "r"(x3), "r"(x4), "r"(x5)
        : "memory", "cc");
    return x0;
}

static size_t str_len(const char *s) {
    size_t n = 0;
    while (s[n]) n++;
    return n;
}

static int str_eq(const char *a, const char *b) {
    while (*a && *a == *b) {
        a++;
        b++;
    }
    return *a == *b;
}

// Lookup an environment variable value from envp without libc.
static const char *env_get(char **envp, const char *name) {
    size_t name_len = str_len(name);
    for (; *envp; envp++) {
        size_t i = 0;
        while (i < name_len && (*envp)[i] == name[i]) i++;
        if (i == name_len && (*envp)[name_len] == '=') {
            return *envp + name_len + 1;
        }
    }
    return 0;
}

static void write_err(const char *s) {
    sys6(SYS_write, 2, (long)s, (long)str_len(s), 0, 0, 0);
}

static void write_err_num(long value) {
    char buf[24];
    int i = (int)sizeof(buf) - 1;
    buf[i] = '\0';
    unsigned long u = value < 0 ? (unsigned long)-value : (unsigned long)value;
    do {
        buf[--i] = (char)('0' + (u % 10));
        u /= 10;
    } while (u && i > 1);
    if (value < 0) buf[--i] = '-';
    write_err(buf + i);
}

// Print a diagnostic message to stderr and terminate with exit code 127.
__attribute__((noreturn)) static void die(const char *reason, const char *path, long err) {
    write_err("libddexec: ");
    if (path) {
        write_err(path);
        write_err(": ");
    }
    write_err(reason);
    if (err != 0) {
        write_err(" (");
        write_err_num(err);
        write_err(")");
    }
    write_err("\n");
    sys6(SYS_exit_group, 127, 0, 0, 0, 0, 0);
    __builtin_unreachable();
}

// Read exactly len bytes from fd at offset off, retrying short reads.
static long pread_full(int fd, void *buf, size_t len, long off) {
    size_t done = 0;
    while (done < len) {
        long n = sys6(SYS_pread64, fd, (long)((char *)buf + done), (long)(len - done), off + (long)done, 0, 0);
        if (n <= 0) return n < 0 ? n : -1;
        done += (size_t)n;
    }
    return (long)done;
}

struct mapped_image {
    uintptr_t base;
    uintptr_t phdr;
    uintptr_t entry;
    unsigned long phnum;
    unsigned long phent;
    char interp[256];
};

static uintptr_t page_down(uintptr_t addr, uintptr_t page_size) {
    return addr & ~(page_size - 1);
}

static uintptr_t page_up(uintptr_t addr, uintptr_t page_size) {
    return (addr + page_size - 1) & ~(page_size - 1);
}

static int elf_flags_to_prot(uint32_t flags) {
    int prot = 0;
    if (flags & PF_R) prot |= PROT_READ_;
    if (flags & PF_W) prot |= PROT_WRITE_;
    if (flags & PF_X) prot |= PROT_EXEC_;
    return prot;
}

// Extract the PT_INTERP path from program headers if present.
static void read_pt_interp(int fd, const Elf64_Phdr *ph, int phnum, char *out, size_t cap, const char *path) {
    out[0] = '\0';
    for (int i = 0; i < phnum; i++) {
        if (ph[i].p_type != PT_INTERP) continue;
        if (ph[i].p_filesz == 0 || ph[i].p_filesz >= cap) {
            die("invalid PT_INTERP length", path, 0);
        }
        if (pread_full(fd, out, ph[i].p_filesz, (long)ph[i].p_offset) != (long)ph[i].p_filesz) {
            die("truncated PT_INTERP", path, 0);
        }
        out[ph[i].p_filesz] = '\0';
    }
}

// Open an ELF binary and validate its 64-bit AArch64 ELF header and program headers.
static int open_and_read_elf(const char *path, Elf64_Ehdr *eh, Elf64_Phdr *ph) {
    int fd = (int)sys6(SYS_openat, AT_FDCWD_, (long)path, O_RDONLY_ | O_CLOEXEC_, 0, 0, 0);
    if (fd < 0) die("cannot open", path, fd);

    if (pread_full(fd, eh, sizeof(*eh), 0) != (long)sizeof(*eh)) {
        die("not an ELF file", path, 0);
    }

    int valid_elf = (eh->e_ident[EI_MAG0] == ELFMAG0 &&
                     eh->e_ident[EI_MAG1] == ELFMAG1 &&
                     eh->e_ident[EI_MAG2] == ELFMAG2 &&
                     eh->e_ident[EI_MAG3] == ELFMAG3 &&
                     eh->e_ident[EI_CLASS] == ELFCLASS64 &&
                     eh->e_machine == EM_AARCH64 &&
                     (eh->e_type == ET_EXEC || eh->e_type == ET_DYN) &&
                     eh->e_phentsize == sizeof(Elf64_Phdr) &&
                     eh->e_phnum > 0 &&
                     eh->e_phnum <= MAX_PHDRS);
    if (!valid_elf) {
        die("not a supported 64-bit ARM ELF executable", path, 0);
    }

    long ph_bytes = (long)eh->e_phnum * (long)sizeof(Elf64_Phdr);
    if (pread_full(fd, ph, (size_t)ph_bytes, (long)eh->e_phoff) != ph_bytes) {
        die("truncated program headers", path, 0);
    }
    return fd;
}

static void peek_interp(const char *path, char *out, size_t cap) {
    Elf64_Ehdr eh;
    Elf64_Phdr ph[MAX_PHDRS];
    int fd = open_and_read_elf(path, &eh, ph);
    read_pt_interp(fd, ph, eh.e_phnum, out, cap, path);
    sys6(SYS_close, fd, 0, 0, 0, 0, 0);
}

// Map all PT_LOAD segments of an ELF file into memory, zeroing BSS tails cleanly.
static void map_elf_image(const char *path, struct mapped_image *img, uintptr_t page_size) {
    Elf64_Ehdr eh;
    Elf64_Phdr ph[MAX_PHDRS];
    int fd = open_and_read_elf(path, &eh, ph);

    // Phase 1: Determine total virtual address span across all PT_LOAD segments.
    uintptr_t vaddr_lo = UINTPTR_MAX;
    uintptr_t vaddr_hi = 0;
    for (int i = 0; i < eh.e_phnum; i++) {
        if (ph[i].p_type != PT_LOAD) continue;
        uintptr_t seg_start = page_down(ph[i].p_vaddr, page_size);
        uintptr_t seg_end = page_up(ph[i].p_vaddr + ph[i].p_memsz, page_size);
        if (seg_start < vaddr_lo) vaddr_lo = seg_start;
        if (seg_end > vaddr_hi) vaddr_hi = seg_end;
    }
    if (vaddr_lo >= vaddr_hi) die("no loadable PT_LOAD segments", path, 0);

    // Phase 2: Reserve contiguous address space for ET_DYN (PIE / shared linker).
    uintptr_t load_bias = 0;
    if (eh.e_type == ET_DYN) {
        long res = sys6(SYS_mmap, 0, (long)(vaddr_hi - vaddr_lo), 0,
                        MAP_PRIVATE_ | MAP_ANONYMOUS_, -1, 0);
        if (res < 0 && res > -4096) die("cannot reserve virtual range", path, res);
        load_bias = (uintptr_t)res - vaddr_lo;
    }

    // Phase 3: Map each PT_LOAD segment's file-backed portion and anonymous BSS tail.
    for (int i = 0; i < eh.e_phnum; i++) {
        const Elf64_Phdr *p = &ph[i];
        if (p->p_type != PT_LOAD || p->p_memsz == 0) continue;

        int prot = elf_flags_to_prot(p->p_flags);
        uintptr_t seg_vaddr = load_bias + p->p_vaddr;
        uintptr_t seg_page_start = page_down(seg_vaddr, page_size);
        uintptr_t file_end = seg_vaddr + p->p_filesz;
        uintptr_t mem_end = page_up(seg_vaddr + p->p_memsz, page_size);
        int needs_zero_tail = (p->p_memsz > p->p_filesz) && ((file_end & (page_size - 1)) != 0);

        if (p->p_filesz > 0) {
            uintptr_t map_len = page_up(file_end, page_size) - seg_page_start;
            long res = sys6(SYS_mmap, (long)seg_page_start, (long)map_len,
                            prot | (needs_zero_tail ? PROT_WRITE_ : 0),
                            MAP_PRIVATE_ | MAP_FIXED_, fd, (long)page_down(p->p_offset, page_size));
            if (res < 0 && res > -4096) die("cannot map file segment", path, res);

            if (needs_zero_tail) {
                uintptr_t zero_end = page_up(file_end, page_size);
                for (volatile char *z = (volatile char *)file_end; (uintptr_t)z < zero_end; z++) {
                    *z = 0;
                }
                if (!(prot & PROT_WRITE_)) {
                    sys6(SYS_mprotect, (long)page_down(file_end, page_size), (long)page_size, prot, 0, 0, 0);
                }
            }
        }

        uintptr_t anon_start = p->p_filesz > 0 ? page_up(file_end, page_size) : seg_page_start;
        if (mem_end > anon_start) {
            long res = sys6(SYS_mmap, (long)anon_start, (long)(mem_end - anon_start), prot,
                            MAP_PRIVATE_ | MAP_FIXED_ | MAP_ANONYMOUS_, -1, 0);
            if (res < 0 && res > -4096) die("cannot map BSS segment", path, res);
        }
    }

    // Phase 4: Record entry point, program header virtual address, and PT_INTERP.
    img->base = load_bias;
    img->entry = load_bias + eh.e_entry;
    img->phnum = eh.e_phnum;
    img->phent = eh.e_phentsize;
    img->phdr = 0;
    read_pt_interp(fd, ph, eh.e_phnum, img->interp, sizeof(img->interp), path);

    for (int i = 0; i < eh.e_phnum; i++) {
        if (ph[i].p_type == PT_PHDR) {
            img->phdr = load_bias + ph[i].p_vaddr;
            break;
        }
    }
    if (!img->phdr) {
        for (int i = 0; i < eh.e_phnum; i++) {
            const Elf64_Phdr *p = &ph[i];
            if (p->p_type == PT_LOAD && eh.e_phoff >= p->p_offset && eh.e_phoff < p->p_offset + p->p_filesz) {
                img->phdr = load_bias + p->p_vaddr + (eh.e_phoff - p->p_offset);
                break;
            }
        }
    }
    if (!img->phdr) die("program headers not inside a loaded segment", path, 0);

    sys6(SYS_close, fd, 0, 0, 0, 0, 0);
}

static unsigned long auxv_lookup(const uintptr_t *auxv, unsigned long type, unsigned long fallback) {
    for (; auxv[0] != AT_NULL; auxv += 2) {
        if (auxv[0] == type) return auxv[1];
    }
    return fallback;
}

// Detect whether the process re-executed itself via /proc/self/exe (e.g., busybox/python).
static int is_proc_self_exe(const char *execfn) {
    if (!execfn) return 0;
    if (str_eq(execfn, "/proc/self/exe") || str_eq(execfn, "/proc/thread-self/exe")) return 1;

    const char *prefix = "/proc/";
    while (*prefix && *prefix == *execfn) {
        prefix++;
        execfn++;
    }
    if (*prefix) return 0;

    char pid_str[24];
    int i = (int)sizeof(pid_str) - 1;
    pid_str[i] = '\0';
    unsigned long pid = (unsigned long)sys6(SYS_getpid, 0, 0, 0, 0, 0, 0);
    do {
        pid_str[--i] = (char)('0' + (pid % 10));
        pid /= 10;
    } while (pid && i > 0);

    const char *digits = pid_str + i;
    while (*digits && *digits == *execfn) {
        digits++;
        execfn++;
    }
    return (*digits == '\0') && str_eq(execfn, "/exe");
}

// Resolve a guest absolute path (such as PT_INTERP or libddnatv-hook.so) under DDNATV_ROOT.
static const char *resolve_in_guest_root(char **envp, const char *guest_path, char *buf, size_t cap) {
    const char *root = env_get(envp, "DDNATV_ROOT");
    if (!root || guest_path[0] != '/') return guest_path;

    size_t root_len = str_len(root);
    size_t path_len = str_len(guest_path);
    if (root_len + path_len + 1 > cap) return guest_path;

    for (size_t i = 0; i < root_len; i++) buf[i] = root[i];
    for (size_t i = 0; i <= path_len; i++) buf[root_len + i] = guest_path[i];

    if (sys6(SYS_faccessat, AT_FDCWD_, (long)buf, 0, 0, 0, 0) != 0) return guest_path;
    return buf;
}

__attribute__((used, noreturn)) void ddexec_main(uintptr_t *sp) {
    // Phase 1: Parse the kernel-provided stack layout (argc, argv, envp, auxv).
    long argc = (long)sp[0];
    char **argv = (char **)(sp + 1);
    char **envp = argv + argc + 1;
    long env_count = 0;
    while (envp[env_count]) env_count++;
    uintptr_t *auxv = (uintptr_t *)(envp + env_count + 1);
    long aux_count = 0;
    while (auxv[aux_count * 2] != AT_NULL) aux_count++;

    // Phase 2: Resolve target binary and argv (handling /proc/self/exe re-exec).
    int reexec = is_proc_self_exe((const char *)auxv_lookup(auxv, AT_EXECFN, 0));
    const char *target_path = 0;
    char **target_argv = argv + 2;
    long target_argc = argc - 2;
    char interp_buf[4096];
    char hook_buf[4096];

    if (reexec) {
        target_path = env_get(envp, "DDNATV_REAL_EXE");
        if (!target_path || !target_path[0]) {
            die("re-executed via /proc/self/exe without DDNATV_REAL_EXE", 0, 0);
        }
        target_argv = argv;
        target_argc = argc;

        const char *lib_path = env_get(envp, "DDNATV_LIBRARY_PATH");
        char prog_interp[256];
        peek_interp(target_path, prog_interp, sizeof(prog_interp));
        if (prog_interp[0] && lib_path && lib_path[0]) {
            const char *ld_so = resolve_in_guest_root(envp, prog_interp, interp_buf, sizeof(interp_buf));
            const char *hook = resolve_in_guest_root(envp, "/usr/lib/libddnatv-hook.so", hook_buf, sizeof(hook_buf));
            if (hook != hook_buf) {
                hook = resolve_in_guest_root(envp, "/lib/libddnatv-hook.so", hook_buf, sizeof(hook_buf));
            }
            long extra_args = argc > 1 ? argc - 1 : 0;
            char **rebuilt = (char **)__builtin_alloca((size_t)(extra_args + 9) * sizeof(char *));
            long k = 0;
            rebuilt[k++] = (char *)ld_so;
            if (hook == hook_buf) {
                rebuilt[k++] = (char *)"--preload";
                rebuilt[k++] = (char *)hook;
            }
            rebuilt[k++] = (char *)"--library-path";
            rebuilt[k++] = (char *)lib_path;
            rebuilt[k++] = (char *)"--argv0";
            rebuilt[k++] = argc > 0 ? argv[0] : (char *)target_path;
            rebuilt[k++] = (char *)target_path;
            for (long i = 0; i < extra_args; i++) rebuilt[k++] = argv[1 + i];
            rebuilt[k] = 0;
            target_argv = rebuilt;
            target_argc = k;
            target_path = ld_so;
        }
    } else if (argc < 3) {
        die("usage: libddexec.so <file> <argv0> [args...]", 0, 0);
    } else {
        target_path = argv[1];
    }

    // Phase 3: Map target ELF and its interpreter (if dynamically linked).
    uintptr_t page_size = auxv_lookup(auxv, AT_PAGESZ, 4096);
    struct mapped_image prog;
    struct mapped_image interp;
    map_elf_image(target_path, &prog, page_size);
    int has_interp = prog.interp[0] != '\0';
    if (has_interp) {
        const char *interp_path = reexec
            ? resolve_in_guest_root(envp, prog.interp, interp_buf, sizeof(interp_buf))
            : prog.interp;
        map_elf_image(interp_path, &interp, page_size);
    }

    // Phase 4: Build a clean synthetic initial stack below the current stack pointer.
    static const unsigned long replaced_aux[] = {
        AT_PHDR, AT_PHENT, AT_PHNUM, AT_BASE, AT_ENTRY, AT_EXECFN
    };
    long replaced_count = (long)(sizeof(replaced_aux) / sizeof(replaced_aux[0]));
    long total_words = 1 + (target_argc + 1) + (env_count + 1) + (aux_count + replaced_count + 1) * 2;
    uintptr_t lowest = (uintptr_t)target_argv < (uintptr_t)sp ? (uintptr_t)target_argv : (uintptr_t)sp;
    uintptr_t *new_sp = (uintptr_t *)((lowest - STACK_GAP - (uintptr_t)total_words * sizeof(uintptr_t)) & ~(uintptr_t)15);
    uintptr_t *cursor = new_sp;

    *cursor++ = (uintptr_t)target_argc;
    for (long i = 0; i < target_argc; i++) *cursor++ = (uintptr_t)target_argv[i];
    *cursor++ = 0;
    for (long i = 0; i < env_count; i++) *cursor++ = (uintptr_t)envp[i];
    *cursor++ = 0;
    for (long i = 0; i < aux_count; i++) {
        unsigned long type = auxv[i * 2];
        int skip = 0;
        for (long r = 0; r < replaced_count; r++) {
            if (type == replaced_aux[r]) {
                skip = 1;
                break;
            }
        }
        if (skip) continue;
        *cursor++ = type;
        *cursor++ = auxv[i * 2 + 1];
    }

    *cursor++ = AT_PHDR;   *cursor++ = prog.phdr;
    *cursor++ = AT_PHENT;  *cursor++ = prog.phent;
    *cursor++ = AT_PHNUM;  *cursor++ = prog.phnum;
    *cursor++ = AT_BASE;   *cursor++ = has_interp ? interp.base : 0;
    *cursor++ = AT_ENTRY;  *cursor++ = prog.entry;
    *cursor++ = AT_EXECFN; *cursor++ = (uintptr_t)target_path;
    *cursor++ = AT_NULL;   *cursor++ = 0;

    // Phase 5: Switch stack pointer and jump to interpreter (or program) entry point.
    uintptr_t entry = has_interp ? interp.entry : prog.entry;
    __asm__ volatile(
        "mov sp, %0\n"
        "mov x0, #0\n"
        "br %1\n"
        :
        : "r"(new_sp), "r"(entry)
        : "memory");
    __builtin_unreachable();
}

__attribute__((naked, noreturn)) void _start(void) {
    __asm__ volatile(
        "mov x0, sp\n"
        "and sp, x0, #~15\n"
        "bl ddexec_main\n");
}
