#!/usr/bin/env python3
"""Static UI Layout, Overdraw, Asset Reduction (TAPIR-inspired), and Adapter audit tool."""

import glob
import os
import re
import sys
import xml.etree.ElementTree as ET


def local_tag(tag: str) -> str:
    return tag.split("}", 1)[-1]


def attr_map(el: ET.Element) -> dict:
    return {k.split("}", 1)[-1]: v for k, v in el.attrib.items()}


def analyze_layout(path: str) -> dict:
    tree = ET.parse(path)
    root = tree.getroot()
    stats = {
        "name": os.path.basename(path),
        "views": 0,
        "depth": 0,
        "linear": 0,
        "weights": 0,
        "cards": 0,
        "elevations": 0,
        "root_bg_color": False,
        "redundant_single_child_containers": 0,
        "nested_card_depth": 0,
    }

    root_attrs = attr_map(root)
    if root_attrs.get("background") == "@color/background":
        stats["root_bg_color"] = True

    def walk(el: ET.Element, depth: int, card_depth: int):
        stats["views"] += 1
        if depth > stats["depth"]:
            stats["depth"] = depth

        tag = local_tag(el.tag)
        attrs = attr_map(el)
        is_card = "CardView" in tag
        next_card_depth = card_depth + (1 if is_card else 0)
        if next_card_depth > stats["nested_card_depth"]:
            stats["nested_card_depth"] = next_card_depth

        if "LinearLayout" in tag:
            stats["linear"] += 1
        if is_card:
            stats["cards"] += 1
        if "layout_weight" in attrs:
            stats["weights"] += 1

        elev_val = attrs.get("elevation") or attrs.get("cardElevation")
        if elev_val and not elev_val.startswith("0"):
            stats["elevations"] += 1

        children = list(el)
        if tag in ("LinearLayout", "FrameLayout") and len(children) == 1 and depth > 1:
            if not any(k in attrs for k in ("id", "background", "clickable", "padding", "paddingHorizontal", "paddingVertical")):
                stats["redundant_single_child_containers"] += 1

        for child in children:
            walk(child, depth + 1, next_card_depth)

    walk(root, 1, 0)
    return stats


def scan_kotlin_hotspots(src_root: str) -> dict:
    findings = {
        "notifyDataSetChanged": [],
        "raw_recyclerview_adapters": [],
        "setImageURI": [],
        "bitmap_decode_calls": [],
        "bitmap_cache_files": [],
    }
    for path in sorted(glob.glob(os.path.join(src_root, "**", "*.kt"), recursive=True)):
        rel = os.path.relpath(path, src_root)
        if "BitmapCache" in rel:
            findings["bitmap_cache_files"].append(rel)
        with open(path, "r", encoding="utf-8") as fh:
            for idx, line in enumerate(fh, 1):
                if "notifyDataSetChanged(" in line:
                    findings["notifyDataSetChanged"].append(f"{rel}:{idx}")
                if re.search(r":\s*RecyclerView\.Adapter<", line):
                    findings["raw_recyclerview_adapters"].append(f"{rel}:{idx}")
                if "setImageURI(" in line:
                    findings["setImageURI"].append(f"{rel}:{idx}")
                if "BitmapFactory.decode" in line or "ImageDecoder.decode" in line:
                    findings["bitmap_decode_calls"].append(f"{rel}:{idx}")
    return findings


def scan_raw_assets(res_root: str) -> list:
    items = []
    raw_dir = os.path.join(res_root, "raw")
    if os.path.isdir(raw_dir):
        for fn in sorted(os.listdir(raw_dir)):
            fp = os.path.join(raw_dir, fn)
            if os.path.isfile(fp):
                items.append((fn, os.path.getsize(fp)))
    return items


def main() -> int:
    repo = os.path.abspath(os.path.join(os.path.dirname(__file__), ".."))
    layout_glob = os.path.join(repo, "app/src/main/res/layout/*.xml")
    src_root = os.path.join(repo, "app/src/main/java")
    res_root = os.path.join(repo, "app/src/main/res")

    layouts = [analyze_layout(p) for p in sorted(glob.glob(layout_glob))]
    layouts.sort(key=lambda d: (-d["views"], -d["depth"]))
    hotspots = scan_kotlin_hotspots(src_root)
    raw_assets = scan_raw_assets(res_root)

    total_views = sum(x["views"] for x in layouts)
    total_weights = sum(x["weights"] for x in layouts)
    root_bg_count = sum(1 for x in layouts if x["root_bg_color"])
    redundant_count = sum(x["redundant_single_child_containers"] for x in layouts)
    nested_cards = sum(1 for x in layouts if x["nested_card_depth"] > 1)

    lines = [
        "# Financier Static Performance Audit (PP1 Layout + PP2 Asset/TAPIR + PP3 Adapter + PP4 Overdraw)",
        "",
        "## Summary Metrics",
        f"- Total layouts scanned: **{len(layouts)}**",
        f"- Total views across all layouts: **{total_views}**",
        f"- Total `layout_weight` attributes: **{total_weights}**",
        f"- Layouts with `@color/background` on root (Overdraw layer): **{root_bg_count}**",
        f"- Layouts with nested `CardView` (>1 deep): **{nested_cards}**",
        f"- Redundant single-child wrapper containers: **{redundant_count}**",
        f"- `notifyDataSetChanged()` callsites: **{len(hotspots['notifyDataSetChanged'])}**",
        f"- Raw `RecyclerView.Adapter` (non-ListAdapter/PagingDataAdapter): **{len(hotspots['raw_recyclerview_adapters'])}**",
        f"- Bitmap cache helpers found: **{len(hotspots['bitmap_cache_files'])}**",
        "",
        "## Top 12 Heaviest Layouts",
        "",
        "| Layout | Views | Depth | Linear | Weight | Card | Elev>0 | Root `@color/background` |",
        "|---|---:|---:|---:|---:|---:|---:|:---:|",
    ]
    for item in layouts[:12]:
        bg_flag = "YES" if item["root_bg_color"] else "NO"
        lines.append(
            f"| {item['name']} | {item['views']} | {item['depth']} | {item['linear']} | "
            f"{item['weights']} | {item['cards']} | {item['elevations']} | {bg_flag} |"
        )

    lines.extend(["", "## Raw Audio/Asset Sizes (`app/src/main/res/raw`)", ""])
    for name, sz in raw_assets:
        lines.append(f"- `{name}`: **{sz / 1024:.1f} KB** ({sz} bytes)")

    lines.extend(["", "## Adapter & Image Code Hotspots", ""])
    for key in ("notifyDataSetChanged", "raw_recyclerview_adapters", "setImageURI", "bitmap_decode_calls"):
        vals = hotspots[key]
        lines.append(f"- **{key}** ({len(vals)}): " + (", ".join(vals) if vals else "none"))

    report = "\n".join(lines) + "\n"
    print(report)

    out_dir = os.path.join(repo, "perf_demo_reports")
    os.makedirs(out_dir, exist_ok=True)
    out_file = os.path.join(out_dir, "static_audit.md")
    with open(out_file, "w", encoding="utf-8") as fh:
        fh.write(report)
    return 0


if __name__ == "__main__":
    sys.exit(main())
