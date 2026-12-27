# Compiling Flutter Apps in the Container

With JDK, Android SDK and Flutter SDK configured in HuliCode's Linux container (PRoot), compile Flutter Android APKs directly from source. This page uses Debian 12 (bookworm) aarch64, verified building debug APKs inside a PRoot container.

::: tip Scope
This page builds **debug APKs** (JIT mode, native ARM64 support). **Release packages** additionally need qemu translation for the AOT compiler; see [Building a Flutter Release APK in the Container](/en/advanced/build-flutter-release).
:::

::: tip Mirrors and network
This page installs and builds via China mirrors by default (faster, more stable). Mirror artifacts equal official ones: even with direct access to `dl.google.com` and other official sources, no need to revert to official config.
:::

## Environment Baseline

| Item | Value |
| --- | --- |
| System | Debian GNU/Linux 12 (bookworm) aarch64(PRoot) |
| JDK | OpenJDK 17（headless） |
| Flutter | 3.27.4 stable (git clone at tag) |
| Dart | 3.6.2（linux-arm64） |
| Gradle | Project wrapper included (8.3), no system install |
| SDK | platforms android-35，build-tools 33.0.1 + 35.0.0，platform-tools |
| aapt2 | ARM64 static build (lzhiyong/android-sdk-tools) |

## 1. Install Basic Dependencies

```bash
apt update
apt install -y openjdk-17-jdk-headless curl unzip zip git
```

Verify JDK:

```bash
java -version
# openjdk version "17..."
```

## 2. Install Android SDK

Install via a China mirror by default (faster, more stable). Except sdkmanager itself (cmdline-tools), downloaded and extracted manually, all other components install in one command by overriding sdkmanager's default repository root URL via `SDK_TEST_BASE_URL` (must end with `/`; mirror must provide `repository2-3.xml`). Both `--list` and `--install` are verified working:

```bash
# Only manual step: get sdkmanager itself (from the mirror)
mkdir -p ~/android/sdk && cd ~/android/sdk
curl -fL -C - -o clt.zip https://mirrors.cloud.tencent.com/AndroidSDK/commandlinetools-linux-13114758_latest.zip
unzip -q clt.zip
mkdir -p cmdline-tools/latest && mv cmdline-tools/* cmdline-tools/latest/

# All components install via the mirror (layout and license acceptance automatic)
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64
export ANDROID_HOME=$HOME/android/sdk
export PATH=$ANDROID_HOME/cmdline-tools/latest/bin:$PATH
export SDK_TEST_BASE_URL=https://mirrors.cloud.tencent.com/AndroidSDK/

yes | sdkmanager --install "platforms;android-35" "build-tools;33.0.1" "build-tools;35.0.0" "platform-tools"
```

::: tip Version note
The Flutter 3.27 template's `compileSdk` is 35 (needs `platforms;android-35`); `buildToolsVersion` defaults to **33.0.1** (missing it errors `Failed to find Build Tools revision 33.0.1`). build-tools 35.0.0 serves section 5's aapt2 override — optional but recommended.
:::

::: tip Mirrors vs official source
Although `SDK_TEST_BASE_URL` is a test-purpose variable (not officially documented regular config), mirror setups use it widely. Mirror-installed SDKs equal official installs: even with direct `dl.google.com` access there is no need to revert to the official flow. If it fails in specific scenarios, use the official source (below) or assemble manually.
:::

### Optional: Official Source Install

With direct `dl.google.com` access, the official standard flow also works:

```bash
mkdir -p ~/android/sdk && cd ~/android/sdk
curl -O https://dl.google.com/android/repository/commandlinetools-linux-13114758_latest.zip
unzip -q commandlinetools-linux-*.zip
mkdir -p cmdline-tools/latest && mv cmdline-tools/* cmdline-tools/latest/

export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64
export ANDROID_HOME=$HOME/android/sdk
export PATH=$ANDROID_HOME/cmdline-tools/latest/bin:$PATH

yes | sdkmanager --install "platforms;android-35" "build-tools;33.0.1" "build-tools;35.0.0" "platform-tools"
```

