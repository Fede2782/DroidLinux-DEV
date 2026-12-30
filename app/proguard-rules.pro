# DroidLinux ProGuard / R8 rules
-keep class org.droidlinux.app.gpu.VulkanInfo {
    native <methods>;
}
-keep class org.droidlinux.app.runtime.ThreadSignals {
    native <methods>;
}
-keep class org.droidlinux.app.runtime.GuestWorker* { *; }
-keep class org.droidlinux.app.accel.** { *; }
-keep class org.droidlinux.app.wayland.WaylandCompositor { *; }
-keep class org.droidlinux.app.camera.CameraBridgeNative { *; }
