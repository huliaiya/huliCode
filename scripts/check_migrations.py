#!/usr/bin/env python3
"""迁移版本号对账脚本。

在 CI 构建与本地合并含数据库迁移的 PR/分支时运行，校验三类不变量：

1. 连续性：assets/migrations 里的版本号严格递增、连续、无重复
   （防止增删迁移文件后出现缺档，导致某档用户升级被 fallback 清库）；
2. 一致性：AgentDatabase.kt 的 SCHEMA_VERSION 必须等于迁移链终点
   （文件式迁移最大版本，或其后衔接的 @AutoMigration 链终点）；
3. schema 基线：app/schemas 下导出的 schema json 自基线版本起连续
   （已知历史缺号 51/52 除外，见 KNOWN_MISSING_SCHEMA_VERSIONS）、
   当前版本 schema 必须存在、文件内 version/identityHash 自洽；
   @AutoMigration 的 from/to 两端都必须有 schema json（Room 生成
   自动迁移与 MigrationTestHelper 都以它为基线，缺号即不可用）；
4. 已发布冻结：版本号小于等于任一 v* tag 上 SCHEMA_VERSION 的迁移文件，
   内容必须与该 tag 上的一字不差——已打 tag 发布的迁移不可修改、不可复用。
   违反时说明 main 未在 hotfix 合流时把未发布迁移后移，或有人篡改了已发布迁移。

依赖本地 git refs：CI 用 actions/checkout fetch-depth: 0（含 tags）即可，本地请先 git fetch --tags。
用法：python3 scripts/check_migrations.py [--allow-no-tags]   （退出码 0 = 通过，1 = 有冲突）
无 v* tag（浅克隆）默认失败而非假绿；确无已发布版本时显式加 --allow-no-tags。
"""

import json
import os
import re
import subprocess
import sys

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
MIGRATIONS_REL = "app/src/main/assets/migrations"
DB_REL = "app/src/main/java/com/hulicode/feature/agent/data/local/database/AgentDatabase.kt"
MIGRATIONS_DIR = os.path.join(ROOT, MIGRATIONS_REL)
DB_FILE = os.path.join(ROOT, DB_REL)
SCHEMAS_REL = "app/schemas"
SCHEMAS_DIR = os.path.join(ROOT, SCHEMAS_REL)

# 已知历史缺号：schema json 自 50 起导出，51/52 当年未导出。且那段时期
# entity 与迁移并不同步（53.json 已含 54 号迁移才加的 customHeaders、
# 又缺 51 号加的 keySwitchStatusCodes 与 50.json 有的 userAgent，
# 直到 57 号重建才统一），无法事后如实重构 51/52 的 entity 状态与
# identityHash——伪造一份会让 MigrationTestHelper/AutoMigration 以
# 错误基线生成/校验，比缺号更危险。故只登记豁免、不补造；后果是
# createDatabase(51/52) 与 @AutoMigration(from=51/52) 不可用，
# 新增缺号一律报错，不许再往这个集合里加。
KNOWN_MISSING_SCHEMA_VERSIONS = {51, 52}

errors = []
notes = []


def git(args):
    """返回 (returncode, stdout_text)，stdout 统一按 UTF-8 解码，避免 locale 影响。"""
    proc = subprocess.run(["git", "-C", ROOT] + args, capture_output=True)
    return proc.returncode, proc.stdout.decode("utf-8", errors="replace")


def norm(text):
    return text.replace("\r\n", "\n").rstrip("\n")


# ---------- 1. 读取本地迁移文件 ----------
versions = {}  # version -> file name
for name in sorted(os.listdir(MIGRATIONS_DIR)):
    m = re.match(r"(\d+)_", name)
    if not m or not name.endswith(".sql"):
        continue
    ver = int(m.group(1))
    if ver in versions:
        errors.append("版本号 %d 出现多次：%s 与 %s" % (ver, versions[ver], name))
    versions[ver] = name

if versions:
    all_vers = sorted(versions)
    expected = list(range(all_vers[0], all_vers[-1] + 1))
    if all_vers != expected:
        missing = [v for v in expected if v not in set(all_vers)]
        errors.append("迁移版本不连续：缺失 %s，现有 %s" % (missing, all_vers))
    notes.append("本地迁移版本 %d..%d，共 %d 个" % (all_vers[0], all_vers[-1], len(all_vers)))

