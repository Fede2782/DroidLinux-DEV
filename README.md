# DroidLinux

> **Heavily inspired by [DroidDeck](https://gitlab.com/droiddeck/DroidDeck)**, [DroidDeck Drivers](https://gitlab.com/droiddeck/Drivers), and [DroidDeck Drivers-CI](https://gitlab.com/droiddeck/Drivers-CI), alongside [cortex](https://github.com/ssfuisu/cortex), [Termux](https://github.com/termux/termux-app), [MaliBridge](https://github.com/ASEbrahim/MaliBridge), [droiddeck-nonadreno-drivers](https://github.com/The412Banner/droiddeck-nonadreno-drivers), and [DirectAudio](https://github.com/The412Banner/directaudio).
>
> **Author:** `Fede2782 <78815152+Fede2782@users.noreply.github.com>`
> **License:** [GNU General Public License v3.0](LICENSE) (`GPL-3.0-only`)

DroidLinux is an open-source, **no-root** Android application (targeting **Android 17 / API 37**, `minSdk = 35` / Android 15, `arm64-v8a`) that grows sequentially from a **usable Multi-Tab Ubuntu 26.04 LTS Terminal app in Milestone 1** into a full **Ubuntu 26.04 LTS + KDE Plasma 6 (Wayland)** desktop environment.

## Milestone 1 Features (Current Release)

- **Dynamic-Color Google Adaptive Icon**: Vector adaptive icon strictly within the `66dp` safe zone of the `108dp` canvas using `@android:color/system_accent1_*` resources so it adopts the active system accent color even when "Themed app icons" is turned OFF, plus a `<monochrome>` layer.
- **Multi-Tab Terminal UI**: Boots directly into `/home/<username>` as your configured non-root Linux user inside a real PTY with unlimited tabs, extra-keys bar (`Esc`, `Tab`, `Ctrl`, `Alt`, arrows, `Home`/`End`/`PgUp`/`PgDn`), pinch-to-zoom, copy/paste, and strict display-cutout + rounded-corner safe insets.
- **First-Boot Setup Wizard (Material 3 Expressive)**: Asset integrity check, permissions (`POST_NOTIFICATIONS` + optional Ignore Battery Optimizations), real non-root Linux user provisioning (Full Name, Username, Password, hardware/desktop groups, configurable `sudo` password requirement), optional **Ubuntu Pro** attachment enabling **exclusively `esm-infra` and `esm-apps`** for 10 years of userspace security updates, and streaming rootfs extraction with Wavy Progress Indicator.
- **Material 3 Expressive Settings UI**: Accessible from First-Boot, launcher long-press shortcut (`Settings`), Android App Info → **"Configure in app"**, and the Terminal toolbar.
- **Android 13+ Per-App Language, Keyboard & Timezone Sync**: Declares `android:localeConfig` so users can choose a custom language for DroidLinux in Android Settings; automatically installs matching Ubuntu `language-pack-*` packages at setup and on language changes, configures `/etc/default/locale` & `/etc/default/keyboard` (XKB layout), and syncs `tzdata` (`/etc/timezone` + `/etc/localtime` + `TZ`).
- **Native Userland + `GuestWorkers` + PRoot Fallback**: Runs Ubuntu 26.04 `arm64` natively via `libddexec.so` (16 KiB aligned static PIE) and `libddnatv-hook.so` (generalized for real users and supplementary groups) with `:g0`…`:g127` phantom-process bypass workers, dynamic DNS publishing, and optional PRoot fallback.
- **Graceful Missing-Asset Handling**: `AssetIntegrityChecker` verifies staged rootfs and native packages before launch. If an APK is built without running `packages/build-packages.sh`, the app displays a clear Material 3 Expressive warning screen with exact build instructions instead of crashing.

## Target Hardware Notes

DroidLinux targets modern 64-bit ARM Android 15–17 devices, with primary hardware validation focused on:
- **MediaTek Dimensity 1080 (`mt6877` / `MT6877V`)** — ARM Mali-G68 MC4 (`r49p1`)
- **Samsung Exynos 1380 (`s5e8835`)** — ARM Mali-G68 MP5 (`r38p1`)

## Repository Layout

```text
DroidLinux/
├── app/                     # Android Kotlin/Compose app + Android NDK C targets (libddexec, libddwatchdog, libtermux, libdlthreads)
├── packages/                # Cleanly separated Linux/native package builders
│   ├── build-packages.sh    # Top-level builder & Gradle stager
│   ├── common.sh            # Shared SHA-256 verification, caching, and ELF checks
│   ├── rootfs/              # Ubuntu 26.04 LTS arm64 CLI base rootfs (with ubuntu-pro-client)
│   └── nativeguest/         # libddnatv-hook.so (generalized identity.c) + optional PRoot fallback
├── scripts/                 # ELF 16 KiB alignment & verification helpers
├── LICENSE                  # GNU GPL-3.0-only
├── NOTICE                   # Upstream attributions & third-party notices
└── TODO.md                  # Deferred roadmap (Flatpak, NPU, external rootfs, USB UVC)
```

## Building from Source

### Host Prerequisites
- Linux host (`arm64` native recommended, or `x86_64` with **Podman** or **Docker** + QEMU `arm64` binfmt, e.g., `qemu-user-static` or `podman run --privileged --rm docker.io/tonistiigi/binfmt --install arm64`)
- JDK 17+, Android SDK (`platforms;android-37.2`, Build-Tools 37, CMake `3.22.1`, NDK `27.3.13750724`)
- For `packages/`: **Podman** or **Docker**, `aarch64-linux-gnu-gcc` (optional when using a container engine), `curl`, `gpgv`, `zstd`, `python3`

### Commands

```bash
# 1. Build Milestone 1 Linux/native packages (auto-detects Podman or Docker) and stage for Gradle:
packages/build-packages.sh --milestone 1 --stage-for-gradle
# Or explicitly force Podman or Docker:
packages/build-packages.sh --milestone 1 --container-engine podman --stage-for-gradle
packages/build-packages.sh --milestone 1 --container-engine docker --stage-for-gradle

# 2. Build a full Milestone 1 Release APK (enforcing staged assets).
#    Optional automatic signing: provide DROIDLINUX_KEYSTORE / DROIDLINUX_KEYSTORE_PASSWORD /
#    DROIDLINUX_KEY_ALIAS / DROIDLINUX_KEY_PASSWORD env vars or a gitignored keystore.properties file:
./gradlew :app:assembleRelease -PrequireAllPackages=true

# 3. Fast UI/Kotlin Debug APK (compiles without staging rootfs; app warns cleanly at runtime):
./gradlew :app:assembleDebug

# 4. Run unit tests, release lint, and 16 KiB ELF alignment audit:
./gradlew :app:testReleaseUnitTest :app:lintVitalRelease
python3 scripts/check_elf_16k.py app/build/outputs/apk/debug/app-debug.apk
```

## Usage

1. Install the APK on an Android 15–17 (`arm64-v8a`) device (no root or ADB required).
2. Launch **DroidLinux** and complete the **Setup Wizard** (permissions, Linux user account, `sudo` password toggle, optional Ubuntu Pro token for `esm-infra` & `esm-apps`).
3. DroidLinux opens straight into the **Multi-Tab Terminal** at `/home/<username>` as `<username>`.
4. Open **Settings** anytime from the terminal toolbar, by long-pressing the launcher icon → **Settings**, or via Android **App Info → Configure in app**.

## License

DroidLinux is licensed under the **GNU General Public License v3.0 (`GPL-3.0-only`)**. See [`LICENSE`](LICENSE) and [`NOTICE`](NOTICE) for full terms and upstream credits.
