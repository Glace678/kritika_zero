"""【模块职责】从上一版强化追踪压缩包独立复算概率分布和库存摘要。
【上游入口与下游输出】读取历史版 CSV 与退出记录；新版冷验收由独立共享门禁处理。
【线程模型与不变量】单进程只读现存证物，不打开 SQLite，不写玩家表或修改历史报告。
【安全修改指南】本辅助入口仅供检查旧证据，不能代替带 UID 与冷构建绑定的新验收。"""
from collections import Counter
import csv
import gzip
import json
from pathlib import Path
import sys

CAPS = (1, 2, 2, 2, 2, 2, 2, 3, 4, 4, 5, 7, 10, 13, 18)


def quantile(histogram, rank):
    remaining = rank
    for value, count in sorted(histogram.items()):
        remaining -= count
        if remaining <= 0:
            return value
    raise ValueError("not enough paths")


def monte(path):
    prd, geometric = Counter(), Counter()
    with gzip.open(path, "rt", encoding="ascii") as stream:
        rows = csv.reader(stream)
        header = next(rows)
        assert len(header) == 33
        for row in rows:
            assert len(row) == 33
            values = list(map(int, row[1:]))
            hot, control = values[2::2], values[3::2]
            assert max(hot) == values[0] and max(control) == values[1]
            assert all(0 <= misses < cap for misses, cap in zip(hot, CAPS, strict=True))
            assert min(control) >= 0
            prd[max(hot)] += 1
            geometric[max(control)] += 1
    assert prd.total() == geometric.total() == 100000
    before, after = quantile(geometric, 99000), quantile(prd, 99000)
    assert before and after * 5 <= before * 2
    return dict(paths=prd.total(), p99_without_pity=before, p99_with_pity=after,
                reduction=1 - after / before)


def production(path):
    last = {}
    counters = Counter()
    with gzip.open(path, "rt", encoding="ascii") as stream:
        for row in stream:
            owner, level, misses, roll, next_level, new_misses, gold, stones = row.split()
            owner, level, misses = int(owner), int(level), int(misses)
            next_level, new_misses, gold, stones = map(int, (next_level, new_misses, gold, stones))
            prev = last.get(owner, (0, 0, 1000000, 99))
            assert (level, misses) == prev[:2] and 0 <= float(roll) < 1
            assert 0 <= misses < CAPS[level] and next_level in (level, level + 1)
            assert gold < prev[2] and stones == prev[3] - 1
            if next_level == level:
                assert new_misses == misses + 1 and new_misses < CAPS[level]
                counters["failure_rows"] += 1
            else:
                assert new_misses == 0
            last[owner] = next_level, new_misses, gold, stones
            counters["attempts"] += 1
    assert len(last) == 100 and all(row[0] == 15 for row in last.values())
    return dict(completed=len(last), **counters)


if __name__ == "__main__":
    assert __debug__
    root = Path(sys.argv[1])
    print(json.dumps({"monte_carlo_not_stock": monte(root / "monte/chains.csv.gz"),
                      "production_isolated_stock": production(root / "production/attempts.tsv.gz")}))
