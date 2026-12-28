# Compiling Android Apps in the Container

With JDK and Android SDK configured in HuliCode's Linux container, you can compile Android apps directly from source. This page uses Debian 12 (bookworm) aarch64 as the example; Ubuntu, Arch and other distributions work the same.

::: tip Prefer a custom Debian / Ubuntu image
The built-in Alpine container uses musl libc; compiling Android apps under PRoot needs extra handling (see the supplement at the end). For importing custom images see [Containers and Images](/en/guide/container).
:::

## Environment Baseline

| Item | Value |
| --- | --- |
| System | Debian GNU/Linux 12 (bookworm) aarch64 |
| JDK | OpenJDK 17 |
| Gradle | Project wrapper included, no system install needed |
| SDK | Android 36 / build-tools 35.0.0 |
| aapt2 | ARM64 static build 35.0.2 (community build) |

## 1. Install Basic Dependencies

```bash
apt update
apt install -y openjdk-17-jdk-headless curl wget unzip ripgrep
```

Verify JDK:

```bash
/usr/lib/jvm/java-17-openjdk-arm64/bin/java -version
# Should print openjdk version "17..."
```

## 2. Install Android SDK

Install via a China mirror by default (faster, more stable). Except sdkmanager itself (cmdline-tools), which is downloaded and extracted manually, all other components install in one command by overriding sdkmanager's default repository root URL via the `SDK_TEST_BASE_URL` environment variable (must end with `/`; the mirror must provide `repository2-3.xml`). Both `--list` and `--install` are verified working:

```bash
# Only manual step: get sdkmanager itself (from the mirror)
mkdir -p ~/android/sdk && cd ~/android/sdk
curl -fL -C - -o clt.zip https://mirrors.cloud.tencent.com/AndroidSDK/commandlinetools-linux-13114758_latest.zip
unzip -q clt.zip
mkdir -p cmdline-tools/latest && mv cmdline-tools/* cmdline-tools/latest/

# All components install via the mirror (directory layout and license acceptance handled automatically)
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64
export ANDROID_HOME=$HOME/android/sdk
export PATH=$ANDROID_HOME/cmdline-tools/latest/bin:$PATH
export SDK_TEST_BASE_URL=https://mirrors.cloud.tencent.com/AndroidSDK/

yes | sdkmanager --install "platforms;android-36" "build-tools;35.0.0" "platform-tools"
```

::: tip Version note
Choose component versions per the target project's `compileSdk` and `buildToolsVersion`; this page's example is Android 36 / build-tools 35.0.0.
:::

::: tip Mirrors vs official source
Although `SDK_TEST_BASE_URL` is a test-purpose environment variable (not an officially documented regular config), mirror setups use it widely. Mirror-installed SDKs equal official installs: even with direct `dl.google.com` access there is no need to revert to the official flow. If this method fails in specific scenarios, use the official source (below) or assemble manually.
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

yes | sdkmanager --install "platforms;android-36" "build-tools;35.0.0" "platform-tools"
```

### Alternative: Assemble the SDK Manually from a Mirror

If the `SDK_TEST_BASE_URL` method is unavailable, download component zips from the Tencent Cloud mirror and assemble manually, ending with `build-tools/`, `platforms/` and `platform-tools/` directories — same result as sdkmanager:

| Component | Mirror URL |
| --- | --- |
| commandlinetools | `https://mirrors.cloud.tencent.com/AndroidSDK/commandlinetools-linux-13114758_latest.zip` |
| platform-36 | `https://mirrors.cloud.tencent.com/AndroidSDK/platform-36_r01.zip` |
| build-tools 35.0.0 | `https://mirrors.cloud.tencent.com/AndroidSDK/build-tools_r35_linux.zip` |
| platform-tools | `https://mirrors.cloud.tencent.com/AndroidSDK/platform-tools_r35.0.2-linux.zip` |

```bash
cd /workspace
curl -L -O https://mirrors.cloud.tencent.com/AndroidSDK/platform-36_r01.zip
curl -L -O https://mirrors.cloud.tencent.com/AndroidSDK/build-tools_r35_linux.zip
curl -L -O https://mirrors.cloud.tencent.com/AndroidSDK/platform-tools_r35.0.2-linux.zip

# 1) build-tools: the zip extracts to android-15/; move contents to build-tools/35.0.0/
unzip build-tools_r35_linux.zip -d ~/android/sdk
mkdir -p ~/android/sdk/build-tools/35.0.0
mv ~/android/sdk/android-15/* ~/android/sdk/build-tools/35.0.0/

# 2) platform: extracts to android-36/
unzip platform-36_r01.zip -d ~/android/sdk
mkdir -p ~/android/sdk/platforms
mv ~/android/sdk/android-36 ~/android/sdk/platforms/android-36

# 3) platform-tools: extracts directly to platform-tools/, no move needed
unzip platform-tools_r35.0.2-linux.zip -d ~/android/sdk

ls ~/android/sdk   # Should show build-tools/ platforms/ platform-tools/
```

