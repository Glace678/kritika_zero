"""【模块职责】为铁锁七保存来源、逐条重放的随机种子及适用的错误项，拒绝脱离原件的计数。
【上游入口与下游输出】属性组读取隔离证据下的固定文件；返回十类记录和实际消费的文件指纹。
【线程模型与不变量】只读，路径不能越过本轮证据目录；不能用两个同名 JSON 字段掩盖失败。
【安全修改指南（供人类与轻量 AI 阅读）】新指标必须说明验证位置和不适用范围，禁止外推到实机或全服。
"""
import hashlib
import json
import math

FIELDS = ("nonfinite", "uid_drift", "positive_cycles", "rollback_divergence", "assertions_failed")


def require(condition, message):
    if not condition:
        raise ValueError(message)


def unique(pairs):
    result = dict(pairs)
    require(len(result) == len(pairs), "duplicate receipt field")
    return result


def finite(text):
    value = float(text)
    require(math.isfinite(value), "nonfinite observation")
    return value


def decode(text):
    return json.loads(text, parse_float=finite, parse_constant=finite, object_pairs_hook=unique)


def freeze(value):
    return json.dumps(value, allow_nan=False, sort_keys=True, separators=(",", ":"))


def sha(data):
    return hashlib.sha256(data).hexdigest()


class Evidence:
    def __init__(self, directory):
        self.base = directory.resolve(strict=True)
        self.proof = {}

    def locate(self, name):
        path = self.base / "invariants" / name
        require(path.resolve(strict=True) == path, "non-local observation")
        require(path.is_relative_to(self.base / "invariants"), "unbound path")
        return path

    def raw(self, name, expected=None):
        path = self.locate(name)
        require(path.is_file(), "observation not a file")
        require(0 < path.stat().st_size < 64 * 1024 * 1024, "empty or oversized observation")
        data = path.read_bytes()
        key = path.relative_to(self.base).as_posix()
        actual = sha(data)
        require(self.proof.setdefault(key, actual) == actual, "observation changed: " + key)
        if expected is not None:
            require(actual == expected, "raw evidence mismatch: " + key)
        return data

    def read(self, name, expected=None):
        return decode(self.raw(name, expected))

    def rows(self, name, expected):
        return self.raw(name, expected).decode("ascii").splitlines()

    def summary(self, name, expected):
        rows = self.raw(name, expected).decode("utf-8").splitlines()
        reports = [decode(line) for line in rows if line.startswith("{")]
        require(len(reports) == 1, "missing or duplicate process receipt")
        return reports[0]


def independent(runs, key):
    ids = [run[key] for run in runs]
    require(len(ids) >= 3 and len(ids) == len(set(ids)), "missing independent processes: " + key)
    require(all(type(pid) is int and pid > 0 for pid in ids), "invalid process identity")


def property_set(seeds, scope, checks, **details):
    require(len(seeds) >= 10000 and len(set(seeds)) == len(seeds), "missing or duplicate seeds")
    require(all(type(seed) is int for seed in seeds), "seed must be integral")
    require(set(checks) <= set(FIELDS) and "assertions_failed" in checks, "unclassified check")
    errors = {}
    skipped = []
    for name in FIELDS:
        if name not in checks:
            skipped.append(name)
            errors[name] = 0
            continue
        count = checks[name]
        require(type(count) is int and count >= 0, "invalid violation count")
        errors[name] = count
    require(not any(errors.values()), "property failed: " + scope)
    return dict(runs=len(seeds), seeds=seeds, errors=errors, scope=scope, not_applicable=skipped, **details)
