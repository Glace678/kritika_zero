# 【模块职责】从同版 StageList 门对与实测扇区图生成预取提示，不授权传送或修改门锁。
# 【上游入口与下游输出】使用资产图、原生图索引和只读原库，输出扇区内门的二维几何及两端身份。
# 【线程模型与不变量】一次只重读一行，端点和顺序逐一比对；跨关、缺门或多义出口不能补猜。
# 【安全修改指南（供人类与轻量 AI 阅读）】先跑 test_zenith_stage_portals.py。门的前两项是水平坐标，不是高度。

from argparse import ArgumentParser
from collections import Counter
import json
import math
from pathlib import Path
import struct

from zenith_stage_asset_link import file_sha, offline_rows, require
from zenith_stages_binary import fingerprint
from zenith_stages_graph import Trace, publish, token


class DoorTrace(Trace):
    def __init__(self):
        super().__init__()
        self.geometry = {}
        self.sector = None

    def record(self, tag, *fields):
        super().record(tag, *fields)
        if tag == "sector":
            self.sector = fields[0]
        if tag == "gate":
            identity = self.sector, fields[0]
            require(identity not in self.geometry, "duplicate door")
            x, z = struct.unpack("<ff", struct.pack("<ii", fields[1], fields[2]))
            require(math.isfinite(x) and math.isfinite(z), "non-finite door")
            self.geometry[identity] = (x, z)


def point(endpoint):
    return endpoint["sector"], endpoint["gate"]


def reason(a, b, stage, positions, counts):
    if a["stage"] != stage or b["stage"] != stage:
        return "other_stage"
    if point(a) not in positions or point(b) not in positions:
        return "missing_gate"
    if point(a) == point(b):
        return "same_gate"
    if counts[point(a)] != 1:
        return "multiple_targets"
    return None


def directions(name, endpoints, positions):
    require(len(endpoints) % 2 == 0, "incomplete door pair")
    counts = Counter(point(e) for e in endpoints if e["stage"] == name)
    links = []
    skipped = Counter()
    for index, current in enumerate(endpoints):
        target = endpoints[index ^ 1]
        kind = reason(current, target, name, positions, counts)
        if kind is not None:
            skipped[kind] += 1
            continue
        x, z = positions[point(current)]
        links.append([*point(current), *point(target), x, z])
    require(len(links) + sum(skipped.values()) == len(endpoints), "portal accounting")
    return links, dict(skipped)


def reference(root, native, key, digest):
    require(native["file"] == "%08x.json" % (key & 0xffffffff), "wrong native filename")
    path = root / "native-graphs" / native["file"]
    require(not path.is_symlink() and path.stat().st_size <= 4 << 20, "unsupported graph source")
    raw = path.read_bytes()
    require(token(raw.decode("utf-8")) == native["sha256"], "graph changed")
    data = json.loads(raw)
    require(data["key"] == key, "wrong native key")
    require(digest == native["source_sha256"] == data["source_sha256"], "native origin changed")
    return data


def sector_check(stored, observed, link):
    require(observed["sectors"] == stored["sectors"], "native sector changed")
    require(set(link) == set(observed["sectors"]), "sector coverage differs")
    for name, info in link.items():
        require(info["raw_map"] == observed["sectors"][name]["map_sha256"], "different terrain")


def validate_endpoints(observed, stored, doors):
    require(len(stored) == len(observed), "unpaired endpoints")
    for actual, prior in zip(observed, stored, strict=True):
        found = (actual["stage"], actual["sector"], actual["gate"]) in doors
        require(type(prior.get("resolved")) is bool, "missing resolution status")
        require(dict(actual, resolved=found) == prior, "endpoint or resolution changed")


def row(root, key, blob, manifest, expected, checks):
    trace = DoorTrace()
    name, (digest, offset, tail, semantic) = fingerprint(blob, key, trace)
    graph = trace.graph
    link = expected[name]
    require(digest == link["sha256"] and int(tail) == link["tail"], "preload asset graph drift")
    require(0 < int(offset) <= len(blob) and link["key"] == key, "wrong record")
    stored = reference(root, manifest[name], key, digest)
    require(name == stored["stage"] and semantic == stored["semantic_sha256"], "wrong graph")
    require(stored["start"] == graph["start"] == link["start"], "wrong starting sector")
    checks[name] = graph["endpoints"], stored["endpoints"], set(trace.geometry)
    require(len(stored["endpoints"]) == 2 * graph["pairs"], "unexpected endpoint count")
    sector_check(stored, graph, link["sectors"])
    edges, skipped = directions(name, graph["endpoints"], trace.geometry)
    return name, dict(sha256=digest, endpoints=len(stored["endpoints"]), gates=len(trace.geometry),
                      routes=edges, excluded=skipped)


def compile_routes(stage_list, root, handoff):
    index = root / "native-graphs.json"
    inputs = stage_list, handoff, index
    before = {p.name: file_sha(p) for p in inputs}
    require(len(before) == 3, "ambiguous input names")
    document = json.loads(handoff.read_bytes())
    require(document["scope"] == "stage-prefix+npc-model-prefix-v1", "expected stage graph")
    require(before[stage_list.name] == document["inputs"]["StageList.db"], "wrong database")
    require(before[index.name] == document["inputs"][index.name], "wrong native index")
    manifest = json.loads(index.read_bytes())
    result, checks = {}, {}
    for key, blob in offline_rows(stage_list, "StageList"):
        name, record = row(root, key, blob, manifest, document["stages"], checks)
        require(name not in result, "duplicate stage")
        result[name] = record
    require(result.keys() == document["stages"].keys() == manifest.keys() and result, "stage coverage drift")
    doors = set()
    for name, (_, _, geometry) in checks.items():
        doors.update((name, sector, gate) for sector, gate in geometry)
    for observed, stored, _ in checks.values():
        validate_endpoints(observed, stored, doors)
    require({p.name: file_sha(p) for p in inputs} == before, "input changed during scan")
    return dict(scope="native-door-pair-suggestion-v1", handoff_sha256=before[handoff.name], stages=result)


def main():
    parser = ArgumentParser()
    parser.add_argument("--sdb", type=Path, required=True)
    parser.add_argument("--graphs", type=Path, required=True)
    parser.add_argument("--handoff", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    data = compile_routes(args.sdb / "StageList.db", args.graphs, args.handoff)
    digest = publish(args.output, data)
    rows = data["stages"].values()
    routes = sum(len(value["routes"]) for value in rows)
    print(json.dumps(dict(stages=len(rows), routes=routes, sha256=digest)))


if __name__ == "__main__":
    main()