## 3. Replace ARM64 Native Binaries

Google's official `aapt2`, `adb`, etc. are x86_64 builds that cannot run on aarch64; replace them with community-maintained ARM64 static builds.

Download from `https://github.com/lzhiyong/android-sdk-tools/releases/download/35.0.2/android-sdk-tools-static-aarch64.zip`. If slow or failing, prefix the original link with a GitHub proxy (verified working, 2026-08):

| Acceleration service | Usage |
| --- | --- |
| gh-proxy.com | `https://gh-proxy.com/https://github.com/...` |
| ghproxy.vip | `https://ghproxy.vip/https://github.com/...` |

```bash
# Example: accelerated download via gh-proxy.com
curl -L -O https://gh-proxy.com/https://github.com/lzhiyong/android-sdk-tools/releases/download/35.0.2/android-sdk-tools-static-aarch64.zip
# Download directly when the container reaches GitHub
# curl -L -O https://github.com/lzhiyong/android-sdk-tools/releases/download/35.0.2/android-sdk-tools-static-aarch64.zip
unzip /workspace/android-sdk-tools-static-aarch64.zip -d ~/armtools35
```

Replace the SDK binaries:

```bash
cp -p ~/armtools35/build-tools/* ~/android/sdk/build-tools/35.0.0/
cp -p ~/armtools35/platform-tools/* ~/android/sdk/platform-tools/
```

Verify `aapt2` runs:

```bash
~/android/sdk/build-tools/35.0.0/aapt2 version
# Should print the version without errors
```

## 4. Configuration

### local.properties (project root)

```bash
echo "sdk.dir=/root/android/sdk" > /workspace/local.properties
```

This file is usually already `.gitignore`d and will not pollute the repository.

### Global Gradle Configuration

Write the aapt2 override to the global file, not the project's `gradle.properties`:

```bash
mkdir -p ~/.gradle
echo "android.aapt2FromMavenOverride=/root/android/sdk/build-tools/35.0.0/aapt2" > ~/.gradle/gradle.properties
```

### apt Sources (optional)

The container may not reach official sources by default; switch to a China mirror:

```
URIs: http://mirrors.ustc.edu.cn/debian
URIs: http://mirrors.ustc.edu.cn/debian-security
```

### Downloading a Gradle Distribution (optional)

Projects using the Gradle wrapper need no system Gradle, but bootstrapping a new project needs a distribution first. When the official `https://services.gradle.org/distributions/gradle-8.11.1-bin.zip` is slow, use a mirror:

- Huawei Cloud: `https://mirrors.huaweicloud.com/gradle/gradle-8.11.1-bin.zip`
- Tencent Cloud: `https://mirrors.cloud.tencent.com/gradle/gradle-8.11.1-bin.zip`

```bash
curl -L -o /workspace/gradle.zip https://mirrors.huaweicloud.com/gradle/gradle-8.11.1-bin.zip
unzip gradle.zip -d /workspace/tools
/workspace/tools/gradle-8.11.1/bin/gradle --version   # Use it to build or generate the wrapper
```

## 5. Compile

```bash
cd /workspace
JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64 \
ANDROID_HOME=/root/android/sdk \
./gradlew assembleDebug
```

When dependency downloads are slow, switch to Alibaba Cloud mirrors in `settings.gradle.kts` under `dependencyResolutionManagement.repositories` (AGP pulls from `google()` / `mavenCentral()` by default):

```kotlin
maven { url = uri("https://maven.aliyun.com/repository/google") }
maven { url = uri("https://maven.aliyun.com/repository/central") }
maven { url = uri("https://maven.aliyun.com/repository/gradle-plugin") }
```

First builds take about 10–15 minutes (dependency downloads plus Kotlin compilation); incremental builds 1–2 minutes afterwards. The Gradle daemon works normally under PRoot and speeds incremental builds; if daemon crashes cause lock-file conflicts, add `--no-daemon` for that run.

On success the APK output path depends on project config, usually:

```
app/build/outputs/apk/<flavor>/debug/app-<flavor>-debug.apk
```

## FAQ