### Alternative: Assemble the SDK Manually from a Mirror

If the `SDK_TEST_BASE_URL` method is unavailable, download component zips from the Tencent Cloud mirror and assemble manually, ending with `build-tools/`, `platforms/`, `platform-tools/` and `cmdline-tools/` — same result as sdkmanager:

| Component | Mirror URL |
| --- | --- |
| commandlinetools | `https://mirrors.cloud.tencent.com/AndroidSDK/commandlinetools-linux-13114758_latest.zip` |
| platform-35 | `https://mirrors.cloud.tencent.com/AndroidSDK/platform-35_r02.zip` |
| build-tools 33.0.1 | `https://mirrors.cloud.tencent.com/AndroidSDK/build-tools_r33.0.1-linux.zip` |
| build-tools 35.0.0 | `https://mirrors.cloud.tencent.com/AndroidSDK/build-tools_r35_linux.zip` |
| platform-tools | `https://mirrors.cloud.tencent.com/AndroidSDK/platform-tools_r35.0.2-linux.zip` |

Large mirror downloads drop connections easily; use `curl -fL -C -` resume with retry loops. Directory assembly:

```bash
cd ~/android/sdk
# cmdline-tools: extracts to cmdline-tools/; rename to latest
unzip clt.zip && mv cmdline-tools cmdline-tools/latest   # Actual extraction layout per the zip
# platform-35: extracts to android-35/; move into platforms/
mkdir -p platforms && mv android-35 platforms/android-35
# build-tools: zip extracts to android-13/ (33.0.1) or android-15/ (35.0.0); move into the version directory
mkdir -p build-tools/33.0.1 build-tools/35.0.0
mv android-13/* build-tools/33.0.1/ && mv android-15/* build-tools/35.0.0/
# platform-tools: extracts directly, no move needed
```

## 3. Replace ARM64 Native Binaries

Google's official `aapt2`, `aidl`, `zipalign`, `adb`, etc. are x86_64 builds that cannot execute on aarch64 (architecture limit, unrelated to network); replace them with community ARM64 static builds. Download from `https://github.com/lzhiyong/android-sdk-tools/releases/download/35.0.2/android-sdk-tools-static-aarch64.zip`; if slow or failing, prefix with a GitHub proxy: `https://gh-proxy.com/https://github.com/...`

```bash
curl -L -O https://github.com/lzhiyong/android-sdk-tools/releases/download/35.0.2/android-sdk-tools-static-aarch64.zip
unzip android-sdk-tools-static-aarch64.zip -d ~/armtools35
# Overwrite build-tools (both 33.0.1 and 35.0.0) and platform-tools
cp -p ~/armtools35/build-tools/* ~/android/sdk/build-tools/35.0.0/
cp -p ~/armtools35/build-tools/* ~/android/sdk/build-tools/33.0.1/
cp -p ~/armtools35/platform-tools/* ~/android/sdk/platform-tools/
chmod +x ~/android/sdk/build-tools/*/* ~/android/sdk/platform-tools/*
```

Verify:

```bash
~/android/sdk/build-tools/35.0.0/aapt2 version   # Printing a version means OK
~/android/sdk/build-tools/35.0.0/zipalign        # Usage output means OK
```

## 4. Install Flutter SDK

Git-clone the specified tag:

```bash
git clone --depth 1 --branch 3.27.4 https://github.com/flutter/flutter.git ~/.local/flutter-3.27.4
export PATH=$PATH:~/.local/flutter-3.27.4/bin

flutter --version   # First run auto-downloads dart-sdk and engine artifacts
```

::: tip Slow dart-sdk install under PRoot
First `flutter --version` auto-downloads dart-sdk (~210MB) and extracts it. Under PRoot this may hang long (slow download/extraction, lock waits). If stuck, install manually to bypass auto-bootstrap:

