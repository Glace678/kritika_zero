# 【模块职责】复算字节码图的入口、路径见证与负例，不给离线工具补根。
# 【上游入口与下游输出】接收分析器 JSON、同一 JAR 及新输出地址；回报指定入口链、类型闭包及反证。
# 【线程模型与不变量】串行核验，只读取证据与包头；观察抽样名称不决定可达名单。
# 【安全修改指南（供人类与轻量 AI 阅读）】增加复核边时检验实际指令、无父节点、循环和伪根。

from pathlib import Path
from collections import deque, Counter
import argparse, hashlib, json, zipfile, struct
parser = argparse.ArgumentParser(description='Independently audit the call-path witness chain')
parser.add_argument('--jar', required=True, type=Path)
parser.add_argument('--graph', required=True, type=Path)
parser.add_argument('--output', required=True, type=Path)
options = parser.parse_args()
if not __debug__:
    parser.error('Assertions must remain enabled')
jar = options.jar
p = options.graph
with p.open("rb") as stream:
    raw = stream.read(100 * 1024 * 1024 + 1)
assert len(raw) <= 100 * 1024 * 1024
doc = json.loads(raw)
del raw
with jar.open('rb') as f:
    assert hashlib.file_digest(f, 'sha256').hexdigest() == doc['jar']
with zipfile.ZipFile(jar) as z:
    jars = {x[:-6]: x for x in z.namelist() if x.endswith('.class')}
    sizes = Counter()
    for x in jars.values():
        with z.open(x) as fh:
            a, b, c = struct.unpack('>IHH', fh.read(8))
            assert a == 3405691582
            sizes[c] += 1
assert set(jars) == set(doc['type_graph']) and len(jars) == doc['classes']
root = tuple(doc['roots'][0])
assert len(doc['roots']) == 1 and root == ('org/jfzr/ServerEntry', 'main', '([Ljava/lang/String;)V')

def type_closure(graph, start):
    path = {start: None}
    q = deque(path)
    while q:
        for to in graph[q[0]]:
            if to not in path:
                path[to] = q[0]
                q.append(to)
        q.popleft()
    return path
tc = type_closure(doc['type_graph'], root[0])

def trace(path, m, start):
    steps = []
    seen = set()
    while m != start:
        assert m not in seen and m in path and path[m]
        seen.add(m)
        source, offset, basis = path[m]
        source = tuple(source)
        steps.append([source, offset, basis, m])
        m = source
    return list(reversed(steps))
targets = {'org/jfzr/ServerEntry': 'main',
           'org/jfzr/Bootstrap': 'main',
           'org/jfzr/net/TcpService': 'start',
           'org/jfzr/net/ConnectionHandler': 'channelRead',
           'org/jfzr/handler/GameHandler': 'onPacket',
           'org/jfzr/gateway/UnifiedOpcodeDispatcher': 'resolve',
           'org/jfzr/admin/AdminControlPlane': 'handle',
           'org/jfzr/protocol/StageCombatState': 'hit',
           'org/jfzr/practice/zenith/PracticeContacts': 'opened',
           'org/jfzr/physics/fluid/ShallowWater': 'step',
           'org/jfzr/physics/navigation/NavigationMesh': None,
           'org/jfzr/fairplay/telemetry/ReviewFamily': 'inspect',
           'org/jfzr/fairplay/FairPlayBanStore': 'observeOnly',
           'org/jfzr/balance/equilibrium/CareerMonteCarlo': 'run',
           'org/jfzr/balance/equilibrium/EconomyWorkbench': 'main',
           'org/jfzr/world/quest/UniversalQuestUniverse': None}
records = {}
call_rows = {tuple(owner): (direct, virtual, dynamic) for owner, direct, virtual, dynamic in doc['calls']}
callbacks = {(tuple(a), offset, basis, tuple(b)) for a, offset, basis, b in doc['attached_callback_evidence']}

