# DroidLinux — Roadmap & TODO

This file tracks deferred features that are architecturally accommodated from Milestone 0 onward so they can be added cleanly in follow-up releases without refactoring core subsystems.

---

## 1. Flatpak Support (High Priority Next Release)

**Goal:** Enable installing and running ARM64 Flatpak apps from Flathub inside the unrooted Ubuntu 26.04 + KDE Plasma 6 environment without Linux user namespaces.

### Planned Implementation
1. **Per-user Flatpak installation**: Store Flatpak installations in `/home/<username>/.local/share/flatpak` (no root system helper required), pre-configuring the Flathub remote from a bundled `.flatpakrepo`.
2. **Namespace-free `bwrap` shim (`droidlinux-bwrap` + `BwrapSpawner`)**:
   - Export `FLATPAK_BWRAP=/usr/local/bin/droidlinux-bwrap` in the desktop environment.
   - Pass through non-remapping `bwrap` invocations directly (`--ro-bind / /`, `xdg-dbus-proxy`).
   - Route sandboxed launches over a UID-checked abstract Unix socket (`<packageName>.bwrap`) to Android's `BwrapSpawner`, launching sibling Native Userland / PRoot processes beside the desktop session.
3. **Hardware & Portal Binds**: Inject active Mali Vulkan ICDs, Mali compat layer, PulseAudio (`PS0`), PipeWire (`pipewire-0`), `/home/<username>` grants, and browser sandbox flags.
4. **KDE Discover Integration**: Enable `plasma-discover-backend-flatpak` once verified.

---

## 2. NPU Hardware Acceleration (Future Release)

**Goal:** Offload AI inference, vision/camera effects, and compute workloads to on-device NPUs without disrupting the GPU or Wayland compositor stack.

### Architectural Readiness Built In
- All hardware acceleration uses the generic `AcceleratorBridge` SPI (`AcceleratorKind.GPU` and `AcceleratorKind.NPU`), isolated Android service processes (`:accel_gpu` / `:accel_npu`), UID-verified abstract Unix sockets, and zero-copy `AHardwareBuffer`/dma-buf FD passing via `SCM_RIGHTS`.

### Planned NPU Backends
1. **MediaTek NeuroPilot (Dimensity 1080 / `mt6877` APU)**: Bridge Android Bionic NeuroPilot / LiteRT / NNAPI delegate in `:accel_npu` to a guest glibc runtime client.
2. **Samsung Exynos NPU / ENN (Exynos 1380 / `s5e8835`)**: Bridge Exynos Neural Network (`ENN`) / NNAPI / LiteRT delegate in `:accel_npu` with zero-copy `AHardwareBuffer` tensor transport.
3. **Generic Android NNAPI / LiteRT Fallback**: Cross-vendor acceleration for other Android 15–17 devices.
4. **Settings UI Activation**: Enable the reserved **Settings → Graphics & Acceleration → NPU Acceleration** controls (probing, power mode `Auto`/`Eco`/`Performance`, thermal telemetry).

---

## 3. Externalizing Rootfs & Desktop Packs Out of the Single APK

**Goal:** Reduce APK size once initial self-contained single-APK releases stabilize.

### Planned Evolution
1. **Companion / Sideloadable Rootfs Pack**: Lightweight APK + signed `rootfs-ubuntu-26.04-kde-arm64.tar.zst` (+ `.sha256` manifest) hosted on releases or imported locally via Android SAF.
2. **Delta / Layered Packs**: Split `runtime.tar.zst`, `desktop.tar.zst`, and per-locale `desktop-i18n-<lang>.tar.zst` while keeping custom Mesa/KWin `.deb` updates small and fast.
3. **Optional Play Asset Delivery (PAD)** flavor if ever distributed via Play Store.

---

## 4. USB UVC External Camera Passthrough

**Goal:** Expose external USB-C webcams and HDMI capture cards connected via OTG alongside the device's internal cameras.

### Planned Implementation
- Build `libusb` (LGPL-2.1) and `libuvc` (BSD-3-Clause) with 16 KiB ELF page alignment.
- Request Android `UsbManager` permission for `USB_CLASS_VIDEO` devices, pass the USB FD into `libusb_wrap_sys_device()`, and feed decoded frames into the existing `CameraBridgeService` ring buffer → guest PipeWire `Video/Source` + V4L2 shim.
- Expose connected USB webcams dynamically in **Settings → Camera → Active Camera**.