# ---------- 2. SCHEMA_VERSION 与迁移链终点 ----------
with open(DB_FILE, encoding="utf-8") as f:
    db_src = f.read()
m = re.search(r"const val SCHEMA_VERSION = (\d+)", db_src)
schema_ver = int(m.group(1)) if m else None
if schema_ver is None:
    errors.append("在 %s 中找不到 SCHEMA_VERSION" % DB_REL)

# ---------- 3. AutoMigration 与文件式迁移的衔接 ----------
# 迁移链 = 文件式迁移（..max_file）+ 其后衔接的 @AutoMigration 链。
# 旧校验要求每个 AutoMigration 的 to 都等于 SCHEMA_VERSION、同时
# SCHEMA_VERSION 又等于 max_file，两者不可兼得——真加 AutoMigration
# 必然误报。现按链校验：首个 from 衔接 max_file、逐个 to=from+1
# 且与下一个 from 相接、链终点等于 SCHEMA_VERSION。
auto_migs = [
    (int(a), int(b))
    # Room 写法是 @Database(autoMigrations = [AutoMigration(from=.., to=..)])，
    # AutoMigration 前没有 @（也可能写全限定名）；旧正则要求 @AutoMigration
    # 永远匹配不到，等于这段校验从未生效。
    for a, b in re.findall(
        r"(?:@)?(?:[\w.]+\.)?AutoMigration\s*\(\s*from\s*=\s*(\d+)\s*,\s*to\s*=\s*(\d+)",
        db_src,
    )
]
auto_migs.sort()
max_file = max(versions) if versions else None
chain_end = max_file
for frm, to in auto_migs:
    if to != frm + 1:
        errors.append("@AutoMigration(from=%d, to=%d) 必须满足 to = from + 1" % (frm, to))
    if chain_end is not None and frm != chain_end:
        errors.append(
            "@AutoMigration(from=%d, to=%d) 必须衔接迁移链当前终点 %d"
            "（文件式迁移与 AutoMigration 一个版本只能二选一、不得缺档）" % (frm, to, chain_end)
        )
    chain_end = to
if schema_ver is not None and chain_end is not None and schema_ver != chain_end:
    errors.append("SCHEMA_VERSION=%d 与迁移链终点 %d 不一致" % (schema_ver, chain_end))
if auto_migs:
    notes.append("@AutoMigration 链 %s，终点 %d" % (auto_migs, chain_end))

# ---------- 3b. schema json 基线 ----------
schema_versions = {}  # version -> path
if not os.path.isdir(SCHEMAS_DIR):
    errors.append("找不到 %s：exportSchema 导出的 schema json 是 AutoMigration 与迁移测试的基线" % SCHEMAS_REL)
else:
    for sub in sorted(os.listdir(SCHEMAS_DIR)):
        sub_dir = os.path.join(SCHEMAS_DIR, sub)
        if not os.path.isdir(sub_dir):
            continue
        for name in sorted(os.listdir(sub_dir)):
            m = re.match(r"(\d+)\.json$", name)
            if not m:
                continue
            ver = int(m.group(1))
            path = os.path.join(sub_dir, name)
            if ver in schema_versions:
                errors.append("schema 版本 %d 出现多次：%s 与 %s" % (ver, schema_versions[ver], path))
            schema_versions[ver] = path
            try:
                with open(path, encoding="utf-8") as f:
                    database = json.load(f)["database"]
            except Exception as e:
                errors.append("schema %s 解析失败：%s" % (path, e))
                continue
            if database.get("version") != ver:
                errors.append(
                    "schema %s 文件名版本 %d 与内容 database.version=%r 不一致"
                    % (path, ver, database.get("version"))
                )
            identity = database.get("identityHash") or ""
            setup = " ".join(database.get("setupQueries") or [])
            if not identity or identity not in setup:
                errors.append("schema %s 的 identityHash 与 setupQueries 不自洽" % path)
