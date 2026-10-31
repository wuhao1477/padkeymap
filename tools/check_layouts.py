#!/usr/bin/env python3
"""
布局 / 样式静态校验 —— 在装机之前抓出「必然出问题」的写法。

本脚本拦两类坑，都是 aapt2 编译期完全不管、只有运行时才炸（或静默失效）的：

【坑 1】View 缺 layout_width / layout_height
    Android 要求每个 View 都必须有这两个属性，写在标签上或由 style 提供都行。
    两边都没有时，inflate 阶段抛
    `You must supply a layout_width attribute.`，而且报的行号常常指向父元素。

【坑 2】点号命名样式意外继承「交互属性」
    `style name="Field.Value"` 会隐式继承 `Field`。如果 `Field` 里有
    `android:clickable="true"`，那 `Field.Value` 也会变成可点击 ——
    于是字段里那个纯展示的 TextView 把点击吞掉，外层的字段永远收不到点击，
    表现为「点了没反应」，且没有任何报错。同理 `focusable`。

用法：
    python3 tools/check_layouts.py            # 有问题时退出码 1
    python3 tools/check_layouts.py -v         # 详细模式
"""

import re
import sys
from pathlib import Path

RES = Path(__file__).resolve().parent.parent / "app" / "res"

TAG_RE = re.compile(
    r"<(?![?!/])([A-Za-z][\w.]*)((?:[^<>\"']|\"[^\"]*\"|'[^']*')*?)(/?)>",
    re.S,
)
ATTR_RE = re.compile(r"([\w:.-]+)\s*=\s*\"([^\"]*)\"")
STYLE_RE = re.compile(r"<style\s+([^>]*?)>(.*?)</style>", re.S)
# <item name="android:layout_width">wrap_content</item>
ITEM_RE = re.compile(r"<item\s+name=\"([^\"]+)\"\s*>(.*?)</item>", re.S)

EXEMPT_TAGS = {"include", "merge", "requestFocus", "item"}
LAYOUT_ATTRS = ("android:layout_width", "android:layout_height")

# 这些属性一旦被「点号隐式继承」带到子样式上，就会改变交互行为
INTERACTIVE_ATTRS = ("android:clickable", "android:focusable", "android:longClickable")


def line_of(text: str, offset: int) -> int:
    return text.count("\n", 0, offset) + 1


def parse_styles() -> dict:
    """{样式名: {"attrs": {属性名: 值}, "parent": str|None}}"""
    out = {}
    for path in RES.glob("values*/*.xml"):
        if path.name != "styles.xml":
            continue
        text = path.read_text(encoding="utf-8")
        for m in STYLE_RE.finditer(text):
            head, body = m.group(1), m.group(2)
            name_m = re.search(r'name\s*=\s*"([^"]+)"', head)
            if not name_m:
                continue
            name = name_m.group(1)
            parent_m = re.search(r'parent\s*=\s*"([^"]+)"', head)
            parent = parent_m.group(1) if parent_m else None
            if parent and parent.startswith("@style/"):
                parent = parent[len("@style/"):]
            if parent and parent.startswith("android:"):
                parent = None      # 平台样式，管不到
            attrs = dict(ITEM_RE.findall(body))
            out[name] = {"attrs": attrs, "parent": parent}
    return out


def implicit_parent(name: str, styles: dict):
    """点号命名 → 隐式父级（Android 的约定）"""
    if "." not in name:
        return None
    return name.rsplit(".", 1)[0]


def parent_of(name: str, styles: dict):
    st = styles.get(name)
    if st is None:
        return None
    return st["parent"] or implicit_parent(name, styles)


def resolve_attr(styles: dict, name: str, attr: str, seen=None):
    """沿继承链找属性的值；找不到返回 None"""
    seen = seen or set()
    if not name or name in seen:
        return None
    seen.add(name)
    st = styles.get(name)
    if st is None:
        return None
    if attr in st["attrs"]:
        return st["attrs"][attr]
    return resolve_attr(styles, parent_of(name, styles), attr, seen)