| Symptom | Cause | Fix |
| --- | --- | --- |
| `JAVA_HOME is not set` | Environment variable unset | Add `JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64` on the command line |
| `SDK location not found` | Missing local.properties | Create `local.properties` with `sdk.dir=/root/android/sdk` |
| `aapt2 syntax error` | Using x86 aapt2 | Confirm `aapt2FromMavenOverride` in `~/.gradle/gradle.properties` points to the ARM build |
| `Failed to install build-tools` | AGP online verification failed | Confirm the project's required build-tools version is installed locally |
| apt download 403 | Mirror temporarily unavailable | Switch mirrors (Tsinghua → USTC) |
| Gradle lock-file conflict | Previous build exited abnormally | Delete `~/.gradle/caches/*.lock`, or add `--no-daemon` |

## Supplement: Fixing the Built-in Alpine Container

Compiling Android apps in the built-in Alpine container may hit `Failed to delete /tmp/tempdir_*`. AGP's apkzlib `TemporaryFile` deletes temp directories with `File.delete()`, which can fail under PRoot. Custom Debian images are unaffected.

::: warning Version-specific
The code below targets apkzlib in Gradle 8.11.1 / AGP 8.x (package `com.android.tools.build.apkzlib.bytestorage.TemporaryFile`). Other versions may differ in package path and internals; adjust per the actual jar's decompiled structure.
:::

Replace `File.delete()` with `Files.delete()` (via unlinkat, bypassing the underlying deletion failure):

```java
package com.android.tools.build.apkzlib.bytestorage;

import com.google.common.base.Preconditions;
import java.io.Closeable;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;

public class TemporaryFile implements Closeable {
    private boolean deleted;
    private final File file;

    public TemporaryFile(File file) {
        this.deleted = false;
        this.file = file;
    }

    public File getFile() {
        Preconditions.checkState(!this.deleted, "File already deleted");
        return this.file;
    }

    @Override
    public void close() throws IOException {
        if (this.deleted) {
            return;
        }
        this.deleted = true;
        deleteFile(this.file);
    }

    private void deleteFile(File f) throws IOException {
        if (f.isDirectory()) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File kid : kids) {
                    deleteFile(kid);
                }
            }
        }
        if (f.exists()) {
            try {
                Files.delete(f.toPath());
            } catch (NoSuchFileException e) {
                // Ignore if already deleted
            } catch (IOException e) {
                if (!f.delete()) {
                    throw new IOException("Failed to delete '" + f.getAbsolutePath() + "'", e);
                }
            }
        }
    }
}
```

Compile this source and replace the `.class` file back into the Gradle cache's `instrumented-apkzlib-*.jar`.

## Render Compose Previews with Android CLI

The repo integrates Google Android CLI Compose Preview rendering: when changing UI you can render `@Preview` composables to PNG for a visual check without an IDE or emulator. Preview entries live in `app/src/debug/java/com/hulicode/preview/HulicodePreviews.kt` (debug only, never in release builds) and cover the main bottom bar (default/MIUI/dark), settings bottom clearance, the chat picker, and sub tab bars in all three styles. The official skills are vendored under `.skills/` (including `android-cli`; see `.skills/README.md`) for AI coding tools to pick up on their own.

```bash
scripts/android-cli-preview.sh            # render all previews
scripts/android-cli-preview.sh ChatPickerPreview   # render one (function name or full FQN)
```

Output (PNG + component-tree JSON) goes to `build/android-cli-previews/`, which is git-ignored. The script locates the Android CLI automatically (common paths such as `~/.local/bin/android`); install Android CLI the official way and prepare JDK/Gradle before the first run. Rendering goes through the Gradle daemon, so sandboxes that block local sockets may not run it — use GitHub Actions or a local terminal with the same script instead.

### In the app (built-in tool + skills)

HuliCode ships a built-in `androidCli` tool plus Google's official Android skills, so the AI picks them up on its own when building Android software: after changing Compose UI it uses `preview_list` to find `@Preview`s and `preview_render` to render PNGs and visually check them (occlusion/spacing/selected states) before claiming completion; it can also `skills_add` more official skills (synced into the skills directory automatically), `analyze` APKs, and `docs_search` the official docs.

The current execution environment (local container or remote SSH) needs the Android CLI binary, JDK 17, and the Android SDK. Ask the AI to run the `androidCli` `status` action first; if the CLI is missing, `install` sets it up the official way (downloads and runs the official script, confirmed per call). The tool can be toggled under Settings → Tool authorization → Tool management (on by default); official skills are managed under Settings → Skills.
