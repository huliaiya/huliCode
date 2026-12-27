# Building a Flutter Release APK in the Container

[Compiling Flutter Apps in the Container](/en/advanced/build-flutter-app) completed the debug build chain. This page adds **release packages** in the same Debian 12 (bookworm) aarch64 PRoot container: run Flutter's x64-only AOT compiler via qemu user-mode translation to produce release APKs locally, verified in-container.

::: tip Scope
This page builds **android-arm64** release packages with Flutter 3.27.4 (Dart 3.6.2) + Android SDK 35. android-arm / android-x64 work the same (swap in each target's linux-x64 gen_snapshot); profile packages use `android-arm64-profile/linux-x64/gen_snapshot`, same mechanism.
:::

::: tip Mirrors and network
qemu and x86_64 runtime libraries download from China mirrors. Mirror artifacts equal official ones: even with direct official access, no need to revert config.
:::

## Environment Baseline

| Item | Value |
| --- | --- |
| System | Debian GNU/Linux 12 (bookworm) aarch64(PRoot) |
| Flutter | 3.27.4 stable（Dart 3.6.2） |
| SDK | platforms android-35，build-tools 35.0.0 |
| qemu | qemu-user-static 7.2（Debian 1:7.2+dfsg-7+deb12u18+b3） |
| x86_64 runtime | libc6 2.36 (amd64) |

::: tip Prerequisite
First follow [Compiling Flutter Apps in the Container](/en/advanced/build-flutter-app) sections 1–5 to install JDK, Android SDK (including ARM64 binary replacement), Flutter SDK and mirror config, confirm debug APKs build, then continue here.
:::

## Why Release Packages Do Not Build by Default

Flutter release builds call `gen_snapshot` to AOT-compile Dart to machine code. The tool ships per host platform, and officially only a `linux-x64` build exists for Android targets, so the engine artifact directory has just this subdirectory:

```
bin/cache/artifacts/engine/android-arm64-release/
└── linux-x64/gen_snapshot
```

On Linux ARM64 hosts Flutter looks for `android-arm64-release/linux-arm64/gen_snapshot`; the directory does not exist and the build fails directly:

```
Target android_aot_release_android-arm64 failed:
  Failed to find ".../android-arm64-release/linux-arm64/gen_snapshot" in the search path.
```

This is not a configuration problem; upstream still does not support Linux ARM64 hosts. gen_snapshot's AOT snapshots embed the Dart SDK version hash verified by runtime `libflutter.so`, so **another Flutter version's gen_snapshot cannot substitute** (`Invalid SDK hash` or snapshot version mismatch); community builds likewise bind to their Flutter versions.

Only one viable approach: run the x64 gen_snapshot locally via qemu user-mode translation.

## 1. Install the qemu User-mode Emulator

Plain `apt install qemu-user-static` drags in systemd updates, unnecessary in a container. Instead download only the deb and unpack to a standalone directory:

```bash
cd /tmp
apt-get download qemu-user-static            # ~56 MB, via the container's configured mirror
mkdir -p /opt/qemu-user-static
dpkg-deb -x qemu-user-static_*.deb /opt/qemu-user-static
/opt/qemu-user-static/usr/bin/qemu-x86_64-static --version
# qemu-x86_64 version 7.2.22 (Debian 1:7.2+dfsg-7+deb12u18+b3)
```

Optional: symlink for convenience (container PATH lacks `/usr/local/bin`; absolute paths also work):

```bash
ln -sf /opt/qemu-user-static/usr/bin/qemu-x86_64-static /usr/local/bin/qemu-x86_64-static
```

## 2. Add x86_64 Runtime Libraries

gen_snapshot is a dynamically linked x86_64 program depending only on the loader and libc, but the container has no x86_64 libraries:

```bash
qemu-x86_64-static <gen_snapshot> --version
# qemu-x86_64-static: Could not open '/lib64/ld-linux-x86-64.so.2': No such file or directory
```

::: warning Note
qemu's `-L <prefix>` and `QEMU_LD_PREFIX` are verified ineffective for this binary (it still finds the loader by absolute path); libraries must go to system paths.
:::

Get amd64 libc6 from a Debian mirror:

```bash
cd /tmp
curl -fsSL -o libc6-amd64.deb \
  http://mirrors.huaweicloud.com/debian/pool/main/g/glibc/libc6_2.36-9+deb12u14_amd64.deb
mkdir -p /opt/x86_64-root
dpkg-deb -x libc6-amd64.deb /opt/x86_64-root

# Place in system library paths (container /lib symlinks to usr/lib)
mkdir -p /usr/lib/x86_64-linux-gnu /lib64
cp -a /opt/x86_64-root/lib/x86_64-linux-gnu/. /usr/lib/x86_64-linux-gnu/
ln -sfn ../lib/x86_64-linux-gnu/ld-linux-x86-64.so.2 /lib64/ld-linux-x86-64.so.2
```

Verify:

```bash
qemu-x86_64-static ~/.local/flutter-3.27.4/bin/cache/artifacts/engine/android-arm64-release/linux-x64/gen_snapshot --version
# Dart SDK version: 3.6.2 (stable) ... on "linux_simarm64"
```

`linux_simarm64` in the output means x64 host, arm64 target — exactly what android-arm64 release needs.

## 3. Replace gen_snapshot with a qemu Wrapper Script

Keep and rename the original binary; forward via a shell script:

```bash
R=~/.local/flutter-3.27.4/bin/cache/artifacts/engine/android-arm64-release
Q=/opt/qemu-user-static/usr/bin/qemu-x86_64-static

mv $R/linux-x64/gen_snapshot $R/linux-x64/gen_snapshot.x64-real
cat > $R/linux-x64/gen_snapshot <<EOF
#!/bin/sh
exec $Q "\$(dirname "\$0")/gen_snapshot.x64-real" "\$@"
EOF
chmod +x $R/linux-x64/gen_snapshot

# Flutter picks directories by host platform; put a copy under linux-arm64 too
mkdir -p $R/linux-arm64
cp -a $R/linux-x64/. $R/linux-arm64/
```

::: warning Note
After `flutter upgrade` or `flutter precache` reinstalls engine artifacts, both directories are overwritten; redo this section.
:::

## 4. Compile

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64
export PATH=$PATH:~/.local/flutter-3.27.4/bin
export FLUTTER_STORAGE_BASE_URL=https://storage.flutter-io.cn   # Engine artifacts via China mirror (default recommended)
unset PUB_HOSTED_URL    # Use official pub.dev (default recommended, directly reachable)

cd ~/workspace/<project>
flutter build apk --release --target-platform android-arm64
```

The variables above are the default recommended config (same as debug tutorial section 5); keep them even with official access.

Artifact:

```
build/app/outputs/flutter-apk/app-release.apk
```

First builds take about 15 minutes, mostly downloading release-only Gradle dependencies (lint, kotlin-compiler, intellij-core, etc.), network-dependent. AOT via single-threaded qemu translation takes about 2–3 minutes, producing `build/app/intermediates/flutter/release/arm64-v8a/app.so`; packaging/signing takes tens of seconds. qemu translation is slower than native x64 but not the main cost; incremental builds are much faster.

## 5. Verify the Artifact

```bash
A=~/workspace/<project>/build/app/outputs/flutter-apk/app-release.apk

~/android/sdk/build-tools/35.0.0/aapt2 dump badging $A | head -3
unzip -l $A | grep 'lib/.*\.so'
~/android/sdk/build-tools/35.0.0/apksigner verify --print-certs $A
```

Normally `aapt2` prints `package` and `minSdkVersion` / `targetSdkVersion`, `unzip -l` shows the files below (proving AOT), and `apksigner` exits 0:

```
lib/arm64-v8a/libapp.so
lib/arm64-v8a/libflutter.so

Signer #1 certificate DN: ...
```

- `lib/arm64-v8a/libapp.so` exists, proving a true AOT artifact (debug packages lack this file).
- Only the `arm64-v8a` ABI, matching `--target-platform android-arm64`.
- Without release signing configured, Gradle auto-signs with the debug keystore for install verification; formal releases need `android/key.properties` and a keystore per Flutter's official docs.

## FAQ

| Symptom | Cause | Fix |
| --- | --- | --- |
| `Failed to find .../android-arm64-release/linux-arm64/gen_snapshot` | Section 3 not done, or engine artifacts reinstalled over it | Redo the wrapper script per section 3 |
| `qemu-x86_64-static: Could not open '/lib64/ld-linux-x86-64.so.2'` | Missing x86_64 glibc, or trying to bypass with `-L` | Place libraries in `/usr/lib/x86_64-linux-gnu` and `/lib64` per section 2 |
| AOT stage long silent with high CPU | qemu translating; normal | Wait, do not interrupt |
| `Invalid SDK hash` / snapshot version mismatch | Using another Flutter version's gen_snapshot | Must use the current SDK's bundled x64 binary |
| Release build reports missing signing | Project has no release signing configured | Configure `android/key.properties` and keystore, or first produce a debug-signed build to verify the chain |

## Limits and Notes

- **This page covers android-arm64 only**: other ABIs and profile packages follow the same directory mapping; verify yourself before formal packaging.
- **Redo section 3 after engine artifact reinstalls**: `flutter upgrade` and `flutter precache` overwrite the qemu wrapper script.
