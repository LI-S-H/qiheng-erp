"""从仓库证据复算，仅读取已保存的模型输入核对记录。"""
import json
import statistics
from pathlib import Path

ROOT = Path(__file__).resolve().parent
DATA = ROOT.parent / "domain-rag-delta/top15"
# 特定首批文档下的人工标注。只将有明确业务冲突或话题无关的块计作噪声。
# 核心块直接解释所问条件，其他相关背景按辅助信息处理。
RUBRIC = {
    "Q21": ({91, 93}, {87, 14}),
    "Q39": ({91, 93}, {87, 83, 48, 28, 46, 34, 62, 45, 44, 30, 38, 75, 74, 61, 24}),
    "Q40": ({87, 89}, {28, 111, 48, 46, 34, 62, 45, 44, 30, 38, 75, 74, 61, 24, 92}),
    "Q42": ({59, 60}, {75, 87, 23, 100, 48, 46, 34, 78, 119, 27}),
    "Q43": ({37, 75}, {59, 23, 27, 58, 100}),
}
SKIP = {"Q53", "Q54", "Q55"}


def rows(path):
    values = [json.loads(line) for line in path.read_text(encoding="utf8").splitlines()]
    result = {row["id"]: row for row in values}
    assert len(result) == len(values)
    for row in values:
        ids = row["displayedIds"]
        assert len(ids) == len(set(ids)) == row["systemEvidence"]["renderedContentFoundInSystemCount"]
        assert row["systemEvidence"]["captured"] and not row.get("failureReason")
    return result


def compare(name, data):
    hits = noise = size = fallbacks = 0
    times = []
    for key, (core, unrelated) in RUBRIC.items():
        row = data[key]
        ids = set(row["displayedIds"])
        hits += bool(ids & core)
        noise += len(ids & unrelated)
        size += len(ids)
        fallbacks += bool(row["decision"]["degraded"])
        times.append(row["timings"]["toSystemMs"])
    skips = sum(not data[k]["execution"]["actualSearchExecuted"] and not data[k]["displayedIds"] for k in SKIP)
    print(name, "核心题命中", hits, "明显无关/展示", noise, size, "改写降级", fallbacks,
          "正确跳过", skips, "中位毫秒", statistics.median(times))


def overall(name, data):
    ref = rows_ref()
    assert data.keys() == ref.keys()
    coverage, times, missing = [], [], []
    for key, row in data.items():
        expected = set(ref[key]["expectedDocs"])
        if expected:
            ratio = len(expected.intersection(row["displayedSources"])) / len(expected)
            coverage.append(ratio)
            times.append(row["timings"]["toSystemMs"])
            if ratio < 1:
                missing.append(key)
    print(name, "平均来源覆盖率", round(statistics.mean(coverage)*100, 2), "未覆盖全", missing,
          "业务题中位毫秒", statistics.median(times), "最长毫秒", max(times),
          "评分全失败", [k for k, v in data.items() if v["rerank"]["rerankAllFailed"]],
          "改写降级", [k for k, v in data.items() if v["decision"]["degraded"]],
          "可选与跳过题", {k:len(v["displayedIds"]) for k,v in data.items() if not ref[k]["expectedDocs"]})


def rows_ref():
    path = ROOT.parents[1] / "domain-rag-v2/reference.jsonl"
    return {row["id"]: row for row in map(json.loads, path.read_text(encoding="utf8").splitlines())}


if __name__ == "__main__":
    compare("A", rows(DATA / "raw.jsonl"))
    for key in "BCDHJ":
        prefix = "trial-focus2-" if key in "HJ" else "trial-focus-"
        compare(key, rows(DATA / (prefix + key + ".jsonl")))
    full = ROOT / "top15/raw.jsonl"
    if full.exists():
        overall("本轮", rows(full))
        overall("历史对照", rows(ROOT.parent / "2026-12-29-domain-rag-v2/raw.jsonl"))
