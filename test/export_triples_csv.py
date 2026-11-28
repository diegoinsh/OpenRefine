# -*- coding: utf-8 -*-
"""导出 0394 页级三元组对比 CSV（grounding 模型原始值 vs qwen4b 端侧值）。

列口径：
  - g_title_raw  ：裸 BIO argmax 解出的 title（改造前模型口径）
  - g_title_line ：页首行定位解出的 title（本轮新解码；GM_TITLE_LINE=1 时的值）
  - g_author / g_object / 置信度：grounding 模型原始值（下游 _pick 之前的 span 值）
  - q_*：qwen4b 项目按件展开到页；续页沿用所在件的件级值（q_is_first=False）

用法：
    python test/export_triples_csv.py --out docs/test/0394-三元组页级对比.csv
"""
from __future__ import annotations

import argparse
import csv
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
from align_projects_by_page import inner_sheet, load_project, page_range  # noqa: E402

PAGES = r"A:\workshop-tmp\align\0394\aimp_grounding.json"
RAW_LINE = r"A:\workshop-tmp\align\0394\grounding_raw.json"
RAW_OLD = r"A:\workshop-tmp\align\0394\grounding_raw_before.json"
OR_ROOT = Path(r"A:\workshop-tmp\or-data")
QWEN4B_ID = "1941923410395"

PARTY_COLS = ("原告", "被告", "第三人", "代理人")


def fv(rec, name):
    return (rec.get("fields") or {}).get(name) or {}


def load_by_file(path):
    """按文件名建索引：images 目录里 0000-01 这类目录页与 0001 会撞页号。"""
    out = {}
    for r in json.load(open(path, encoding="utf-8")):
        out[Path(r.get("file") or "").name] = r
    return out


def page_label(name):
    """0001.jpg -> 0001；0000-01.jpg -> 0000-01。"""
    return Path(name).stem


def expand_qwen4b(pid):
    proj = load_project(OR_ROOT, pid)
    sh = inner_sheet(proj["sheets"])
    idx = {c: i for i, c in enumerate(sh["cols"])}
    out = {}

    def get(row, col):
        i = idx.get(col)
        return row[i] if i is not None and i < len(row) else ""

    for row in sh["rows"]:
        rng = page_range(get(row, "起止页号"))
        for k, pg in enumerate(rng):
            rec = {
                "件号": get(row, "件号"),
                "是否件首": k == 0,
                "题名": get(row, "题名"),
                "责任者": get(row, "责任者"),
            }
            for c in PARTY_COLS:
                rec[c] = get(row, c)
            out[pg] = rec
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", required=True)
    args = ap.parse_args()

    pages = load_by_file(PAGES)
    line = load_by_file(RAW_LINE)
    old = load_by_file(RAW_OLD)
    q = expand_qwen4b(QWEN4B_ID)

    header = ["页码", "文件",
              "g_title_raw", "g_title_line", "g_title_conf",
              "g_author", "g_author_conf", "g_object",
              "q_件号", "q_是否件首", "q_题名", "q_责任者"] + ["q_" + c for c in PARTY_COLS]

    rows = []
    for name in sorted(pages):
        rec = pages[name]
        # 0000-00/01/02 是封面与卷内目录，不属于卷内页，不映射 qwen4b 件
        pg = rec.get("page") if not name.startswith("0000-") else None
        qrec = q.get(pg, {}) if pg is not None else {}
        t_line = fv(line.get(name, {}), "title")
        rows.append([
            page_label(name), name,
            fv(old.get(name, {}), "title").get("value") or "",
            t_line.get("value") or "",
            t_line.get("confidence") or "",
            fv(line.get(name, {}), "author").get("value") or "",
            fv(line.get(name, {}), "author").get("confidence") or "",
            fv(line.get(name, {}), "object").get("value") or "",
            qrec.get("件号", ""),
            "Y" if qrec.get("是否件首") else ("N" if qrec else ""),
            qrec.get("题名", ""),
            qrec.get("责任者", ""),
        ] + [qrec.get(c, "") for c in PARTY_COLS])

    out = Path(args.out)
    out.parent.mkdir(parents=True, exist_ok=True)
    with out.open("w", newline="", encoding="utf-8-sig") as fh:
        w = csv.writer(fh)
        w.writerow(header)
        w.writerows(rows)
    print("wrote %s  rows=%d" % (out, len(rows)))


if __name__ == "__main__":
    main()