def provides(styles: dict, name: str, attr: str) -> bool:
    return resolve_attr(styles, name, attr) is not None


def main() -> int:
    verbose = "-v" in sys.argv
    styles = parse_styles()
    problems = []

    # ---------- 坑 2：点号样式的隐式继承 ----------
    for name in styles:
        if "." not in name:
            continue
        for attr in INTERACTIVE_ATTRS:
            inherited = resolve_attr(styles, parent_of(name, styles), attr)
            own = styles[name]["attrs"].get(attr)
            if inherited == "true" and own is None:
                problems.append((
                    "style", f"styles.xml（{name}）",
                    f"<style name=\"{name}\"> 从父样式 {parent_of(name, styles)!r} "
                    f"隐式继承了 {attr}=\"true\"，自己没有覆盖。",
                    "纯展示的子控件会变成可点击，把点击吞掉。"
                    "要么改名去掉点号，要么显式写 " + attr + "=\"false\"。",
                ))

    layouts = sorted(RES.glob("layout*/*.xml"))

    # ---------- 坑 3：同一 id 在不同布局变体里控件类型不同 ----------
    # 旋转/换尺寸时 Android 按 id 恢复视图状态（View.dispatchRestoreInstanceState），
    # 类型对不上就抛 ClassCastException，直接崩。
    by_name = {}
    for path in layouts:
        text = path.read_text(encoding="utf-8")
        idmap = {}
        for m in TAG_RE.finditer(text):
            tag, attrs_raw, _ = m.groups()
            if tag in EXEMPT_TAGS:
                continue
            attrs = dict(ATTR_RE.findall(attrs_raw))
            rid = attrs.get("android:id", "")
            if rid.startswith("@+id/"):
                idmap[rid[len("@+id/"):]] = (tag, line_of(text, m.start()))
        by_name.setdefault(path.name, []).append((path, idmap))

    for fname, variants in by_name.items():
        if len(variants) < 2:
            continue
        base_path, base = variants[0]
        for other_path, other in variants[1:]:
            for rid, (tag, ln) in other.items():
                if rid in base and base[rid][0] != tag:
                    problems.append((
                        "layout", f"{other_path.relative_to(RES.parent.parent)}:{ln}",
                        f"id=@{rid} 在这里是 <{tag}>，"
                        f"但 {base_path.name} 里是 <{base[rid][0]}>。",
                        "旋转/换布局时按 id 恢复视图状态会抛 ClassCastException。",
                    ))

    # ---------- 坑 1：View 缺布局参数 ----------
    checked = 0
    for path in layouts:
        text = path.read_text(encoding="utf-8")
        for m in TAG_RE.finditer(text):
            tag, attrs_raw, _ = m.groups()
            if tag in EXEMPT_TAGS:
                continue
            attrs = dict(ATTR_RE.findall(attrs_raw))
            style = attrs.get("style", "")
            style = style[len("@style/"):] if style.startswith("@style/") else ""

            missing = [
                a for a in LAYOUT_ATTRS
                if a not in attrs
                and not provides(styles, style, a)
            ]
            checked += 1
            if missing:
                problems.append((
                    "layout", f"{path.relative_to(RES.parent.parent)}:{line_of(text, m.start())}",
                    f"<{tag} style=\"{style or '(无 style)'}\"> 缺 {'、'.join(missing)}",
                    "inflate 时会抛 InflateException。",
                ))
            elif verbose:
                print(f"  ok  {path.name}:{line_of(text, m.start())} <{tag}>")

    print(f"检查 {len(layouts)} 个布局 / {checked} 个 View，{len(styles)} 个样式")

    if problems:
        print(f"\n✗ 发现 {len(problems)} 处问题：\n")
        for kind, where, what, why in problems:
            print(f"  [{kind}] {where}")
            print(f"      {what}")
            print(f"      → {why}\n")
        return 1

    print("\n✓ 布局参数齐全，样式继承链没有意外的交互属性")
    return 0


if __name__ == "__main__":
    sys.exit(main())