```bash
cd ~/.local/flutter-3.27.4/bin/cache
EV=$(cat ../internal/engine.version)     # e.g. 82bd5b7209295a5b7ff8cae0df96e7870171e3a5
curl -fL -o dart-sdk-linux-arm64.zip \
  "https://storage.flutter-io.cn/flutter_infra_release/flutter/$EV/dart-sdk-linux-arm64.zip"
# With network access the official source also works: https://storage.googleapis.com/flutter_infra_release/flutter/$EV/dart-sdk-linux-arm64.zip
unzip -q dart-sdk-linux-arm64.zip -d .   # Extracts to dart-sdk/
rm -f dart-sdk-linux-arm64.zip
echo "$EV" > engine-dart-sdk.stamp       # Write the stamp; flutter skips auto-download
```

Verify:

```bash
~/.local/flutter-3.27.4/bin/cache/dart-sdk/bin/dart --version
# Dart SDK version: 3.6.2 ... on "linux_arm64"
```
:::

## 5. Configuration

### local.properties

`flutter create` generates it automatically (with `sdk.dir` and `flutter.sdk`); no hand-writing, just verify contents:

```bash
cat ~/workspace/<project>/android/local.properties
# sdk.dir=/root/android/sdk
# flutter.sdk=/root/.local/flutter-3.27.4
```

### Global Gradle Configuration

The aapt2 override goes in the global file, not the project's `gradle.properties`:

```bash
mkdir -p ~/.gradle
echo "android.aapt2FromMavenOverride=/root/android/sdk/build-tools/35.0.0/aapt2" > ~/.gradle/gradle.properties
```

Container usable memory is about 4G; the project `android/gradle.properties` default `-Xmx4G` may OOM — lower it:

```properties
org.gradle.jvmargs=-Xmx2G -XX:MaxMetaspaceSize=1G -XX:+HeapDumpOnOutOfMemoryError
```

### Mirror Configuration (default)

If Gradle's repository list contains `google()` (pointing at dl.google.com) and it is unreachable, dependency resolution hangs on connection timeouts. Mirror repositories are the default recommendation (faster builds); even with direct official access, no need to revert the following config:

1. **Gradle wrapper mirror**: the project `android/gradle/wrapper/gradle-wrapper.properties` `distributionUrl` defaults to `services.gradle.org`; change to a China mirror:

```
distributionUrl=https\://mirrors.huaweicloud.com/gradle/gradle-8.3-all.zip
```

2. **Dependency repository mirrors**: remove `google()` / `mavenCentral()` / `gradlePluginPortal()` from all repositories, keeping only Alibaba Cloud mirrors:

```groovy
maven { url 'https://maven.aliyun.com/repository/google' }
maven { url 'https://maven.aliyun.com/repository/central' }
maven { url 'https://maven.aliyun.com/repository/gradle-plugin' }   // Add when the plugin repository is needed
```

Five places need changing:

| File | Description |
| --- | --- |
| Project `android/settings.gradle` | pluginManagement.repositories |
| Project `android/build.gradle` | allprojects.repositories |
| `flutter SDK/packages/flutter_tools/gradle/settings.gradle.kts` | :gradle subproject repository (unchanged, AGP 7.3.0 connects to dl.google.com) |
| `flutter SDK/packages/flutter_tools/gradle/resolve_dependencies.gradle` | Dependency pre-resolution |
| `flutter SDK/packages/flutter_tools/gradle/src/main/kotlin/dependency_version_checker.gradle.kts` | Version-check buildscript |

::: warning Note
The flutter engine artifact repository (`download.flutter.io`) is auto-injected by the flutter plugin, its URL built from `FLUTTER_STORAGE_BASE_URL` — do not delete it. The five places above only handle google/mavenCentral entries. Files inside the SDK are overwritten on flutter upgrade and need re-editing.
:::

