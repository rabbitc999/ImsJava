#!/usr/bin/env python3
"""快速迁移 Java 包名前缀：同步移动源码目录、替换 package/import/XML namespace 与配置引用。

用法：
    python scripts/rename_package.py <旧包名> <新包名> [--root <工程根目录>]

示例：
    python scripts/rename_package.py com.rabbitc.ims com.xiaoming.hotel
    python scripts/rename_package.py com.ims com.rabbitc.ims

边界：仅接受合法 Java 包名段（字母、数字、下划线，段首不为数字），
目标目录已存在时立即中止，避免覆盖既有源码；不修改 web/ 前端与 .git/ 目录。
"""

import argparse
import os
import re
import shutil
import sys
from pathlib import Path

TEXT_SUFFIXES = {".java", ".xml", ".yml", ".yaml", ".properties", ".toml", ".json", ".md"}
SKIP_DIRS = {".git", "target", "node_modules", "dist", ".mvn", "web", "i18n"}


def valid_package(name: str) -> bool:
    """判断是否为合法 Java 包名，逐段校验标识符规则。"""
    parts = name.split(".")
    return bool(parts) and all(
        re.fullmatch(r"[A-Za-z_][A-Za-z0-9_]*", part) is not None for part in parts
    )


def replace_package(text: str, old: str, new: str, pattern: re.Pattern) -> str:
    """按边界精确替换包路径，避免误伤 com.imsExtra 之类的前缀相同包名。"""
    return pattern.sub(new, text)


def main() -> int:
    """解析参数、移动目录并替换文本引用。"""
    parser = argparse.ArgumentParser(description="迁移 Java 包名前缀")
    parser.add_argument("old_package", help="当前包名，例如 com.rabbitc.ims")
    parser.add_argument("new_package", help="目标包名，例如 com.xiaoming.hotel")
    parser.add_argument(
        "--root",
        default=str(Path(__file__).resolve().parent.parent),
        help="工程根目录，默认为脚本所在目录的上一级",
    )
    args = parser.parse_args()

    old, new = args.old_package.strip(), args.new_package.strip()
    if not valid_package(old) or not valid_package(new):
        print("错误：包名不合法，每段须为合法 Java 标识符，以点号分隔", file=sys.stderr)
        return 2
    if old == new:
        print("新旧包名相同，无需迁移")
        return 0

    root = Path(args.root).resolve()
    old_rel = Path(*old.split("."))
    new_rel = Path(*new.split("."))
    pattern = re.compile(r"(?<![A-Za-z0-9_])" + re.escape(old) + r"(?![A-Za-z0-9_])")

    # ---- 收集所有源码根下需要移动的目录 ----
    moves = []
    java_roots = [root / "src/main/java", root / "src/test/java"]
    java_roots += sorted(root.glob("*/src/main/java")) + sorted(root.glob("*/src/test/java"))
    for java_root in java_roots:
        if not java_root.is_dir():
            continue
        src = java_root / old_rel
        dst = java_root / new_rel
        if not src.is_dir():
            continue
        if dst.exists():
            print(f"错误：目标目录已存在，已中止：{dst}", file=sys.stderr)
            return 1
        moves.append((src, dst))

    # ---- 先做文本替换，再移动目录，避免替换阶段找不到文件 ----
    changed = 0
    for path in sorted(root.rglob("*")):
        if not path.is_file() or path.suffix.lower() not in TEXT_SUFFIXES:
            continue
        if any(part in SKIP_DIRS for part in path.relative_to(root).parts):
            continue
        try:
            content = path.read_text(encoding="utf-8")
        except (UnicodeDecodeError, OSError):
            continue
        updated = replace_package(content, old, new, pattern)
        if updated != content:
            path.write_text(updated, encoding="utf-8", newline="\n")
            changed += 1

    for src, dst in moves:
        dst.parent.mkdir(parents=True, exist_ok=True)
        shutil.move(str(src), str(dst))
        # 清理迁移后可能遗留的空父目录
        parent = src.parent
        while parent != root and parent.parent != root and not any(parent.iterdir()):
            parent.rmdir()
            parent = parent.parent
        print(f"移动目录：{src.relative_to(root)} -> {dst.relative_to(root)}")

    print(f"包名迁移完成：{old} -> {new}，更新 {changed} 个文件，移动 {len(moves)} 个目录")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