if schema_versions:
    baseline = min(schema_versions)
    top = max(schema_versions)
    missing = [
        v for v in range(baseline, top + 1)
        if v not in schema_versions and v not in KNOWN_MISSING_SCHEMA_VERSIONS
    ]
    if missing:
        errors.append(
            "schema json 缺号 %s（基线 %d..%d，已知历史缺号 %s 除外）："
            "缺号版本的 AutoMigration 与 MigrationTestHelper 基线不可用，"
            "升版时须提交 Room 导出的新 schema json"
            % (missing, baseline, top, sorted(KNOWN_MISSING_SCHEMA_VERSIONS))
        )
    if schema_ver is not None and schema_ver not in schema_versions:
        errors.append(
            "当前 SCHEMA_VERSION=%d 没有 schema json：下一次升版的 "
            "@AutoMigration(from=%d) 与迁移测试无基线可用" % (schema_ver, schema_ver)
        )
    if schema_ver is not None and top > schema_ver:
        errors.append("schema json 最大版本 %d 大于 SCHEMA_VERSION %d：残留未来版本 schema" % (top, schema_ver))
    for frm, to in auto_migs:
        for ver in (frm, to):
            if ver not in schema_versions:
                errors.append(
                    "@AutoMigration(from=%d, to=%d) 缺 %d.json schema 基线，Room 无法生成自动迁移"
                    % (frm, to, ver)
                )
    notes.append(
        "schema json 基线 %d..%d，共 %d 个（已知历史缺号 %s）"
        % (baseline, top, len(schema_versions), sorted(KNOWN_MISSING_SCHEMA_VERSIONS))
    )

# ---------- 4. 已发布冻结校验 ----------
_, tags_out = git(["for-each-ref", "--sort=creatordate", "--format=%(refname:short)", "refs/tags/v*"])
tags = [t.strip() for t in tags_out.splitlines() if t.strip()]
published_max = 0
tag_schema = {}  # tag -> schema version
for tag in tags:
    rc, content = git(["show", "%s:%s" % (tag, DB_REL)])
    if rc != 0:
        continue
    m = re.search(r"const val SCHEMA_VERSION = (\d+)", content)
    if m:
        tag_schema[tag] = int(m.group(1))
        published_max = max(published_max, int(m.group(1)))

allow_no_tags = "--allow-no-tags" in sys.argv
if not tags and not allow_no_tags:
    errors.append("未找到 v* tag（浅克隆未拉 tags？），无法做已发布冻结校验；git fetch --tags 后重跑，确无已发布版本时加 --allow-no-tags")
elif tags and not tag_schema and not allow_no_tags:
    errors.append("找到 v* tag 但未能解析其中的 SCHEMA_VERSION，冻结校验无法进行")
elif versions and published_max > 0:
    if schema_ver is not None and published_max > schema_ver:
        errors.append("已发布 SCHEMA_VERSION 上限 %d 大于本地 SCHEMA_VERSION %d：已发布迁移被删除/降版" % (published_max, schema_ver))
    published_content = {}  # version -> (tag, file_name, content)
    for tag in tags:  # 已按创建时间正序，先写入的即含该版本的最早发布 tag
        rc, listing = git(["ls-tree", "--name-only", tag, MIGRATIONS_REL + "/"])
        if rc != 0:
            continue
        for line in listing.splitlines():
            name = line.strip().split("/")[-1]
            m = re.match(r"(\d+)_", name)
            if not m:
                continue
            ver = int(m.group(1))
            if ver > published_max or ver in published_content:
                continue  # 只看已发布号段，且仅取最早发布 tag 的内容
            rc2, content = git(["show", "%s:%s/%s" % (tag, MIGRATIONS_REL, name)])
            if rc2 == 0:
                published_content[ver] = (tag, name, norm(content))
    for ver, name in versions.items():
        if ver in published_content:
            tag, tag_name, tag_content = published_content[ver]
            with open(os.path.join(MIGRATIONS_DIR, name), encoding="utf-8", errors="replace") as f:
                local_content = norm(f.read())
            if local_content != tag_content:
                errors.append(
                    "版本 %d（%s）已发布（最早出现于 tag %s，当时文件 %s），但本地内容与之不同："
                    "已发布迁移不可修改或复用。若是 hotfix 合流后 main 未后移，"
                    "请把该迁移重编号为 %d+1 及之后的连续号再提交。" % (ver, name, tag, tag_name, published_max)
                )
    for ver in sorted(published_content):
        if ver not in versions:
            errors.append("已发布迁移版本 %d（tag %s）在本地缺失：已发布迁移不可删除" % (ver, published_content[ver][0]))
    notes.append("已发布版本号上限（全部 tag 最大 SCHEMA_VERSION）= %d" % published_max)

# ---------- 输出 ----------
if errors:
    print("[FAIL] 迁移版本号对账未通过：")
    for e in errors:
        print("  - %s" % e)
    sys.exit(1)
print("[OK] 迁移版本号对账通过")
for n in notes:
    print("  - %s" % n)