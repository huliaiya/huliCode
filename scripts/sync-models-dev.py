#!/usr/bin/env python3
"""CI 定时执行：抓取 models.dev 的完整模型元数据并保存到 data/models.json。

仅抓取与保存全量元数据，不触碰 app 内置的 api.official.json。
网络或解析失败以非零退出，不覆盖旧文件。
"""

import json
import os
import sys
import urllib.request

MODELS_DEV_URL = "https://models.dev/api.json"
TARGET_PATH = os.path.abspath(
    os.path.join(os.path.dirname(__file__), "..", "data", "models.json")
)
UA = "hulicode-models-sync"
MAX_RESPONSE_BYTES = 64 * 1024 * 1024
MIN_PROVIDERS = 20
MIN_MODELS = 200


def fetch_remote() -> dict:
    print(f"拉取 {MODELS_DEV_URL} ...")
    req = urllib.request.Request(MODELS_DEV_URL, headers={"User-Agent": UA})
    with urllib.request.urlopen(req, timeout=30) as resp:
        raw = resp.read(MAX_RESPONSE_BYTES + 1)
    if len(raw) > MAX_RESPONSE_BYTES:
        raise ValueError(f"响应超过 {MAX_RESPONSE_BYTES} 字节上限")
    return json.loads(raw.decode("utf-8"))


def main() -> int:
    try:
        remote = fetch_remote()
    except Exception as e:
        print(f"拉取或解析 models.dev 失败: {e}")
        return 1

    if not isinstance(remote, dict) or len(remote) < MIN_PROVIDERS:
        print("远端返回非字典或供应商数骤降，放弃写入")
        return 1
    total_models = 0
    for pid, pv in remote.items():
        if not isinstance(pid, str) or not isinstance(pv, dict) or not isinstance(pv.get("models"), dict):
            print(f"远端供应商 {pid!r} 结构异常，放弃写入")
            return 1
        total_models += len(pv["models"])
    if total_models < MIN_MODELS:
        print(f"远端模型总数 {total_models} 骤降，放弃写入")
        return 1
    # 与已有文件比对，防上游异常数据整体替换目录（骤降 >20% 拒绝）
    if os.path.isfile(TARGET_PATH):
        try:
            with open(TARGET_PATH, encoding="utf-8") as f:
                old = json.load(f)
            old_models = sum(len(v.get("models", {})) for v in old.values() if isinstance(v, dict))
            if old_models and total_models < old_models * 0.8:
                print(f"模型数 {old_models} -> {total_models} 骤降超过 20%，放弃写入")
                return 1
        except (OSError, json.JSONDecodeError):
            pass

    os.makedirs(os.path.dirname(TARGET_PATH), exist_ok=True)
    with open(TARGET_PATH, "w", encoding="utf-8") as f:
        json.dump(remote, f, ensure_ascii=False, separators=(",", ":"))

    print(f"已成功同步完整元数据至 {TARGET_PATH}")
    print(f"包含 {len(remote)} 个供应商，共计 {total_models} 个模型")
    return 0


if __name__ == "__main__":
    sys.exit(main())
