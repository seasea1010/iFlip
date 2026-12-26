#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Builds the Android app (app/) into build/apk/iflip.apk. The native and guest parts
# are staged into build/iflip-stage/ (jniLibs and assets, as app/build.gradle.kts
# reads them) and Gradle packs the APK with Material Components. ikernel and the
# other programs ride as native libraries: the one place in a package an app may
# execute a file from. Debuggable, so that run-as can put the firmware into its
# data directory. A missing part only warns here ("build-apk.sh: no ..."); the
# release workflow treats that warning as an error. An empty part is a missing
# part: the checks below are for a non-empty file, so a truncated or placeholder
# binary warns (and fails the workflow) instead of being packed as it is.
set -e
cd "$(dirname "$0")/.."
SDK="${ANDROID_HOME:-$HOME/dev/env/android-sdk}"
export ANDROID_HOME="$SDK"
# The version: iFlip's own by default, the commit count as the code (only grows).
# VERSION_NAME and VERSION_CODE override them.
if [ -z "$VERSION_NAME" ]; then
  VERSION_NAME="0.1.0-flip2"
  if rev=$(git rev-parse --short HEAD 2>/dev/null); then VERSION_NAME="$VERSION_NAME+$rev"; fi
fi
if [ -z "$VERSION_CODE" ]; then
  VERSION_CODE="$(git rev-list --count HEAD 2>/dev/null)" || VERSION_CODE=
  [ -n "$VERSION_CODE" ] || { VERSION_CODE=1; echo "build-apk.sh: no git history: version code 1"; }
fi
export VERSION_NAME VERSION_CODE

O=build/iflip-stage
rm -rf "$O" && mkdir -p "$O/jniLibs/arm64-v8a" "$O/assets" build/apk
LIB="$O/jniLibs/arm64-v8a"

if [ -s build/android/ikernel ]; then
  cp build/android/ikernel "$LIB/libikernel.so"
else
  echo "build-apk.sh: no build/android/ikernel: the app cannot boot iOS"
fi
# The display link's two native pieces: the app's library and the relay a host of another user
# runs as the app's (tools/display-relay.c), a program named as a library so that it is unpacked.
NDK="${ANDROID_NDK:-$SDK/ndk/29.0.14206865}"
[ -d "$NDK" ] || NDK="$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1)"
CC="$NDK/toolchains/llvm/prebuilt/$(ls "$NDK/toolchains/llvm/prebuilt" | head -1)/bin/aarch64-linux-android29-clang"
if [ -x "$CC" ]; then
  "$CC" -O2 -Wall -Wextra -shared -fPIC -o "$LIB/libidroidpanel.so" app/jni/display.c app/jni/video.c \
    -landroid -lnativewindow -llog -ldl
  "$CC" -O2 -Wall -Wextra -fPIE -pie -o "$LIB/libidroidrelay.so" tools/display-relay.c
  # The keyboard's taker (app/jni/keygrab.c), run as the shell user or root (KeyboardCapture.java).
  "$CC" -O2 -Wall -Wextra -fPIE -pie -o "$LIB/libidroidkeygrab.so" app/jni/keygrab.c
else
  echo "build-apk.sh: no NDK clang at $CC: no display link or keyboard taker"
