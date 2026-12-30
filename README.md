# DroidLinux

**DroidLinux** is an open-source, **no-root** Android application (targeting **Android 17 / API 37**, `minSdk = 35`) that boots directly into a full-fledged **Ubuntu 26.04 LTS (`arm64`) + KDE Plasma 6 (Wayland)** desktop environment logged in as your configured non-root Linux account.

> **Heavily inspired by [DroidDeck](https://gitlab.com/droiddeck/DroidDeck)**, [DroidDeck Drivers](https://gitlab.com/droiddeck/Drivers), and [DroidDeck Drivers-CI](https://gitlab.com/droiddeck/Drivers-CI), alongside [MaliBridge by ASEbrahim](https://github.com/ASEbrahim/MaliBridge), [droiddeck-nonadreno-drivers](https://github.com/The412Banner/droiddeck-nonadreno-drivers), [DirectAudio](https://github.com/The412Banner/directaudio), and [cortex](https://github.com/ssfuisu/cortex).
>
> **License:** [GNU General Public License v3.0](LICENSE) (`GPL-3.0`). See [`NOTICE`](NOTICE) for full upstream copyright notices and attributions.

---

## Highlights

- **Direct-to-Desktop Experience**: Opening DroidLinux boots straight into KDE Plasma 6 Wayland as your configured Linux user — focused purely on a general-purpose desktop with no gaming-storefront bloat.
- **ARM Mali-G68 GPU Acceleration**: Automatic boot-time probing and manual Settings selection across **PanVK-kbase**, **MaliBridge**, **Hybrid (KWin on MaliBridge + Apps on PanVK)**, and **Mesa Venus (`vtest`) + Mali Compatibility Layer** (with automatic `llvmpipe` safety fallback), tuned for:
  - **MediaTek Dimensity 1080** (`mt6877` / `MT6877V`, Mali-G68 MC4, Arm DDK **`r49p1`**)
  - **Samsung Exynos 1380** (`s5e8835`, Mali-G68 MP5, Arm DDK **`r38p1`**)
- **NPU-Ready Hardware Accelerator Bridge**: All hardware acceleration sits behind an isolated, pluggable `AcceleratorBridge` service architecture (`:accel_gpu`, extensible to `:accel_npu`) so MediaTek NeuroPilot, Exynos NPU, and Android NNAPI/LiteRT offload can be added without refactoring GPU or session code.
- **Real Linux User & Configurable `sudo`**: First-boot setup configures full name, username, password (`/etc/shadow`), standard Linux desktop/hardware groups (`sudo`, `adm`, `audio`, `video`, `render`, `input`, `plugdev`, `netdev`, `users`, `cdrom`, `dip`), and a **Require password for `sudo`** toggle.
- **Speaker, Microphone & Internal Android Camera**: Low-latency AAudio speaker output (with automatic Samsung One UI / Exynos non-MMAP fallback), AAudio microphone capture into PulseAudio/PipeWire, and no-root CameraX/Camera2 bridging into both a native **PipeWire `Video/Source`** and a **userspace V4L2 `LD_PRELOAD` shim (`/dev/video0`)**.
- **Self-Contained All-in-One Build & In-Place Updates**: Custom `.deb` packages (Mesa, KWin, Xwayland, Mali compat layer, camera bridges), the Ubuntu 26.04 + KDE Plasma 6 rootfs, and native binaries build into a single APK. App upgrades carry updated custom packages, and Settings provides a one-tap **Update all packages** action.
- **Material 3 Design Expressive UI**: Built with Jetpack Compose BOM `2026.12.00` (`MaterialExpressiveTheme`, `MotionScheme.expressive()`, Dynamic Color, Android 17 adaptive layouts).
- **Encrypted & Unencrypted Backup / Restore**: Export and restore either a **Full System Backup** or **User Data + Package List** via Android SAF, with optional **Argon2id + AES-256-GCM** chunked authenticated encryption.

---

## Building from Source

### Host Prerequisites
- **Linux host** (`arm64` native recommended, or `x86_64` with Docker + QEMU `arm64` binfmt)
- **JDK 17+** (`JAVA_HOME`)
- **Android SDK** with **Android 17 (`platforms;android-37.0`)**, **Build-Tools `37.0.0`**, **CMake `3.22.1+`**, and **Android NDK r27+** (`27.3.13750724`)
- **Docker**, `git`, `python3`, `meson`, `ninja`, `zstd`, `curl`, `gpgv`, `ubuntu-keyring` (for full Ubuntu 26.04 + custom Mesa/KWin rootfs builds)

### Commands
```bash
# Clone with submodules (external/MaliBridge)
git clone --recursive <repository-url>
cd DroidLinux

# Build debug APK (Kotlin/Compose + Android NDK/CMake native libraries)
./gradlew :app:assembleDebug

# Run unit tests and release lint
./gradlew :app:testReleaseUnitTest :app:lintVitalRelease
```

*(Full single-APK all-in-one rootfs + custom Mesa/KWin `.deb` pipeline scripts under `tools/` are added in Milestone 5.)*

---

## Usage

1. **First Boot**: Launch **DroidLinux** on an Android 15–17 (`arm64-v8a`) device (no root, no Developer Options required). Follow the Material 3 Expressive setup wizard to grant permissions (Microphone, Camera, Notifications), create your Linux account and `sudo` policy, review detected GPU hardware, and provision the environment.
2. **Daily Launch**: Tapping the DroidLinux launcher icon opens directly into your KDE Plasma 6 Wayland session.
3. **Opening Settings**:
   - Long-press the DroidLinux app icon on your Android launcher → **Settings**.
   - Open Android **Settings → Apps → DroidLinux → Configure in app** (`android.intent.action.APPLICATION_PREFERENCES`).
   - Use the collapsible in-session floating handle → **Settings**.

---

## Target Device Notes

| SoC | GPU | Vendor Driver | Built-in Mitigations |
|---|---|---|---|
| **MediaTek Dimensity 1080** (`mt6877` / `MT6877V`) | Mali-G68 MC4 (Valhall JM) | `r49p1` | PanVK-kbase `KBASE_IOCTL_MEM_EXEC_INIT` boot probe; native dual-source blending supported (`>= r49`); NeuroPilot NPU planned in `TODO.md` |
| **Samsung Exynos 1380** (`s5e8835`) | Mali-G68 MP5 (Valhall JM) | `r38p1` | Mali compat layer SPIR-V 1.3 cap + Zink `geometryShader` suppression; MaliBridge `r38p1` erratum; Firefox `MOZ_ACCELERATED=0` on `< r49`; AAudio automatic MMAP → non-MMAP fallback for Samsung One UI |

---

## Upstream Credits & License

DroidLinux is licensed under the **GNU General Public License v3.0** (see [`LICENSE`](LICENSE)).

- [DroidDeck](https://gitlab.com/droiddeck/DroidDeck) (GPL-3.0)
- [DroidDeck Drivers](https://gitlab.com/droiddeck/Drivers) (GPL-3.0 / MIT Mesa) & [Drivers-CI](https://gitlab.com/droiddeck/Drivers-CI) (GPL-3.0)
- [MaliBridge by ASEbrahim](https://github.com/ASEbrahim/MaliBridge) (GPL-3.0-or-later with Section 7 NOTICE)
- [droiddeck-nonadreno-drivers](https://github.com/The412Banner/droiddeck-nonadreno-drivers) by The412Banner (GPL-3.0 / MIT Mesa)
- [DirectAudio](https://github.com/The412Banner/directaudio) by The412Banner (LGPL-2.1-or-later)
- [cortex](https://github.com/ssfuisu/cortex) (`libcortex-hook`, Apache-2.0)
- [Mesa](https://gitlab.freedesktop.org/mesa/mesa), [virglrenderer](https://gitlab.freedesktop.org/virgl/virglrenderer), [Wayland](https://gitlab.freedesktop.org/wayland/wayland), [KDE Plasma / KWin](https://invent.kde.org/plasma/kwin), [PipeWire / WirePlumber](https://gitlab.freedesktop.org/pipewire/pipewire), [Ubuntu](https://ubuntu.com)

See [`TODO.md`](TODO.md) for tracked roadmap items (Flatpak via `bwrap` shim, NPU acceleration, externalizing rootfs out of the APK, and USB UVC external camera passthrough).
