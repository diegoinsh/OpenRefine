# -*- coding: utf-8 -*-
"""按「页」对齐两个 OpenRefine 项目的卷内结果（诊断用，不进业务链路）。

件数不同的两条链路（grounding / qwen4b）不能用件号对齐，这里把每个件展开成
覆盖的页，按页 join，输出三类差异：切点、件名、要素（含「少最后一字」标记）。

用法：
    python test/align_projects_by_page.py --base 1861098508121 --cur <id> \
        --root A:\\workshop-tmp\\or-data --out A:\\workshop-tmp\\align\\0394
"""
from __future__ import annotations

import argparse
import csv
import json
import os
import sys
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from compare_extraction_projects import cell_text, parse_data_txt  # noqa: E402

DEFAULT_ROOT = Path(os.environ.get("APPDATA", "")) / "JinRefine"
KEY_FIELDS = ("责任者", "文号", "成文日期")


def load_project(root: Path, pid: str):
    d = root / ("%s.project" % pid)
    meta = json.loads((d / "metadata.json").read_text(encoding="utf-8"))
    with zipfile.ZipFile(d / "data.zip") as z:
        text = z.read("data.txt").decode("utf-8")
    return {"id": pid, "name": meta.get("name", ""), "sheets": parse_data_txt(text)}


def inner_sheet(sheets):
    for sid, sh in sheets.items():
        if "卷内" in sid:
            return sh
    return None


def page_range(text: str):
    """'0001-0005' -> [1,2,3,4,5]；解析失败返回 []。"""
    t = (text or "").replace(" ", "")
    if "-" not in t:
        return []
    a, b = t.split("-", 1)
    try:
        lo, hi = int(a), int(b)
    except ValueError:
        return []
    if hi < lo or hi - lo > 500:
        return []
    return list(range(lo, hi + 1))


def expand(sh):
    """卷内 sheet -> {页号: {件号, 件名, 责任者, 文号, 日期, 是否件首}}"""
    if sh is None:
        return {}
    cols = sh["cols"]
    idx = {c: i for i, c in enumerate(cols)}
    need = ["件号", "起止页号", "题名"]
    if any(c not in idx for c in need):
        return {}
    pages = {}
    for row in sh["rows"]:
        def get(c):
            i = idx.get(c)
            return row[i] if i is not None and i < len(row) else ""
        rng = page_range(get("起止页号"))
        if not rng:
            continue
        base = {"件号": get("件号"), "件名": get("题名")}
        for f in KEY_FIELDS:
            base[f] = get(f)
        for k, p in enumerate(rng):
            rec = dict(base)
            rec["是否件首"] = (k == 0)
            pages[p] = rec
    return pages


def is_off_by_one_short(a: str, b: str):
    """a 比 b 少且是前缀（判「少最后一字」）。返回 True 表示 a 是 b 的短前缀。"""
    a, b = (a or "").strip(), (b or "").strip()
    return bool(a) and bool(b) and len(b) == len(a) + 1 and b.startswith(a)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--base", required=True, help="参照项目 id（qwen4b）")
    ap.add_argument("--cur", required=True, help="对比项目 id（grounding）")
    ap.add_argument("--root", default=str(DEFAULT_ROOT))
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    root = Path(args.root)
    b = load_project(root, args.base)
    c = load_project(root, args.cur)
    pb, pc = expand(inner_sheet(b["sheets"])), expand(inner_sheet(c["sheets"]))
    outdir = Path(args.out)
    outdir.mkdir(parents=True, exist_ok=True)

    all_pages = sorted(set(pb) | set(pc))
    turns, names, elems, short = [], [], [], []
    for p in all_pages:
        rb, rc = pb.get(p), pc.get(p)
        if rb and rc and rb["是否件首"] != rc["是否件首"]:
            turns.append((p, rb["是否件首"], rc["是否件首"], rb["件名"], rc["件名"]))
        if rb and rc and rb["是否件首"] and rc["是否件首"]:
            if (rb["件名"] or "").strip() != (rc["件名"] or "").strip():
                names.append((p, rb["件名"], rc["件名"]))
        if rb and rc:
            for f in KEY_FIELDS:
                vb, vc = (rb.get(f) or "").strip(), (rc.get(f) or "").strip()
                if vb == vc:
                    continue
                if is_off_by_one_short(vc, vb):
                    short.append((p, f, vb, vc))
                elems.append((p, f, vb, vc))

    md = []
    md.append("# 页级对齐报告\n")
    md.append("- 参照(base/qwen4b)：%s `%s`，件页 %d" % (b["name"], b["id"], len(pb)))
    md.append("- 对比(cur/grounding)：%s `%s`，件页 %d" % (c["name"], c["id"], len(pc)))
    md.append("- 页数：base %d / cur %d / 并集 %d\n" % (len(pb), len(pc), len(all_pages)))

    md.append("## A 切点差异（是否件首不一致）：%d 页\n" % len(turns))
    if turns:
        md.append("| 页 | base件首 | cur件首 | base件名 | cur件名 |")
        md.append("|---|---|---|---|---|")
        for p, fb, fc, nb, nc in turns:
            md.append("| %d | %s | %s | %s | %s |" % (p, fb, fc, nb or "-", nc or "-"))
    md.append("")

    md.append("## B 责任者「少最后一字」：%d 处\n" % len(short))
    if short:
        md.append("| 页 | 字段 | base | cur(少字) |")
        md.append("|---|---|---|---|")
        for p, f, vb, vc in short:
            md.append("| %d | %s | %s | %s |" % (p, f, vb, vc))
    md.append("")

    md.append("## C 件名差异（两侧均为件首）：%d 处\n" % len(names))
    if names:
        md.append("| 页 | base | cur |")
        md.append("|---|---|---|")
        for p, nb, nc in names[:80]:
            md.append("| %d | %s | %s |" % (p, nb or "-", nc or "-"))
    md.append("")

    md.append("## D 要素差异（全部）：%d 处\n" % len(elems))
    if elems:
        md.append("| 页 | 字段 | base | cur |")
        md.append("|---|---|---|---|")
        for p, f, vb, vc in elems[:200]:
            md.append("| %d | %s | %s | %s |" % (p, f, vb or "-", vc or "-"))

    (outdir / "diff_report.md").write_text("\n".join(md), encoding="utf-8")
    with open(outdir / "diff.csv", "w", encoding="utf-8-sig", newline="") as fh:
        w = csv.writer(fh)
        w.writerow(["类别", "页", "字段", "base", "cur"])
        for p, fb, fc, nb, nc in turns:
            w.writerow(["切点", p, "是否件首", fb, fc])
        for p, f, vb, vc in short:
            w.writerow(["少字", p, f, vb, vc])
        for p, nb, nc in names:
            w.writerow(["件名", p, "题名", nb, nc])
        for p, f, vb, vc in elems:
            w.writerow(["要素", p, f, vb, vc])

    print("切点差异 %d 页；少最后一字 %d 处；件名差异 %d 处；要素差异 %d 处"
          % (len(turns), len(short), len(names), len(elems)))
    print("报告 ->", outdir / "diff_report.md")
    return 0


if __name__ == "__main__":
    sys.exit(main())
