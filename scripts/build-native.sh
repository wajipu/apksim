#!/bin/bash
# Builds the native window. The app's own dylib must be arm64 like the JVM.
set -euo pipefail
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/jdk.sh"   # JNI headers
mkdir -p "$ROOT/work/runtime"
clang -O2 -fobjc-arc -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" \
  -framework Cocoa -framework QuartzCore -framework Metal -framework SceneKit -framework IOSurface -framework AVFoundation -framework CoreMedia -framework CoreVideo -framework UniformTypeIdentifiers -framework AuthenticationServices \
  -o "$ROOT/work/runtime/libsimwindow.dylib.new" "$ROOT/native/simwindow.m"
clang -O2 -fobjc-arc -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -framework Cocoa -framework WebKit \
  -o "$ROOT/work/runtime/libsimwebview.dylib.new" "$ROOT/native/simwebview.m"
clang -O2 -dynamiclib -Wno-deprecated-declarations -I"$JDK/include" -I"$JDK/include/darwin" \
  -o "$ROOT/work/runtime/libelfloader.dylib.new" "$ROOT/native/elfloader.c" "$ROOT/native/bionic.c" "$ROOT/native/bionic_net.c" "$ROOT/native/bionic_events.c" "$ROOT/native/jnibridge.c" "$ROOT/native/jnigraphics.c" "$ROOT/native/assets.c" "$ROOT/native/alooper.c" "$ROOT/native/native_gles.c"
clang -O2 -fobjc-arc -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -framework Metal -framework Foundation \
  -o "$ROOT/work/runtime/libgpushader.dylib.new" "$ROOT/native/gpushader.m"
clang -O2 -fobjc-arc -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" \
  -framework VideoToolbox -framework CoreMedia -framework CoreVideo -framework CoreFoundation -framework Accelerate \
  -o "$ROOT/work/runtime/libvtdecoder.dylib.new" "$ROOT/native/videotoolbox.m"
# apksim serve's H.264 stream (dev.apksim.video.H264Encoder).
clang -O2 -fobjc-arc -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" \
  -framework VideoToolbox -framework CoreMedia -framework CoreVideo -framework CoreFoundation \
  -o "$ROOT/work/runtime/libh264enc.dylib.new" "$ROOT/native/h264enc.m"
clang -O2 -fobjc-arc -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" \
  -framework AudioToolbox -framework CoreAudio -framework Foundation \
  -o "$ROOT/work/runtime/libsimaudio.dylib.new" "$ROOT/native/audio.m"
# Warm launches (Standby.java): the standby's socket hand-off and the launcher's client.
clang -O2 -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -o "$ROOT/work/runtime/libstandby.dylib.new" "$ROOT/native/standby.c"
clang -O2 -o "$ROOT/work/runtime/apksim-client.new" "$ROOT/native/apksim-client.c"
# Unused heap pages given back while idle (HeapTrim.java).
clang -O2 -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -o "$ROOT/work/runtime/libheaptrim.dylib.new" "$ROOT/native/heaptrim.c"
# The screen as shared IOSurfaces for a host on the same Mac (SharedSurface.java, `surfacewatch`).
clang -O2 -fobjc-arc -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -framework Foundation -framework IOSurface \
  -o "$ROOT/work/runtime/libsharedsurface.dylib.new" "$ROOT/native/sharedsurface.m"
# The scheduling class of the threads a launch waits for (ThreadQos.java).
clang -O2 -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -o "$ROOT/work/runtime/libthreadqos.dylib.new" "$ROOT/native/threadqos.c"
# --no-network: Java's IPv4 loopback connects over IPv4 sockets, which the sandbox allows (loopback.c).
clang -O2 -dynamiclib -o "$ROOT/work/runtime/libloopback.dylib.new" "$ROOT/native/loopback.c"
# External storage at /storage/emulated/0 (DevicePaths): file calls on it reach the data slot's sdcard folder.
clang -O2 -dynamiclib -I"$JDK/include" -I"$JDK/include/darwin" -o "$ROOT/work/runtime/libdevicepaths.dylib.new" "$ROOT/native/devicepaths.c"
# The system shell (`apksim os`, docs/multi-app.md): several apps' screens in one window, from their shared surfaces.
clang -O2 -fobjc-arc -Wall -framework Cocoa -framework QuartzCore -framework IOSurface -framework ImageIO \
  -framework CoreText -framework CoreImage -framework UniformTypeIdentifiers -lbsm -o "$ROOT/work/runtime/apksim-shell.new" "$ROOT/native/shell.m" "$ROOT/native/surfaceclient.m"
mv -f "$ROOT/work/runtime/apksim-client.new" "$ROOT/work/runtime/apksim-client"
mv -f "$ROOT/work/runtime/apksim-shell.new" "$ROOT/work/runtime/apksim-shell"
# Rename into place, so running instances keep the libraries they mapped.
for l in libsimwindow libsimwebview libelfloader libgpushader libvtdecoder libh264enc libsimaudio libstandby libheaptrim libthreadqos libloopback libdevicepaths libsharedsurface; do mv -f "$ROOT/work/runtime/$l.dylib.new" "$ROOT/work/runtime/$l.dylib"; done
