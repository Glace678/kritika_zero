# 【模块职责】把原生关卡二进制的独立解析事件编成逐关拓扑；输出节点、依赖和来源摘要，不复制原始资源。
# 【上游入口与下游输出】zenith_stages_binary 提供顺序事件，zenith_stages_verify 对照 Java 的图边和分层。
# 【线程模型与不变量】单进程只读，所有扇区先完成生产者分层再核对门端点，输出仅留必要标识和计数。
# 【安全修改指南（供人类与轻量 AI 阅读）】禁止因门缺失、循环或外部生产者而删记录；结构比对不是实机通关。
from collections import Counter, defaultdict
from hashlib import sha256
import json


def token(value):
    return sha256(value.encode("utf-8")).hexdigest() if value else "-"


def node_key(pair):
    return str(pair[0]) + ":" + str(pair[1])


def line(*columns):
    return "\t".join(map(str, columns))


def publish(path, data):
    raw = (json.dumps(data, ensure_ascii=False, sort_keys=True, separators=(",", ":")) + "\n").encode()
    with path.open("xb") as stream:
        stream.write(raw)
    return sha256(raw).hexdigest()


class Trace:
    def __init__(self):
        self.graph = {"endpoints": [], "sectors": {}}
        self.producers = {}
        self.current = None
        self.area = None
        self.index = -1

    def record(self, tag, *values):
        match tag:
            case "header":
                key, kind, stage, start, links = values
                self.graph.update(key=key, kind=kind, stage=stage, start=start, pairs=links)
            case "end":
                self.graph["endpoints"].append(dict(stage=values[0], sector=values[1], gate=values[2]))
            case "sector":
                self.begin(values)
            case "gate":
                self.area["gate_ids"].append(values[0])
            case "start":
                self.area["starts"].append(values[0])
            case "group":
                self.index += 1
                self.subindex = 0
                self.area["groups"].append(values[1])
            case "info":
                self.rule(values)
            case "population":
                if self.current is None:
                    self.area["initial"] = values[0]
                else:
                    self.current["pool_sizes"].append(values[0])
            case "actor":
                self.producers[self.active].add(token(values[0]))
            case "sections":
                self.finish()

    def begin(self, values):
        sector, path, boss, _ = values
        self.area = dict(id=sector, map_sha256=token(path), boss=bool(boss), gate_ids=[], starts=[],
                         groups=[], rules=[], layers=[], edges=[], blocked=[])
        if sector in self.graph["sectors"]:
            raise ValueError("Repeated native sector key")
        self.graph["sectors"][sector] = self.area
        self.producers = {None: set()}
        self.current = self.active = None
        self.index = -1

    def rule(self, values):
        key = (self.index, self.subindex)
        self.subindex += 1
        self.active = node_key(key)
        self.producers[self.active] = set()
        targets = [token(value) for value in values[10:10 + values[9]]]
        self.current = dict(node=self.active, repeats=values[0], predecessor=token(values[7]),
                            threshold=values[8], targets=targets, pool_sizes=[], pool_count=values[-1])
        self.area["rules"].append(self.current)

    @staticmethod
    def unlocked(rule, known, complete):
        first, second = map(int, rule["node"].split(":"))
        if second and node_key((first, second - 1)) not in complete:
            return False
        if rule["predecessor"] != "-" and rule["predecessor"] not in known:
            return False
        return not rule["threshold"] or any(actor in known for actor in rule["targets"])

    def finish(self):
        frontier = DependencyFrontier(self.area, self.producers)
        for layer in frontier.batches():
            for row in layer:
                self.link(row, frontier.known)
        for row in frontier.pending.values():
            self.link(row, frontier.known)

    def link(self, rule, known):
        if len(rule["pool_sizes"]) != rule["pool_count"]:
            raise ValueError("Incorrect pool count")
        first, second = map(int, rule["node"].split(":"))
        if second:
            self.edge("SEQUENCE", node_key((first, second - 1)), rule["node"], "-", False)
        targets = [(key, True) for key in rule["targets"]]
        if rule["predecessor"] != "-":
            targets.append((rule["predecessor"], False))
        for actor, kill in targets:
            source = "EXTERNAL"
            if actor in known:
                source = "INITIAL" if known[actor] is None else "WAVE"
            self.edge(source, known.get(actor), rule["node"], actor, kill)

    def edge(self, source, before, after, actor, kill):
        self.area["edges"].append(dict(source=source, producer=before or "-", consumer=after,
                                       actor_sha256=actor, kill=kill))