3. **Engine artifact and dependency sources**: set environment variables at build time so flutter's dart-sdk, engine artifacts and pub packages use China mirrors or official sources:

```bash
export FLUTTER_STORAGE_BASE_URL=https://storage.flutter-io.cn   # Engine artifacts via China mirror
unset PUB_HOSTED_URL    # Official pub.dev (usually directly reachable); pub.flutter-io.cn has had content-hash verification failures
```

## 6. Compile

```bash
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64
export PATH=$PATH:~/.local/flutter-3.27.4/bin
export FLUTTER_STORAGE_BASE_URL=https://storage.flutter-io.cn   # Engine artifacts via China mirror (default recommended)
unset PUB_HOSTED_URL    # Use official pub.dev (default recommended, directly reachable)

cd ~/workspace/<project>
flutter build apk --debug --target-platform android-arm64
```

The environment variables above are the default recommended config (section 5); keep them even with official-source access, no need to revert.

First builds take about 3–10 minutes (Gradle distribution, dependencies, compilation; network-dependent); incremental builds about 1–2 minutes. The Gradle daemon works under PRoot; on lock-file conflicts from daemon crashes, add `--no-daemon` or delete `~/.gradle/caches/*.lock`.

APK output on success:

```
build/app/outputs/flutter-apk/app-debug.apk
```

Verify with `aapt2 dump badging`:

```bash
~/android/sdk/build-tools/35.0.0/aapt2 dump badging build/app/outputs/flutter-apk/app-debug.apk | head -3
```

For release packages, on the same environment follow [Building a Flutter Release APK in the Container](/en/advanced/build-flutter-release) to add qemu, then build.

## FAQ

| Symptom | Cause | Fix |
| --- | --- | --- |
| `Connect to dl.google.com timed out` (long hang) | Repositories contain `google()`/`mavenCentral()` and dl.google.com is unreachable | Use mirror repositories per section 5 (default config) |
| `Could not resolve io.flutter:flutter_embedding_debug` | Same; flutter engine dependency resolution accesses dl.google.com | Same |
| `Failed to find Build Tools revision 33.0.1` | Flutter template defaults to buildTools 33.0.1, missing in SDK | Install `build-tools;33.0.1` (and replace ARM64 binaries) |
| `aapt2 ... cannot execute binary / syntax error` | Using x86 aapt2 | Confirm `aapt2FromMavenOverride` in `~/.gradle/gradle.properties` points to the ARM64 build |
| Flutter bootstrap dart-sdk download hangs / repeated lock waits | Auto download/extraction unstable under PRoot | Manually install dart-sdk and write the stamp per section 4 |
| `Downloaded archive for xxx had wrong content-hash` (pub retries) | Pub mirror returns corrupted packages | `unset PUB_HOSTED_URL` for official pub.dev and clear `~/.pub-cache` |
| `flutter doctor` Android toolchain check times out | Doctor verifies dl.google.com online via sdkmanager internally | Normal when dl.google.com is unreachable; does not affect builds |
| Gradle lock-file conflict | Previous build exited abnormally | Delete `~/.gradle/caches/*.lock` or add `--no-daemon` |
| No progress when piping build output | `\| tail` buffers output | Run the build directly without tail; failures show in the first 1–3 minutes of dependency resolution |

## Limits and Notes

- **Release packages need extra config**: Android AOT gen_snapshot is linux-x64 only; follow [Building a Flutter Release APK in the Container](/en/advanced/build-flutter-release) to run it via qemu translation; or use remote builds like GitHub Actions (`flutter build apk --release` on x64).
- The `flutter create` template uses `compileSdk=35`, `buildToolsVersion=33.0.1`; confirm corresponding SDK components are installed before modifying the template.
- Slow extraction of many small files under PRoot (dart-sdk, dependency caches) is normal; do not mistake it for a hang.
- If dependency resolution keeps failing, `curl -sI` the repository URLs individually for reachability, then check repository order.
