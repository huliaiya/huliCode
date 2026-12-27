#!/usr/bin/env python3
"""核验仓库内预编译二进制与 docs/binary-provenance.md 清单一致。

清单每行格式：<sha256>  <path>  <size>（代码块内）。
仓库里出现清单外的 .so/.bin、或清单文件哈希/大小不一致时失败，
防预编译产物被悄悄替换。更新二进制时同步更新清单（见该文档）。
"""
import hashlib
import pathlib
import re
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent
MANIFEST = ROOT / "docs" / "binary-provenance.md"
LINE = re.compile(r"^([0-9a-f]{64})\s+(\S+)\s+(\d+)\s*$")


def main() -> int:
    listed = {}
    for line in MANIFEST.read_text(encoding="utf-8").splitlines():
        m = LINE.match(line.strip())
        if m:
            listed[m.group(2)] = (m.group(1), int(m.group(3)))
    if not listed:
        print("provenance 清单为空", file=sys.stderr)
        return 1
    tracked = subprocess.run(
        ["git", "ls-files"], cwd=ROOT, capture_output=True, text=True, check=True
    ).stdout.splitlines()
    binaries = [f for f in tracked if f.endswith((".so", ".bin"))]
    errors = []
    for path in binaries:
        if path not in listed:
            errors.append(f"清单外预编译二进制：{path}")
    for path, (digest, size) in listed.items():
        file = ROOT / path
        if not file.exists():
            errors.append(f"清单文件不存在：{path}")
            continue
        data = file.read_bytes()
        if len(data) != size:
            errors.append(f"大小不一致：{path} 清单 {size} 实际 {len(data)}")
        if hashlib.sha256(data).hexdigest() != digest:
            errors.append(f"sha256 不一致：{path}")
    if errors:
        print("\n".join(errors), file=sys.stderr)
        return 1
    print(f"binary provenance ok ({len(listed)} files)")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
