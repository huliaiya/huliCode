#!/usr/bin/env python3
"""校验仓库远程数据文件（data/sponsors.json）。

赞助链接主机白名单、条数与长度上限、id 不重复。

用法：python3 scripts/check-data-files.py（退出码 0=通过，1=有问题）
"""

import json
import os
import re
import sys
import urllib.parse

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))

ALLOWED_SPONSOR_HOSTS = {"afdian.com"}
SPONSOR_LINK_PATH_RE = re.compile(r"^/(a|u)/[A-Za-z0-9_-]{1,64}$")
IMAGE_PATH_RE = re.compile(r"^/[A-Za-z0-9_\-./]+\.(png|jpg|jpeg|webp|gif)$", re.I)
ID_RE = re.compile(r"^[a-z0-9][a-z0-9_-]*$")

errors = []


def safe_port(parsed, what):
    """parsed.port 对异常端口（:99999/:abc）抛 ValueError；转成错误清单
    条目而不是 traceback 崩掉整个校验。返回端口或 None（异常时记 -1
    哨兵，调用方按非默认端口报错）。"""
    try:
        return parsed.port
    except ValueError:
        errors.append(f"{what}: 端口非法")
        return -1


def https_host(url, allowed, what):
    if not isinstance(url, str) or len(url) > 2048:
        errors.append(f"{what}: URL 缺失或过长")
        return None
    parsed = urllib.parse.urlparse(url)
    if parsed.scheme != "https" or parsed.hostname not in allowed:
        errors.append(f"{what}: 须为 https 且主机在白名单 {sorted(allowed)}，实际 {url!r}")
    if parsed.username or parsed.password:
        errors.append(f"{what}: URL 不得带凭据")
    port = safe_port(parsed, what)
    if port not in (None, 443, -1):
        errors.append(f"{what}: 端口须为默认 443，实际 {port}")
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
        or safe_port(parsed, what) not in (None, 443)
    ):
        errors.append(f"{what}: 不符合赞助链接白名单（主机/路径/端口），实际 {url!r}")


def check_sponsors(path):
    try:
        with open(path, encoding="utf-8") as f:
            data = json.load(f)
    except (OSError, ValueError) as e:
        errors.append(f"{os.path.relpath(path, ROOT)}: 读取/解析失败: {e}")
        return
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
    check_sponsors(os.path.join(ROOT, "data/sponsors.json"))
    if errors:
        print("[FAIL] 数据文件校验未通过：")
        for error in errors:
            print(f"  - {error}")
        return 1
    print("[OK] 数据文件校验通过（sponsors 白名单）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