def resolves_from(virtual_target, witness):
    receiver, member, descriptor = virtual_target
    if (member, descriptor) != tuple(witness[1:]):
        return False
    return any(receiver in ancestors and witness[0] in ancestors for ancestors in doc['hierarchy'].values())

def graph_edge(source, offset, basis, target):
    direct, virtual, dynamic = call_rows.get(source, ([], [], []))
    if (source, offset, basis, target) in callbacks:
        return True
    if basis == 'dynamic_handle_candidate':
        return any(pos == offset and isinstance(node, list) and tuple(node) == target
                   for pos, kind, node in dynamic)
    if basis == 'cha_dispatch':
        return any(pos == offset and resolves_from(ref, target) for pos, kind, ref, decl in virtual)
    if basis.startswith('symbolic_'):
        return any(pos == offset and basis == 'symbolic_' + kind and decl and tuple(decl) == target
                   for pos, kind, ref, decl in virtual)
    return any(pos == offset and kind == basis and tuple(node) == target for pos, kind, node in direct)

for label, t in doc['tiers'].items():
    mm = {tuple(k): v for k, v in t['witnesses']}
    assert mm[root] is None and sum((v is None for v in mm.values())) == 1
    assert {m[0] for m in mm} == set(t['classes']) and len(mm) == t['methods']
    assert set(t['unreached']) == set(jars) - set(t['classes'])
    for m, parent in mm.items():
        trace(mm, m, root)
        if parent:
            source, offset, basis = parent
            assert graph_edge(tuple(source), offset, basis, m), (source, offset, basis, m)
    result = {}
    for owner, name in targets.items():
        reachable = sorted((m for m in mm if m[0] == owner),
                           key=lambda m: (m[1] != name, len(trace(mm, m, root)), m))
        if reachable:
            m = reachable[0]
            result[owner] = dict(status='witness', method=m, requested=name, chain=trace(mm, m, root))
        else:
            k = owner
            chain = []
            if k in tc:
                while k is not None:
                    chain.append(k)
                    k = tc[k]
            result[owner] = dict(status='type_only' if owner in tc else 'no_evidence',
                                 type_chain=list(reversed(chain)), present=owner in jars)
    records[label] = dict(classes=len(t['classes']), methods=t['methods'],
                          no_call_candidate=len(t['unreached']),
                          type_overlap=len(set(tc) & set(t['classes'])),
                          type_only=sorted(set(tc) - set(t['classes'])), samples=result)
    if label == 'installed':
        detached = next((method for method in call_rows if method not in mm and method[1] == 'main'), None)
        cannot = detached or (root[0], 'independentNegativeControl', '()V')
        assert cannot not in mm
        assert set(doc['tiers']['cha']['classes']) <= set(t['classes'])
        for a, offset, e, b in doc['attached_callback_evidence']:
            assert tuple(a) in mm and tuple(b) in mm
        trials = [(mm.copy(), cannot, None),
                  (mm.copy(), cannot, (cannot, 0, 'imaginary')),
                  (mm.copy(), cannot, (('outside', 'method', '()V'), 0, 'imaginary'))]
        assert not graph_edge(root, 0, 'invokestatic', cannot)
        for test, k, v in trials:
            test[k] = v
            try:
                trace(test, k, root)
            except AssertionError:
                pass
            else:
                raise AssertionError('fabricated path accepted')
out = dict(jar=doc['jar'], graph_sha256=hashlib.sha256(p.read_bytes()).hexdigest(),
           class_versions=sizes, default_root=root, classes=doc['classes'], methods=doc['methods'],
           constant_pool=doc['constant_pool'], ops=doc['ops'], type_closure=len(tc), tiers=records,
           attached_callback_evidence=doc['attached_callback_evidence'],
           negatives=['detached alternate main', 'rooted fake call edge', 'standalone cycle', 'missing parent'],
           limits=doc['limits'])
with options.output.open('x', encoding='utf-8') as stream:
    json.dump(out, stream, ensure_ascii=False, indent=2)
