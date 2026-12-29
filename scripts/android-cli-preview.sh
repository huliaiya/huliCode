#!/usr/bin/env bash
# 用 Google Android CLI 把 Compose @Preview 渲染成 PNG（无需 IDE / 模拟器）。
# 用法：
#   scripts/android-cli-preview.sh                 # 渲染全部 Hulicode 预览
#   scripts/android-cli-preview.sh list            # 列出可用预览
#   scripts/android-cli-preview.sh <PreviewName>   # 只渲染一个（函数名或完整 FQN）
# 输出默认在 build/android-cli-previews/（已 gitignore）。
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

find_android_cli() {
  if [ -n "${ANDROID_CLI:-}" ] && [ -x "${ANDROID_CLI}" ]; then
    printf '%s\n' "$ANDROID_CLI"; return
  fi
  if command -v android >/dev/null 2>&1; then
    command -v android; return
  fi
  for candidate in \
    "$HOME/workspace/tools/android-cli/android" \
    "$HOME/.local/bin/android" \
    "$ROOT/.android-cli/android"; do
    if [ -x "$candidate" ]; then printf '%s\n' "$candidate"; return; fi
  done
  return 1
}

if ! ANDROID_BIN="$(find_android_cli)"; then
  cat >&2 <<'EOF'
未找到 Android CLI。安装（Linux x86_64，不要 curl | bash 直管执行：
先下载到文件、核对来源与 shebang，再执行并验证版本）：
  tmp="$(mktemp)"
  curl --proto '=https' --proto-redir '=https' -fsSL --max-filesize 5242880 \
    -o "$tmp" https://dl.google.com/android/cli/latest/linux_x86_64/install.sh
  head -1 "$tmp"   # 应为 shebang；不是就删掉不要执行
  bash "$tmp" && rm -f "$tmp"
  ~/.local/bin/android --version
或把二进制放到 ~/workspace/tools/android-cli/android，
或用 ANDROID_CLI=/path/to/android 指定。
EOF
  exit 127
fi

# Gradle 需要 JDK 17 + Android SDK；Merlin 环境装在工作区 toolchain，自动识别。
if [ -z "${JAVA_HOME:-}" ]; then
  for candidate in "$HOME/workspace/tools/jdk" "$HOME"/workspace/toolchain/jdk-*; do
    if [ -x "$candidate/bin/java" ]; then export JAVA_HOME="$candidate"; break; fi
  done
fi
[ -n "${JAVA_HOME:-}" ] && export PATH="$JAVA_HOME/bin:$PATH"
if [ -z "${ANDROID_HOME:-}" ] && [ -d "$HOME/workspace/toolchain/android-sdk" ]; then
  export ANDROID_HOME="$HOME/workspace/toolchain/android-sdk"
  export ANDROID_SDK_ROOT="$ANDROID_HOME"
fi
if [ -z "${GRADLE_USER_HOME:-}" ] && [ -d "$HOME/workspace/tools/gradle-home" ]; then
  export GRADLE_USER_HOME="$HOME/workspace/tools/gradle-home"
fi
if [ ! -f "$ROOT/local.properties" ] && [ -n "${ANDROID_HOME:-}" ]; then
  printf 'sdk.dir=%s\n' "$ANDROID_HOME" > "$ROOT/local.properties"
fi

# 沙箱出口是带认证的代理时，Java 直连会失败；起本地转发给 Gradle 用。
# 凭据只从环境变量读，不落盘。普通环境无 https_proxy 时跳过。
# 预览只需 debug 单变体，压低内存避免小机器上 daemon 被杀（CI 构建不受影响）。
GRADLE_ARGS=(
  "-Dorg.gradle.jvmargs=-Xmx1024m -XX:MaxMetaspaceSize=256m"
  "-Dorg.gradle.workers.max=1"
  "--no-parallel"
  "--no-daemon"
)
RELAY_PID=""
RELAY_LOG=""
cleanup_relay() {
  [ -n "$RELAY_PID" ] && kill "$RELAY_PID" 2>/dev/null || true
  [ -n "$RELAY_LOG" ] && rm -f "$RELAY_LOG" || true
}
trap cleanup_relay EXIT
if [ -n "${https_proxy:-}${HTTPS_PROXY:-}" ] && command -v python3 >/dev/null 2>&1; then
  RELAY_PORT="${ANDROID_CLI_PROXY_PORT:-18080}"
  # 安全临时文件：mktemp 以 O_EXCL+0600 创建随机名日志，防可预测
  # /tmp 路径被预置符号链接重定向写入（旧版固定 /tmp/...log）。
  RELAY_LOG="$(mktemp "${TMPDIR:-/tmp}/android-cli-proxy-relay.XXXXXX.log")"
  python3 "$ROOT/scripts/android-cli-proxy-relay.py" "$RELAY_PORT" >"$RELAY_LOG" 2>&1 &
  RELAY_PID=$!
  sleep 1
  if kill -0 "$RELAY_PID" 2>/dev/null; then
    GRADLE_ARGS+=(
      "-Dhttp.proxyHost=127.0.0.1" "-Dhttp.proxyPort=$RELAY_PORT"
      "-Dhttps.proxyHost=127.0.0.1" "-Dhttps.proxyPort=$RELAY_PORT"
    )
    export GRADLE_OPTS="${GRADLE_OPTS:-} -Dhttp.proxyHost=127.0.0.1 -Dhttp.proxyPort=$RELAY_PORT -Dhttps.proxyHost=127.0.0.1 -Dhttps.proxyPort=$RELAY_PORT"
  else
    RELAY_PID=""
  fi
fi

OUT_DIR="${ANDROID_PREVIEW_OUT:-$ROOT/build/android-cli-previews}"
mkdir -p "$OUT_DIR"

PREVIEWS=(
  MainBottomBarDefaultPreview
  MainBottomBarMiuiPreview
  MainBottomBarDarkPreview
  SettingsBottomClearancePreview
  ChatPickerPreview
  SubTabBarDefaultPreview
  SubTabBarLiquidGlassPreview
  SubTabBarMiuiPreview
)

if [ "${1:-}" = "list" ]; then
  "$ANDROID_BIN" preview list :app -- "${GRADLE_ARGS[@]}"
  exit $?
fi

args=()
if [ $# -gt 0 ]; then
  for name in "$@"; do
    case "$name" in
      *.*) args+=("--fqn=$name") ;;
      *) args+=("--fqn=com.hulicode.preview.HulicodePreviewsKt.$name") ;;
    esac
  done
else
  for name in "${PREVIEWS[@]}"; do
    args+=("--fqn=com.hulicode.preview.HulicodePreviewsKt.$name")
  done
fi

echo "Android CLI: $ANDROID_BIN"
"$ANDROID_BIN" --version || true
echo "渲染预览到: $OUT_DIR"
"$ANDROID_BIN" preview render :app "${args[@]}" --component-tree --output="$OUT_DIR" -- "${GRADLE_ARGS[@]}"
