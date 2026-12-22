#!/usr/bin/env python3
"""把旧版本写进 shared_prefs 的 JSON 改回「原始字段名」，并写入升级冒烟要覆盖的旧数据。

R8 开启后，如果 Gson 模型字段被改名，旧包写下的 JSON（键名是源码字段名）在新包中就读不出来，
轻则配置静默变默认值，重则读到 null 后在 Kotlin 非空类型上 NPE 闪退（见 3.26.12182220）。
这个脚本故意写入旧字段名的 JSON，让模拟器里的新包真正去读一遍。

用法: python3 upgrade-smoke-seed.py <解包后的 /data/data/com.shimmer.reader 目录>
"""
import html
import json
import os
import re
import sys

PKG = "com.shimmer.reader"
PREFS = os.path.join("shared_prefs", f"{PKG}_preferences.xml")
LOCAL = os.path.join("shared_prefs", "local.xml")


def set_value(content, name, xml_line):
    """替换已有键或追加到 <map> 里。"""
    pat = re.compile(
        r'^\s*<[^>]*name="%s"[^>]*>.*$|^\s*<[^>]*name="%s"[^>]*/>\s*$'
        % (re.escape(name), re.escape(name)),
        re.M,
    )
    if pat.search(content):
        return pat.sub(lambda _m: xml_line, content)
    return content.replace("</map>", "    " + xml_line + "\n</map>")


def add_string(content, name, value):
    esc = html.escape(value, quote=True)
    return set_value(content, name, f'<string name="{name}">{esc}</string>')


def add_int(content, name, value):
    return set_value(content, name, f'<int name="{name}" value="{value}" />')


def add_bool(content, name, value):
    return set_value(content, name, f'<boolean name="{name}" value="{"true" if value else "false"}" />')


# 都是旧版本(未混淆)会写出的键名。字段名必须和源码一致；verify-r8-mapping.py 与
# PersistedJsonCompatibilityTest 锁住了同一批名字。
LEGACY_STRINGS = {
    # 3.26.12182220 的崩溃现场：name/author 读成 null，identityKey() 里 name.trim() NPE
    "readRecordRecentSnapshots": json.dumps(
        [
            {
                "bookUrl": "https://example.com/book/legacy",
                "name": "旧版测试书",
                "author": "旧作者",
                "coverUrl": "https://example.com/cover.jpg",
                "customCoverUrl": None,
                "lastRead": 1700000000000,
            },
            {
                "bookUrl": "https://example.com/book/legacy2",
                "name": "旧版测试书二",
                "author": "",
                "coverUrl": None,
                "customCoverUrl": None,
                "lastRead": 1700000000001,
            },
        ],
        ensure_ascii=False,
    ),
    "readRecordGoalConfig": json.dumps(
        {"userName": "老读者", "avatar": "legacy.png", "dailyGoalMinutes": 90},
        ensure_ascii=False,
    ),
    "s3Containers": json.dumps(
        [
            {
                "id": "c1",
                "name": "我的容器",
                "endpoint": "https://s3.example.com",
                "bucket": "books",
                "prefix": "shimmer",
                "region": "us-east-1",
                "pathStyle": True,
                "accessKey": "ak-legacy",
                "secretKey": "sk-legacy",
                "sessionToken": None,
                "capacityMb": 1024,
                "usedBytes": 12,
                "lastRefreshTime": 1700000000000,
                "isFull": False,
                "enabled": True,
            }
        ],
        ensure_ascii=False,
    ),
    "bookRemarks": json.dumps(
        [{"bookUrl": "https://example.com/book/legacy", "remark": "旧版备注"}],
        ensure_ascii=False,
    ),
    "advancedTitleConfig": json.dumps(
        {"mode": 1, "delimiter": "-", "regex": "(.+)"}, ensure_ascii=False
    ),
}


def main():
    root = sys.argv[1] if len(sys.argv) > 1 else "."
    prefs_path = os.path.join(root, PREFS)
    if not os.path.exists(prefs_path):
        print(f"ERROR: prefs 不存在: {prefs_path}", file=sys.stderr)
        return 1
    content = open(prefs_path, encoding="utf-8").read()

    for name, value in LEGACY_STRINGS.items():
        content = add_string(content, name, value)

    # 一些常见旧开关，覆盖 int/bool 键的类型读取
    content = add_int(content, "bookGroupStyle", 1)
    content = add_int(content, "bookshelfLayout", 3)
    content = add_bool(content, "showUnread", True)
    content = add_string(content, "readStyleSelect", "1")

    open(prefs_path, "w", encoding="utf-8").write(content)
    print(f"patched {prefs_path} with {len(LEGACY_STRINGS)} legacy JSON values")

    # 让旧数据记录的版本低于新包，触发一次升级/更新日志流程
    local_path = os.path.join(root, LOCAL)
    if os.path.exists(local_path):
        s = open(local_path, encoding="utf-8").read()
        if 'name="appVersionCode"' in s:
            s = re.sub(
                r'name="appVersionCode" value="[0-9]+"',
                'name="appVersionCode" value="1"',
                s,
            )
        else:
            s = s.replace(
                "</map>", '    <int name="appVersionCode" value="1" />\n</map>'
            )
        open(local_path, "w", encoding="utf-8").write(s)
        print(f"patched {local_path} appVersionCode=1")
    else:
        print(f"WARN: {local_path} 不存在，跳过版本号回退")
    return 0


if __name__ == "__main__":
    sys.exit(main())
