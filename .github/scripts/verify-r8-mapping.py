#!/usr/bin/env python3
"""检查 R8 mapping 是否改写了应用自身类的字段名。

背景：应用里大量模型通过 Gson / Room TypeConverter 反射读写，字段名就是 JSON 的 key。
一旦 R8 把字段改名，旧版本写下的数据就会读不出来（典型表现：有数据就崩、清数据就好）。
proguard-rules.pro 已经用 -keepclassmembers com.shimmer.reader.** { <fields>; } 兜底，
这个脚本在发版前检查 mapping 做最后一道确认，防止规则被误删或新增模块绕过。

用法：verify-r8-mapping.py <mapping.txt>
"""
import re
import sys

APP_PREFIX = "com.shimmer.reader."

# 这些类里的字段被改名不影响持久化（不参与 Gson / Room 读写，或为编译期生成）
ALLOWED_CLASSES = {
    "com.shimmer.reader.BuildConfig",
}

# mapping 中的字段行形如：
#     java.lang.String bookUrl -> a
#     int count -> b
# 方法行带括号，跳过；带 $ 的合成/内部类同样检查（Gson 也会读写它们的字段）。
FIELD_LINE = re.compile(r"^\s+(?:[\w$.\[\]<>]+)\s+([\w$]+)\s+->\s+([\w$]+)\s*$")
CLASS_LINE = re.compile(r"^(\S+)\s+->\s+(\S+):$")


def main() -> int:
    if len(sys.argv) != 2:
        print("usage: verify-r8-mapping.py <mapping.txt>", file=sys.stderr)
        return 2
    path = sys.argv[1]
    current = None
    renamed = {}
    with open(path, encoding="utf-8", errors="ignore") as fh:
        for line in fh:
            line = line.rstrip("\n")
            if not line:
                continue
            if line.startswith("#"):
                # metadata 注释行（例如 {"id":"sourceFile"}）不改变当前类
                continue
            if not line.startswith(" "):
                m = CLASS_LINE.match(line)
                current = m.group(1) if m else None
                continue
            if current is None:
                continue
            if "(" in line:
                continue
            if line.strip().startswith("#") or "{" in line or "}" in line:
                continue
            m = FIELD_LINE.match(line)
            if not m:
                continue
            original, obfuscated = m.group(1), m.group(2)
            if original == obfuscated:
                continue
            # this$0 / $stable / $r8$clinit 等编译器生成的合成字段，不参与序列化
            if original.startswith("this$") or original.startswith("$r8$") or original == "$stable":
                continue
            renamed.setdefault(current, []).append((original, obfuscated))

    # 合成类（$$lambda、协程续体）和资源类 R$ 的字段改名不影响持久化数据，
    # 不计入失败，只在需要时单独提示。
    def is_persisted_class(cls: str) -> bool:
        if "$$" in cls:
            return False
        if cls == "com.shimmer.reader.R" or cls.startswith("com.shimmer.reader.R$"):
            return False
        return True

    candidates = {
        cls: fields
        for cls, fields in renamed.items()
        if cls.startswith(APP_PREFIX) and cls not in ALLOWED_CLASSES
    }
    bad = {cls: fields for cls, fields in candidates.items() if is_persisted_class(cls)}
    synth = {cls: fields for cls, fields in candidates.items() if not is_persisted_class(cls)}
    if synth:
        print(f"[INFO] 合成/资源类字段被改名（不影响持久化）：{len(synth)} 个类")
    if bad:
        total = sum(len(v) for v in bad.values())
        print(f"[FAIL] {len(bad)} 个类的 {total} 个字段被 R8 改名，旧数据将无法读取：")
        for cls in sorted(bad)[:25]:
            sample = ", ".join(f"{o}->{n}" for o, n in bad[cls][:5])
            more = "" if len(bad[cls]) <= 5 else f" ...(+{len(bad[cls]) - 5})"
            print(f"  {cls}: {sample}{more}")
        if len(bad) > 25:
            print(f"  ... 其余 {len(bad) - 25} 个类省略")
        print("请检查 app/proguard-rules.pro 中的 -keepclassmembers com.shimmer.reader.** { <fields>; } 是否被删除。")
        return 1

    print("[OK] com.shimmer.reader.** 的字段名均未被 R8 改写")
    return 0


if __name__ == "__main__":
    sys.exit(main())
