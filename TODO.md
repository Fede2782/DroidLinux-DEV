# DroidLinux — Roadmap & TODO

This file tracks deferred features that are **out of scope for Milestones 1–6 initial releases** but MUST remain architecturally compatible from day one so they can be added cleanly in follow-up releases.

---

## 1. Flatpak Support (High Priority Next Release)

**Goal:** Enable installing and running ARM64 Flatpak apps from Flathub inside the unrooted Ubuntu 26.04 + KDE Plasma 6 environment without Linux user namespaces.

### Reference Blueprint (from DroidDeck)
Reference `DroidDeck/docs/development/flatpak.md`, `app/src/main/java/com/droiddeck/launcher/runtime/BwrapSpawner.kt`, and `tools/linuxfs/overlay/usr/local/bin/droiddeck-bwrap`:
1. **Per-user Flatpak installation**: Keep everything in `/home/<username>/.local/share/flatpak` (no Flatpak system helper or polkit required for user installs), pre-configuring the Flathub remote (`https://dl.flathub.org/repo/flathub.flatpakrepo`) offline from a bundled `.flatpakrepo` copy.
2. **Namespace-free `bwrap` shim (`droidlinux-bwrap` + `BwrapSpawner`)**:
   - Export `FLATPAK_BWRAP=/usr/local/bin/droidlinux-bwrap` in the desktop environment.
   - Pass-through direct execution when `bwrap` performs no root remapping (e.g., Flatpak install triggers `--ro-bind / /` and `xdg-dbus-proxy`).
   - Route sandboxed launches over an abstract Unix socket (`<packageName>.bwrap`, UID-checked via `SO_PEERCRED`) to Android's `BwrapSpawner`, which assembles a lightweight bind tree under `cache/bwrap/<n>` and launches a sibling Native Userland (or PRoot) process beside the desktop session (avoiding slow nested ptrace).
3. **GPU, Audio, Camera & Home Bind Injection inside Sandboxes**:
   - Bind the active Mali Vulkan ICD (`libvulkan_panfrost.so`, `libvulkan_droidbridge.so`, or `libvulkan_virtio.so`) + `VkLayer_droidlinux_mali_compat.so` + Zink overrides so Flathub's Freedesktop runtime uses hardware acceleration.
   - Bind the host PulseAudio socket (`PS0`) and guest PipeWire socket (`pipewire-0`) so audio, microphone, and camera portals work inside Flatpaks.
   - Preserve `/home/<username>` grants cleanly (unlike DroidDeck's `/root` home workaround, our real `/home/<username>` aligns directly with Flatpak's standard `host` / `home` permissions!).
   - Inject browser/Electron sandbox mitigations (`MOZ_DISABLE_*_SANDBOX`, `ZYPAK_ZYGOTE_STRATEGY_SPAWN=0`, `--no-sandbox` where needed).
4. **KDE Discover Integration**: Enable `plasma-discover-backend-flatpak` once `BwrapSpawner` is verified.

---

## 2. NPU Hardware Acceleration (Future Release)

**Goal:** Offload AI inference, vision/camera effects, and compute workloads to on-device NPUs without disrupting the GPU or Wayland compositor stack.

### Architectural Readiness Already Built In
- All hardware acceleration uses the generic `AcceleratorBridge` SPI (`AcceleratorKind.GPU` and `AcceleratorKind.NPU`), isolated Android service processes (`:accel_npu`), abstract Unix sockets, and `AHardwareBuffer`/dma-buf FD passing via `SCM_RIGHTS` (following DroidDeck's `NpuGuestBridge.kt` / `NpuUpscalerService.kt` / `docs/development/vela-npu-bridge.md` design).

### Planned NPU Backends
1. **MediaTek NeuroPilot (Dimensity 1080 / `mt6877` APU)**:
   - Bridge Android Bionic MediaTek NeuroPilot / TFLite / NNAPI delegate in `:accel_npu` to a guest glibc runtime library (e.g., ONNX Runtime Execution Provider / LiteRT delegate / custom socket client).
2. **Samsung Exynos NPU / ENN (Exynos 1380 / `s5e8835`)**:
   - Bridge Exynos Neural Network (`ENN`) / Android NNAPI / LiteRT delegate in `:accel_npu` with zero-copy `AHardwareBuffer` tensor transport.
3. **Generic Android NNAPI / LiteRT Fallback**:
   - Cross-vendor NPU/DSP execution via Android's public NNAPI / LiteRT APIs for non-MediaTek/non-Exynos devices.
4. **Settings UI Integration**: Activate the reserved **Settings → Graphics & Acceleration → NPU Acceleration** section with backend probing, power-mode selector (`Auto` / `Eco` / `Performance`), and thermal throttling telemetry.

---

## 3. Externalizing Rootfs & Desktop Packs Out of the Single APK

**Goal:** Reduce APK size after initial self-contained releases stabilize.

### Planned Evolution
- Initial releases embed the entire compressed Ubuntu 26.04 + KDE Plasma 6 rootfs (`ubuntu-26.04-kde-arm64.tar.zst`) inside `app/src/main/assets/` for 100% offline single-APK installs.
- Future release options:
  1. **Companion / Sideloadable Rootfs Pack**: Build produces a lightweight APK (~50–100 MB) + signed `rootfs-ubuntu-26.04-kde-arm64.tar.zst` (+ `.sha256` manifest) hosted on GitLab/GitHub Releases or imported locally via Android SAF.
  2. **Delta / Layered Desktop Pack**: Adopt DroidDeck's `desktop-pack.py` split (`runtime.tar.zst` + `desktop.tar.zst` + per-locale `desktop-i18n-<lang>.tar.zst`) while keeping custom Mesa/KWin `.deb` updates small enough to stay embedded in APK updates or fetched via signed manifest.
  3. **Play Asset Delivery (PAD)** optional flavor if Play Store distribution is ever desired.

---

## 4. USB UVC External Camera Passthrough

**Goal:** Allow external USB-C webcams and HDMI capture cards connected via OTG to appear as cameras inside Linux alongside the phone's internal cameras.

### Planned Implementation
- Reference DroidDeck's `tools/uvc/`, `tools/build_rgb_uvc.py`, and `docs/third-party/uvc/README.md` (`libusb 1.0.30` LGPL-2.1 + `libuvc 0.0.8` BSD-3-Clause with `libuvc-submit-failure.patch` and 16 KiB ELF alignment).
- Request Android `UsbManager` permission for `USB_CLASS_VIDEO` devices, pass the USB file descriptor (`UsbDeviceConnection.getFileDescriptor()`) into `libusb_wrap_sys_device()`, and feed decoded MJPEG/YUY2 frames into the existing `CameraBridgeService` ring buffer → guest PipeWire `Video/Source` + V4L2 shim.
- Expose connected USB webcams dynamically in **Settings → Camera → Active Camera** alongside Front and Back internal cameras.
