# -*- coding: utf-8 -*-
"""页级原始值导出（诊断用，不进业务链路）。

三种模式，输出的 JSON 结构一致：每页一条，含 page_text 与各字段的原始值。

  --mode aimp   经 AIMP /extract/upload（当前 engine 配置）取端侧值与 OCR 全文
  --mode raw    直接调 Grounding 服务 /v1/grounding:extract，读 aimp 模式已存的
                page_text，保存 state 全量 + evidence 偏移（可回放原文）
  --mode ollama 经 AIMP /extract/upload（需先把 extraction.engine 切到 ollama）

用法：
    python test/export_link_values.py --mode aimp   --pages-dir D:\\...\\0394 --out D:\\align\\0394\\aimp_grounding.json
    python test/export_link_values.py --mode raw    --from   D:\\align\\0394\\aimp_grounding.json --out D:\\align\\0394\\grounding_raw.json
    python test/export_link_values.py --mode ollama --pages-dir D:\\...\\0394 --out D:\\align\\0394\\aimp_ollama.json
"""
from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path

import requests

AIMP = "http://127.0.0.1:7998"
GROUNDING = "http://127.0.0.1:8100"
# 与 extraction_processor 的页级 elements 对齐：四要素 + 诉讼档案注入的 object + doc_type
KEYS = ["title", "responsible_party", "document_number", "date"]
OPTIONS = {
    "archive_category": "专业档案",
    "archive_sub_category": "人民法院诉讼档案",
    "archive_type": "诉讼",
    "current_page": 1,
    "is_first_page": True,
    # 诊断专用：强制每页都走抽取，才能拿到全部页的 page_text 与 span 原始值。
    # 真实链路的判跳页不跑模型，端侧对比以 OR 项目落盘值为准（本脚本只做能力诊断）。
    "force_extract": True,
}
SCHEMA = [
    {"name": "title", "type": "string", "descriptions": ["该件材料的题名，取纸面标题原文"]},
    {"name": "author", "type": "string", "descriptions": ["该件材料的责任者"]},
    {"name": "object", "type": "string", "descriptions": ["该件文书的相对人"]},
    {"name": "doc_no", "type": "string", "descriptions": ["该件材料的文号或案号"]},
    {"name": "date", "type": "date", "descriptions": ["该件材料的成文日期"]},
    {"name": "anyou", "type": "string", "descriptions": ["案件案由"]},
    {"name": "doc_type", "type": "string", "descriptions": ["本件文书的通用文种"]},
]


def page_files(pages_dir: str):
    exts = {".jpg", ".jpeg", ".png", ".tif", ".tiff", ".bmp"}
    files = [p for p in Path(pages_dir).iterdir() if p.suffix.lower() in exts]
    return sorted(files, key=lambda p: p.name)


def page_no(name: str) -> int:
    """从 0001.jpg 这类文件名取展示页号；取不到时用 0。"""
    stem = Path(name).stem
    digits = "".join(ch for ch in stem if ch.isdigit())
    return int(digits) if digits else 0


def call_aimp(path: Path) -> dict:
    with open(path, "rb") as fh:
        resp = requests.post(
            AIMP + "/extract/upload",
            files={"file": (path.name, fh, "image/jpeg")},
            data={"keys": json.dumps(KEYS), "options": json.dumps(OPTIONS)},
            timeout=300)
    data = (resp.json() or {}).get("data") or {}
    res = data.get("results") or {}
    out = {"ok": True, "page_text": data.get("page_text") or "",
           "layout": data.get("layout_titles") or {}, "fields": {}}
    for key, info in res.items():
        if not isinstance(info, dict):
            continue
        out["fields"][key] = {"value": info.get("value") or "",
                              "confidence": info.get("confidence"),
                              "titleSource": info.get("titleSource")}
    return out


def call_grounding(text: str, page: int) -> dict:
    payload = {"request_id": "align-%d" % page,
               "sources": [{"source_id": "p%d" % page, "text": text,
                            "metadata": {"is_first": True}}],
               "schema": SCHEMA, "required_fields": []}
    js = requests.post(GROUNDING + "/v1/grounding:extract", json=payload, timeout=300).json()
    state = js.get("state") or {}
    fields = {}
    for name, fv in state.items():
        if not isinstance(fv, dict):
            fv = {"value": fv}
        fields[name] = {"value": fv.get("value") or "",
                        "confidence": fv.get("confidence"),
                        "status": fv.get("status"),
                        "evidence": fv.get("evidence")}
    return {"ok": True, "fields": fields,
            "audit": js.get("audit") or {}}


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--mode", required=True, choices=["aimp", "raw", "ollama"])
    ap.add_argument("--pages-dir")
    ap.add_argument("--from", dest="src")
    ap.add_argument("--out", required=True)
    ap.add_argument("--limit", type=int, default=0)
    args = ap.parse_args()

    Path(args.out).parent.mkdir(parents=True, exist_ok=True)
    rows = []
    t0 = time.time()

    if args.mode == "raw":
        if not args.src:
            raise SystemExit("--mode raw 需要 --from <aimp 导出 json>")
        src = json.load(open(args.src, encoding="utf-8"))
        for i, item in enumerate(src, 1):
            text = item.get("page_text") or ""
            page = item.get("page") or i
            if not text.strip():
                rows.append({"page": page, "file": item.get("file"), "ok": False,
                             "reason": "empty_text", "fields": {}})
                continue
            try:
                got = call_grounding(text, page)
            except Exception as exc:  # noqa: BLE001
                got = {"ok": False, "reason": str(exc), "fields": {}}
            rows.append({"page": page, "file": item.get("file"), **got})
            if i % 10 == 0:
                print("...raw %d/%d %.0fs" % (i, len(src), time.time() - t0), flush=True)
    else:
        if not args.pages_dir:
            raise SystemExit("--mode %s 需要 --pages-dir" % args.mode)
        files = page_files(args.pages_dir)
        if args.limit:
            files = files[:args.limit]
        for i, path in enumerate(files, 1):
            try:
                got = call_aimp(path)
            except Exception as exc:  # noqa: BLE001
                got = {"ok": False, "reason": str(exc), "fields": {}}
            rows.append({"page": page_no(path.name), "file": path.name, **got})
            if i % 10 == 0:
                print("...%s %d/%d %.0fs" % (args.mode, i, len(files), time.time() - t0),
                      flush=True)

    json.dump(rows, open(args.out, "w", encoding="utf-8"), ensure_ascii=False, indent=1)
    print("done mode=%s pages=%d %.0fs -> %s"
          % (args.mode, len(rows), time.time() - t0, args.out))
    return 0


if __name__ == "__main__":
    sys.exit(main())
