# SPDX-License-Identifier: GPL-3.0-only
# Copyright (C) 2026 Fede2782

# Keep JNI entry points for libtermux.so and libdlthreads.so
-keepclasseswithmembernames class com.termux.terminal.JNI {
    native <methods>;
}
-keepclasseswithmembernames class org.droidlinux.app.runtime.ThreadSignals {
    native <methods>;
}
