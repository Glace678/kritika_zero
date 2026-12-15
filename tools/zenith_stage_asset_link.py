# 【模块职责】把当前 StageList 的真实扇区、初始演员和候选波次绑定到 NpcList 模型引用，供同版客户端离线预热。
# 【上游入口与下游输出】输入两个离线库和已做 Java 交叉验证的 native-graphs 清单。输出仅为虚拟资源键摘要及归类，不运行游戏。
# 【线程模型与不变量】每个扇区区分开场与后续池；找不到演员或未读到尾部时明确披露。不能按文件名猜模型。
# 【安全修改指南（供人类与轻量 AI 阅读）】用 test_zenith_stage_asset_link.py 和两份原库复核；改二进制布局时必须保留头字段、门和原索引的交叉认证。

import argparse
import json
import sqlite3
import struct
from collections import Counter
from contextlib import closing
from hashlib import sha256
from pathlib import Path

from zenith_stages_binary import Cursor, fingerprint
from zenith_stages_graph import Trace, publish, token


def require(ok, note):
    if not ok:
        raise ValueError(note)


def file_sha(path):
    with path.open("rb") as file:
        return sha256_stream(file)


def sha256_stream(file):
    h = sha256()
    for block in iter(lambda: file.read(1 << 20), b""):
        h.update(block)
    return h.hexdigest()


def logical_id(text, suffix):
    path = text.replace("\\", "/").casefold()
    require(path.startswith("/") and path.endswith(suffix), "unexpected resource path")
    require(all(s not in ("", ".", "..") for s in path[1:].split("/")), "invalid resource segments")
    require(":" not in path and "\0" not in path, "not a virtual path")
    return token(path[1:])


def verify_key(value, name):
    require(name, "empty NPC name")
    current = 0
    for unit, in struct.iter_unpack("<H", name.encode("utf-16le")):
        current = (65599 * current + unit) & 0xffffffff
    require(-(1 << 31) <= value < (1 << 31) and current == value & 0xffffffff, "wrong NPC key")


def offline_rows(path, table):
    require(table in {"StageList", "NpcList"}, "wrong table")
    require(path.is_file() and not path.is_symlink(), "expected offline data")
    for suffix in ("-wal", "-shm", "-journal"):
        require(not path.with_name(path.name + suffix).exists(), "refusing live file")
    uri = path.resolve().as_uri() + "?mode=ro&immutable=1"
    with closing(sqlite3.connect(uri, uri=True)) as db:
        db.execute("PRAGMA query_only=ON")
        db.execute("PRAGMA trusted_schema=OFF")
        db.setlimit(sqlite3.SQLITE_LIMIT_LENGTH, 1 << 20)
        require(list(db.execute("SELECT name,type FROM sqlite_master")) == [(table, "table")], "schema")
        for key, data in db.execute(f"SELECT Hash, SerializedBinary FROM {table} ORDER BY Hash"):
            require(type(key) is int and type(data) is bytes, "malformed SDB")
            yield key, data


def npc_prefix(key, blob):
    source = Cursor(blob)
    name = source.text()
    verify_key(key, name)
    source.text()
    source.text()
    source.text()
    model = source.text()
    # 有些原件的模型路径有连续分隔符。不推断游戏是否折叠这些字符。
    if "//" in model.replace("\\", "/"):
        return name, None
    return name, logical_id(model, ".modelinfo")


def npc_models(path):
    models = {}
    for key, blob in offline_rows(path, "NpcList"):
        name, resource = npc_prefix(key, blob)
        require(name not in models, "duplicate NPC")
        models[name] = resource
    require(models, "empty NPC set")
    return models


class AssetTrace(Trace):
    def __init__(self, models):
        super().__init__()
        self.models = models
        self.sectors = {}
        self.initial = True

    def record(self, tag, *values):
        super().record(tag, *values)
        if tag == "sector":
            self.initial = True
            self.zone = dict(map=logical_id(values[1], ".exportedmap"), raw_map=token(values[1]),
                             initial=Counter(), waves=Counter(), absent_initial=Counter(), absent_waves=Counter())
            self.sectors[values[0]] = self.zone
        if tag == "pool":
            self.initial = False
        if tag == "actor":
            self.actor(values[0])

    def actor(self, name):
        team = "waves"
        if self.initial:
            team = "initial"
        model = self.models.get(name)
        if model is None:
            self.zone["absent_" + team][token(name)] += 1
        else:
            self.zone[team][model] += 1


def compare_zone(zone, verified):
    require(zone["raw_map"] == verified["map_sha256"], "source map mismatch")
    before = sum(zone["initial"].values()) + sum(zone["absent_initial"].values())
    after = sum(zone["waves"].values()) + sum(zone["absent_waves"].values())
    require(before == verified["initial"], "wrong initial count")
    require(after == sum(sum(rule["pool_sizes"]) for rule in verified["rules"]), "wrong wave count")


def bind_row(models, key, blob, manifest, location):
    trace = AssetTrace(models)
    name, (raw, offset, tail, semantic) = fingerprint(blob, key, trace)
    entry = manifest[name]
    filename = "%08x.json" % (key & 0xffffffff)
    require(entry["file"] == filename and entry["source_sha256"] == raw, "wrong native index")
    path = location / filename
    require(not path.is_symlink() and path.stat().st_size <= 4 << 20, "unexpected graph")
    saved = path.read_bytes()
    require(entry["sha256"] == sha256(saved).hexdigest(), "native graph changed")
    graph = json.loads(saved)
    require(graph["key"] == key and graph["stage"] == name, "wrong native graph")
    require(graph["semantic_sha256"] == semantic and graph["source_sha256"] == raw, "model drift")
    require(graph["start"] == trace.graph["start"] and graph["sectors"] == trace.graph["sectors"], "dag drift")
    for sector, zone in trace.sectors.items():
        compare_zone(zone, graph["sectors"][sector])
    return name, dict(key=key, start=graph["start"], sha256=raw, tail=int(tail), sectors=trace.sectors)


def bind(sdb, graph_root):
    stages = sdb / "StageList.db"
    actors = sdb / "NpcList.db"
    index = graph_root / "native-graphs.json"
    inputs = (stages, actors, index)
    before = {p.name: file_sha(p) for p in inputs}
    manifest = json.loads(index.read_bytes())
    models = npc_models(actors)
    linked = {}
    for key, blob in offline_rows(stages, "StageList"):
        name, row = bind_row(models, key, blob, manifest, graph_root / "native-graphs")
        require(name not in linked, "stage duplicate")
        linked[name] = row
    require(len(linked) > 0 and linked.keys() == manifest.keys(), "native stage omission")
    require(before == {p.name: file_sha(p) for p in inputs}, "files changed while reading")
    invalid = sorted(token(name) for name, value in models.items() if value is None)
    return dict(scope="stage-prefix+npc-model-prefix-v1", inputs=before, npc_rows=len(models),
                ambiguous_npc_paths=invalid, stages=linked)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--sdb", type=Path, required=True)
    parser.add_argument("--graphs", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    data = bind(args.sdb, args.graphs)
    digest = publish(args.output, data)
    print(json.dumps(dict(rows=len(data["stages"]), npcs=data["npc_rows"], sha256=digest)))


if __name__ == "__main__":
    main()
