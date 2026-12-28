#!/usr/bin/env python3
"""校验仓库远程数据文件（data/providers.json、data/sponsors.json 及内置副本）。

App 启动时会经镜像/CDN 拉取 data/providers.json 作为供应商预设，仓库侧
先把内容钉死：已知 id 的 baseUrl 主机钉扎、https 强制、websiteUrl/赞助
链接主机白名单、条数与长度上限、id 不重复。镜像投毒的运行时校验在
App 侧（RepoDataFetcher/ProviderPresetLibrary），本脚本守的是源头数据
不被误改/投毒进仓库。

用法：python3 scripts/check-data-files.py（退出码 0=通过，1=有问题）
"""

import json
import os
import re
import sys
import urllib.parse

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

# 已知预设 id -> 钉扎表（与 App 侧 ProviderPresetLibrary.PINNED_PROVIDERS
# 同口径：主机/端口/路径/type/models 全钉，改任一项须两边同步并说明）
PINNED_PROVIDERS = {
    "hulicode": {
        "hosts": {"aiapi.huliaiya.icu"},
        "ports": {None, 443},
        "paths": {"", "/"},
        "types": {"OPENAI"},
        "models": set(),
    }
}
ALLOWED_WEBSITE_HOSTS = {"qun.qq.com"}
ALLOWED_SPONSOR_HOSTS = {"afdian.com"}
SPONSOR_LINK_PATH_RE = re.compile(r"^/(a|u)/[A-Za-z0-9_-]{1,64}$")
IMAGE_PATH_RE = re.compile(r"^/[A-Za-z0-9_\-./]+\.(png|jpg|jpeg|webp|gif)$", re.I)
ID_RE = re.compile(r"^[a-z0-9][a-z0-9_-]*$")

errors = []


def https_host(url, allowed, what):
    if not isinstance(url, str) or len(url) > 2048:
        errors.append(f"{what}: URL 缺失或过长")
        return None
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme != "https" or parsed.hostname not in allowed:
        errors.append(f"{what}: 须为 https 且主机在白名单 {sorted(allowed)}，实际 {url!r}")
    if parsed.username or parsed.password:
        errors.append(f"{what}: URL 不得带凭据")
    if parsed.port not in (None, 443):
        errors.append(f"{what}: 端口须为默认 443，实际 {parsed.port}")
    if parsed.fragment:
        errors.append(f"{what}: URL 不得带 fragment")
    return parsed


def check_sponsor_url(url, what, image=False):
    """与 App 侧 SponsorCatalog.sanitizeSponsorUrl 同口径。"""
    if not isinstance(url, str) or len(url) > 2048:
        errors.append(f"{what}: URL 缺失或过长")
        return
    parsed = urllib.parse.urlparse(url)
    host = parsed.hostname or ""
    if image:
        host_ok = host == "afdiancdn.com" or (
            host.endswith(".afdiancdn.com")
            and host[: -len(".afdiancdn.com")]
            and "." not in host[: -len(".afdiancdn.com")]
        )
        path_ok = bool(IMAGE_PATH_RE.match(parsed.path or ""))
    else:
        host_ok = host == "afdian.com"
        path_ok = bool(SPONSOR_LINK_PATH_RE.match(parsed.path or ""))
    if (
        parsed.scheme != "https"
        or not host_ok
        or not path_ok
        or parsed.username
        or parsed.password
        or parsed.query
        or parsed.fragment
        or parsed.port not in (None, 443)
    ):
        errors.append(f"{what}: 不符合赞助链接白名单（主机/路径/端口），实际 {url!r}")


def check_providers(path):
    with open(path, encoding="utf-8") as f:
        data = json.load(f)
    rel = os.path.relpath(path, ROOT)
    if not isinstance(data, list) or not (1 <= len(data) <= 20):
        errors.append(f"{rel}: 应为 1..20 条的数组")
        return
    seen = set()
    for item in data:
        if not isinstance(item, dict):
            errors.append(f"{rel}: 条目不是对象: {item!r}")
            continue
        pid = item.get("id")
        if not isinstance(pid, str) or not ID_RE.match(pid):
            errors.append(f"{rel}: id 不合法: {pid!r}")
            continue
        if pid in seen:
            errors.append(f"{rel}: id 重复: {pid}")
        seen.add(pid)
        pinned = PINNED_PROVIDERS.get(pid)
        if pinned is None:
            errors.append(f"{rel}: 未知预设 id {pid}（新增预设须先在 PINNED_PROVIDERS 钉扎）")
            continue
        if item.get("type") not in pinned["types"]:
            errors.append(f"{rel}: {pid} type 未钉扎: {item.get('type')!r}")
        if not isinstance(item.get("name"), str) or not (1 <= len(item["name"]) <= 64):
            errors.append(f"{rel}: {pid} name 缺失或过长")
        parsed = https_host(item.get("baseUrl"), pinned["hosts"], f"{rel}: {pid} baseUrl")
        if parsed is not None:
            if parsed.port not in pinned["ports"]:
                errors.append(f"{rel}: {pid} baseUrl 端口未钉扎: {parsed.port}")
            if (parsed.path or "") not in pinned["paths"]:
                errors.append(f"{rel}: {pid} baseUrl 路径未钉扎: {parsed.path!r}")
            if parsed.query:
                errors.append(f"{rel}: {pid} baseUrl 不得带 query")
        models = item.get("models") or []
        if not isinstance(models, list) or any(m not in pinned["models"] for m in models):
            errors.append(f"{rel}: {pid} models 含未钉扎模型: {models!r}")
        if item.get("websiteUrl"):
            https_host(item["websiteUrl"], ALLOWED_WEBSITE_HOSTS, f"{rel}: {pid} websiteUrl")
        tags = item.get("tags") or []
        if not isinstance(tags, list) or len(tags) > 8 or any(
            not isinstance(tag, str) or len(tag) > 32 for tag in tags
        ):
            errors.append(f"{rel}: {pid} tags 不合法")


def check_sponsors(path):
    with open(path, encoding="utf-8") as f:
        data = json.load(f)
    rel = os.path.relpath(path, ROOT)
    methods = data.get("methods") if isinstance(data, dict) else None
    if not isinstance(methods, list) or len(methods) > 20:
        errors.append(f"{rel}: methods 应为不超过 20 条的数组")
        return
    seen = set()
    for item in methods:
        if not isinstance(item, dict):
            errors.append(f"{rel}: 条目不是对象: {item!r}")
            continue
        sid = item.get("id")
        if not isinstance(sid, str) or not ID_RE.match(sid) or sid in seen:
            errors.append(f"{rel}: id 不合法或重复: {sid!r}")
            continue
        seen.add(sid)
        check_sponsor_url(item.get("url"), f"{rel}: {sid} url")
        if item.get("qrImageUrl"):
            check_sponsor_url(item["qrImageUrl"], f"{rel}: {sid} qrImageUrl", image=True)


def main():
    check_providers(os.path.join(ROOT, "data/providers.json"))
    check_providers(os.path.join(ROOT, "app/src/main/assets/providers.json"))
    check_sponsors(os.path.join(ROOT, "data/sponsors.json"))
    if errors:
        print("[FAIL] 数据文件校验未通过：")
        for error in errors:
            print(f"  - {error}")
        return 1
    print("[OK] 数据文件校验通过（providers 主机钉扎 / sponsors 白名单）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