class DependencyFrontier:
    """Only new producers or sequence transitions can make a blocked rule eligible."""

    def __init__(self, area, producers):
        self.area = area
        self.producers = producers
        self.known = {actor: None for actor in producers[None]}
        self.complete = set()
        self.pending = {row["node"]: row for row in area["rules"]}
        self.position = {node: index for index, node in enumerate(self.pending)}
        self.follow = {}
        self.wait = defaultdict(set)
        expected = []
        for group, size in enumerate(area["groups"]):
            if size < 0 or size > len(area["rules"]) - len(expected):
                raise ValueError("Incorrect native trigger counts")
            expected.extend(node_key((group, i)) for i in range(size))
        if list(self.pending) != expected or len(expected) != len(area["rules"]):
            raise ValueError("Incorrect native trigger identities")
        for node, rule in self.pending.items():
            self.watch(node, rule)

    def watch(self, node, rule):
        group, offset = map(int, node.split(":"))
        if offset:
            self.follow[node_key((group, offset - 1))] = node
        if rule["predecessor"] != "-":
            self.wait[rule["predecessor"]].add(node)
        if rule["threshold"]:
            for actor in rule["targets"]:
                self.wait[actor].add(node)

    def released(self, layer):
        candidates = set()
        self.complete.update(layer)
        for key in layer:
            if key in self.follow:
                candidates.add(self.follow[key])
            for actor in self.producers[key]:
                if actor not in self.known:
                    self.known[actor] = key
                    candidates.update(self.wait.pop(actor, ()))
        active = (key for key in candidates if key in self.pending)
        return sorted(active, key=self.position.get)

    def batches(self):
        candidates = list(self.pending)
        while candidates:
            layer = [k for k in candidates if Trace.unlocked(self.pending[k], self.known, self.complete)]
            if not layer:
                break
            # Each consumer sees only the preceding layer. Equal-depth aliases prefer corpus order.
            self.area["layers"].append(layer)
            yield [self.pending.pop(key) for key in layer]
            candidates = self.released(layer)
        self.area["blocked"] = list(self.pending)


def graph_rows(graph):
    for area in graph["sectors"].values():
        head = (graph["stage"], area["id"])
        for depth, layer in enumerate(area["layers"]):
            for key in layer:
                yield line("node", *head, key, depth)
        for key in area["blocked"]:
            yield line("node", *head, key, -1)
        for edge in area["edges"]:
            yield line("edge", *head, edge["source"], edge["producer"], edge["consumer"],
                       edge["actor_sha256"], int(edge["kill"]))


def link_graphs(graphs, native):
    for name, graph in graphs.items():
        digest, prefix, tail, semantic = native[name]
        graph.update(source_sha256=digest, decoded_bytes=int(prefix), unread_bytes=int(tail),
                     semantic_sha256=semantic, scope="declared_sector_graph_only")
        if len(graph["endpoints"]) != 2 * graph["pairs"] or graph["start"] not in graph["sectors"]:
            raise ValueError("Invalid native gate list or starting area")
        for end in graph["endpoints"]:
            target = graphs.get(end["stage"], {}).get("sectors", {}).get(end["sector"], {})
            end["resolved"] = end["gate"] in target.get("gate_ids", ())


def write_graphs(output, graphs, native, processes):
    if graphs.keys() != native.keys():
        raise ValueError("Missing StageList topology")
    link_graphs(graphs, native)
    rows = Counter(row for graph in graphs.values() for row in graph_rows(graph))
    checks = {}
    for name in processes:
        evidence = (output / name / "native_dag.tsv").read_bytes()
        actual = Counter(evidence.decode("utf-8").splitlines())
        if rows != actual:
            raise ValueError("Independent node or edge mismatch: " + name)
        checks[name] = sha256(evidence).hexdigest()
    folder = output / "native-graphs"
    folder.mkdir()
    manifest = {}
    for name, graph in sorted(graphs.items()):
        filename = "%08x.json" % (graph["key"] & 0xffffffff)
        digest = publish(folder / filename, graph)
        manifest[name] = dict(file=filename, sha256=digest, source_sha256=graph["source_sha256"])
    manifest_sha = publish(output / "native-graphs.json", manifest)
    return dict(files=len(manifest), entries=sum(rows.values()), graph_index_sha256=manifest_sha,
                raw_java_dag_sha256=checks, scope="declared_sector_graph_only")