fi
# Hardware rendering, where it is built (scripts/build-gpu.sh; gpu/README.md): the GPU's
# host, its library and the library's compile helper, programs named as libraries like
# ikernel, without their debug information; and iOS's side, the Metal bundle, as assets
# the app puts into the root (Gpu.java).
if [ -s build/gpu/host/bin/gpu-host ] && [ -s build/gpu/host/lib/libreims_vgpu.so ] && \
   [ -s build/gpu/host/bin/reims-vgpu-compile ] && \
   { [ -d build/gpu/bundle/reims-graphics.bundle ] || [ -d build/gpu/bundle-mac/reims-graphics.bundle ]; }; then
  STRIP="$(dirname "$CC")/llvm-strip"
  "$STRIP" -o "$LIB/libgpuhost.so" build/gpu/host/bin/gpu-host
  "$STRIP" -o "$LIB/libreims_vgpu.so" build/gpu/host/lib/libreims_vgpu.so
  "$STRIP" -o "$LIB/libreims_vgpu_compile.so" build/gpu/host/bin/reims-vgpu-compile
  if [ -d build/gpu/bundle/reims-graphics.bundle ]; then
    mkdir -p "$O/assets/gpu"
    cp -R build/gpu/bundle/reims-graphics.bundle "$O/assets/gpu/"
  fi
  if [ -d build/gpu/bundle-watch/reims-graphics.bundle ]; then
    mkdir -p "$O/assets/gpu-watch"
    cp -R build/gpu/bundle-watch/reims-graphics.bundle "$O/assets/gpu-watch/"
  fi
  if [ -d build/gpu/bundle-mac/reims-graphics.bundle ]; then
    mkdir -p "$O/assets/gpu-mac"
    cp -R build/gpu/bundle-mac/reims-graphics.bundle "$O/assets/gpu-mac/"
  fi
  if [ -s build/gpu/driver/libidroid_vulkan.so ]; then
    cp build/gpu/driver/*.so "$LIB/"
  else
    echo "build-apk.sh: no build/gpu/driver: no Vulkan adapter or bundled Mesa driver"
  fi
else
  echo "build-apk.sh: no build/gpu: the app will draw on the CPU, where that is chosen"
fi
# The firmware's preparation on the device (tools/fwprep, Go with cgo for LZFSE).
if command -v go >/dev/null; then
  scripts/build-fwprep.sh android
  [ -s build/android/fwprep ] || { echo "build-apk.sh: no build/android/fwprep: the app cannot prepare a downloaded firmware" >&2; exit 1; }
  cp build/android/fwprep "$LIB/libfwprep.so"
  MODS="$(go env GOMODCACHE)"
  {
    echo "== Go $(go env GOVERSION)"
    go_lic=""
    for cand in "$(go env GOROOT)/LICENSE" /usr/share/licenses/golang/LICENSE /usr/share/doc/golang/copyright; do
      if [ -f "$cand" ]; then go_lic="$cand"; break; fi
    done
    if [ -n "$go_lic" ]; then cat "$go_lic"; else echo "(Go BSD-3-Clause license: https://go.dev/LICENSE)"; fi
    echo
    go version -m build/android/fwprep | awk '$1 == "dep" { print $2, $3 }' | while read -r mod ver; do
      dir="$MODS/$(echo "$mod" | sed 's/[A-Z]/!&/g' | tr 'A-Z' 'a-z')@$ver"
      lic="$(ls "$dir"/LICENSE* "$dir"/LICENCE* "$dir"/COPYING* "$dir"/UNLICENSE* 2>/dev/null | head -1)"
      echo "== $mod $ver"
      if [ -n "$lic" ]; then cat "$lic"; else echo "(no license file: https://pkg.go.dev/$mod@$ver)"; fi
      echo
    done
  } > "$O/assets/NOTICES.txt"
else
  echo "build-apk.sh: no Go: the app cannot prepare a downloaded firmware"
  : > "$O/assets/NOTICES.txt"
fi
if [ -s "$LIB/libreims_vgpu.so" ]; then
  if [ ! -s build/gpu/host/LICENSES.txt ]; then
    echo "build-apk.sh: missing build/gpu/host/LICENSES.txt (rebuild with scripts/build-gpu.sh lib host)" >&2
    exit 1
  fi
  cat build/gpu/host/LICENSES.txt >> "$O/assets/NOTICES.txt"
fi
if [ -s "$LIB/libidroid_vulkan.so" ]; then
  if [ ! -s build/gpu/driver/LICENSES.txt ]; then
    echo "build-apk.sh: missing build/gpu/driver/LICENSES.txt (rebuild with scripts/build-gpu.sh driver)" >&2
    exit 1
  fi
  cat build/gpu/driver/LICENSES.txt >> "$O/assets/NOTICES.txt"
fi
if [ -s app/libs/LICENSES.txt ]; then
  cat app/libs/LICENSES.txt >> "$O/assets/NOTICES.txt"
else
  echo "build-apk.sh: no app/libs/LICENSES.txt: the bundled jars' licenses are missing from the notices"
fi
# Material Components and AndroidX licenses (Apache-2.0), for the settings' license page.
{
  echo "== Material Components for Android and AndroidX (Apache-2.0)"
  echo "https://www.apache.org/licenses/LICENSE-2.0"
  echo
} >> "$O/assets/NOTICES.txt"

if [ -s build/camera/ISP.mediacapture ]; then
  mkdir -p "$O/assets/camera"
  cp build/camera/ISP.mediacapture "$O/assets/camera/"
else
  echo "build-apk.sh: no build/camera/ISP.mediacapture: guest camera unavailable"
fi
if [ -s build/guest-airplay/H264H7.videoencoder ]; then
  mkdir -p "$O/assets/airplay"
  cp build/guest-airplay/H264H7.videoencoder "$O/assets/airplay/"
else
  echo "build-apk.sh: no build/guest-airplay: iOS cannot mirror its screen to an AirPlay receiver"
fi
if [ -s build/guest-audio/iDroidAudio.driver/iDroidAudio ]; then
  mkdir -p "$O/assets/audio"
  cp -R build/guest-audio/iDroidAudio.driver "$O/assets/audio/"
else
  echo "build-apk.sh: no build/guest-audio: iOS will have no sound device"
fi
if [ -s build/guest-gamepad/GamepadOutput.plugin/GamepadOutput ] && \
   [ -s build/guest-gamepad/GamepadOutput.plugin/Info.plist ]; then
  mkdir -p "$O/assets/gamepad"
  cp -R build/guest-gamepad/GamepadOutput.plugin "$O/assets/gamepad/"
else
  echo "build-apk.sh: no complete gamepad plug-in; run scripts/build-gamepad.sh for controller feedback"
fi
if [ -s build/guest-audio-mac/iDroidAudio.driver/Contents/MacOS/iDroidAudio ]; then
  mkdir -p "$O/assets/audio-mac"
  cp -R build/guest-audio-mac/iDroidAudio.driver "$O/assets/audio-mac/"
else
  echo "build-apk.sh: no build/guest-audio-mac: macOS will have no sound device"
fi
mkdir -p "$O/assets/daemons"
for daemon in build/guest-installer/idroid-installd build/guest-installer/idroid-pkgclient \
              build/camera/idroid-camera-zoom.dylib \
              build/guest-installer/idroid-map-snapshot.dylib build/guest-installer/idroid-sensors.dylib \
              build/guest-installer/idroid-status-bar.dylib \
              build/guest-dns/idroid-dns build/guest-location/idroid-location; do
  if [ -s "$daemon" ]; then
    cp "$daemon" "$O/assets/daemons/"
  else
    echo "build-apk.sh: no $daemon"
  fi
done
if [ -s build/guest-cellular/idroid-cellular ]; then
  mkdir -p "$O/assets/cellular"
  cp build/guest-cellular/idroid-cellular "$O/assets/cellular/"
else
  echo "build-apk.sh: no build/guest-cellular/idroid-cellular"
fi
clock=build/guest-stopwatch
if [ -s "$clock/native-clock-phone/idroid-stopwatch.dylib" ] && \
   [ -s "$clock/native-clock-watch/idroid-stopwatch.dylib" ]; then
  for side in phone watch; do
    mkdir -p "$O/assets/native-clock-$side"
    cp "$clock/native-clock-$side/idroid-stopwatch.dylib" "$O/assets/native-clock-$side/"
  done
else
  echo "build-apk.sh: no complete stopwatch pair; run scripts/build-installer.sh for companion sync"
fi
mkdir -p "$O/assets/daemons-mac"
if [ -s build/guest-dns/idroid-dns-mac ]; then
  cp build/guest-dns/idroid-dns-mac "$O/assets/daemons-mac/idroid-dns"
else
  echo "build-apk.sh: no build/guest-dns/idroid-dns-mac"
fi
if [ -s build/guest-installer/idroid-mac-input ]; then
  cp build/guest-installer/idroid-mac-input "$O/assets/daemons-mac/"
else
  echo "build-apk.sh: no build/guest-installer/idroid-mac-input"
fi
# The share sheet / Files provider payload (guest/share, built by
# scripts/build-installer.sh): a directory with nothing in it is as missing as
# no directory at all, and either warns in the form the workflow gates on.
if [ -d build/guest-installer/share/Payload ] && \
   [ -n "$(find build/guest-installer/share/Payload -type f -size +0c -print 2>/dev/null | head -1)" ]; then
  mkdir -p "$O/assets/share"
  cp -R build/guest-installer/share/Payload "$O/assets/share/"
else
  echo "build-apk.sh: no build/guest-installer/share/Payload: the iOS share sheet and Files provider are unavailable"
fi
cp LICENSE "$O/assets/LICENSE"
if [ -e .git ] && revision=$(git describe --always --exclude='*' --abbrev=64 --dirty 2>/dev/null); then
  printf '%s\n' "$revision" > "$O/assets/revision.txt"
fi

# One signing key for every build, so a new build installs over the last one.
mkdir -p build
KS=build/debug.keystore
[ -s "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass android -keypass android -alias debug -keyalg RSA \
  -keysize 2048 -validity 10000 -dname "CN=iFlip debug" >/dev/null 2>&1

./gradlew --no-daemon :app:assembleDebug
APK=app/build/outputs/apk/debug/app-debug.apk
[ -s "$APK" ] || { echo "build-apk.sh: Gradle made no $APK" >&2; exit 1; }
cp "$APK" build/apk/iflip.apk
# The compiled app classes, where the workflow's host tests take them from.
mkdir -p build/apk/classes
for d in app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes \
         app/build/intermediates/javac/debug/classes; do
  if [ -d "$d" ]; then cp -R "$d"/. build/apk/classes/; break; fi
done
# The host tests name R.string directly, so R belongs on their classpath too.
# Gradle's R jars hold only placeholder ids (all zero, which would make every
# id compare equal); the real ids are in the symbol list, R.txt. Build the
# host-test R class from that, with the same values the APK carries.
RTXT=""
for rdir in runtime_symbol_list compile_symbol_list; do
  RTXT=$(find app/build -path "*$rdir*" -name 'R.txt' 2>/dev/null | head -1)
  [ -n "$RTXT" ] && break
done
if [ -z "$RTXT" ]; then
  RTXT=$(grep -rl '^int string ' app/build --include='R.txt' 2>/dev/null | head -1)
fi
if [ -z "$RTXT" ]; then
  echo "build-apk.sh: no R.txt symbol list for the host tests" >&2
  exit 1
fi
echo "build-apk.sh: host-test R class from $RTXT"
grep -E '^int string gpu_(ok|unsupported|apps_device) ' "$RTXT" || true
mkdir -p build/apk/gen/dev/seasea/iflip
sort -k2,2 -k3,3 "$RTXT" | awk '
  BEGIN { print "package dev.seasea.iflip;"; print "public final class R {" }
  $1 == "int" && NF == 4 {
    if ($2 != type) {
      if (type != "") print "}"
      type = $2
      print "public static final class " type " {"
    }
    print "public static int " $3 " = " $4 ";"
  }
  END { if (type != "") print "}"; print "}" }' \
  > build/apk/gen/dev/seasea/iflip/R.java
javac -d build/apk/classes build/apk/gen/dev/seasea/iflip/R.java
if [ ! -s build/apk/classes/dev/seasea/iflip/R.class ]; then
  echo "build-apk.sh: no generated R class for the host tests" >&2
  exit 1
fi
# The hidden-api stubs are compile-only: none may reach the dex. A Windows SDK
# ships the reader as dexdump.exe; with neither name the check is skipped, but
# never silently: the warning is in the form the workflow gates on.
BT_VERSION="$(ls "$SDK/build-tools" 2>/dev/null | sort -V | tail -1)"
DEXDUMP="$SDK/build-tools/$BT_VERSION/dexdump"
[ -x "$DEXDUMP" ] || DEXDUMP="$DEXDUMP.exe"
if [ -x "$DEXDUMP" ]; then
  # unzip exits non-zero where no dex matches; the dex_found check below is
  # what fails the build then, with the reason.
  mkdir -p build/apk/dexcheck && (cd build/apk/dexcheck && unzip -q -o ../iflip.apk 'classes*.dex') || true
  dex_found=
  for dex in build/apk/dexcheck/classes*.dex; do
    [ -s "$dex" ] || continue
    dex_found=1
    if "$DEXDUMP" "$dex" | grep -qE "Class descriptor.*Landroid/(net/wifi/IWifiManager|bluetooth/IBluetoothManager|app/IActivityManager)"; then
      echo "build-apk.sh: compile-only hidden-api stub leaked into ${dex##*/}" >&2
      exit 1
    fi
  done
  [ -n "$dex_found" ] || { echo "build-apk.sh: no classes*.dex in build/apk/iflip.apk to check for hidden-api stubs" >&2; exit 1; }
else
  echo "build-apk.sh: no dexdump in $SDK/build-tools/$BT_VERSION: the hidden-api leak check is skipped"
fi
ls -l build/apk/iflip.apk
echo "build-apk.sh: version $VERSION_NAME ($VERSION_CODE)"
