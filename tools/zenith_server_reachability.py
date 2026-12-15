# 【模块职责】按正式服务端 JAR 的 javap 指令与常量池分层构建离线可达图。
# 【上游入口与下游输出】接收本机 JDK 21、单一 JAR 与新输出地址；仅以 ServerEntry.main 作根，输出方法见证与保守候选。
# 【线程模型与不变量】串行分批读取，不执行目标服务；注册回调、静态多态与类型边不相互冒充。
# 【安全修改指南（供人类与轻量 AI 阅读）】修改后复查注册字节码、伪根反例及真实 JAR；缺任一证明不报锁通过。

import collections as c
import argparse, hashlib, json, re, subprocess, sys, zipfile, os
from pathlib import Path

def sha(f):
    with open(f, 'rb') as s:
        return hashlib.file_digest(s, 'sha256').hexdigest()
parser = argparse.ArgumentParser(
    description='JDK 21 application call graph; diagnostic, not formal gate acceptance')
parser.add_argument('--jar', required=True, type=Path)
parser.add_argument('--output', required=True, type=Path)
parser.add_argument('--javap', required=True, type=Path)
options = parser.parse_args()
if not __debug__:
    parser.error('Assertions must remain enabled for the evidence contract')

def audit_error(kind, error, traceback):
    print(f'Audit error: {kind.__name__}: {error}', file=sys.stderr)
    raise SystemExit(2)

sys.excepthook = audit_error
p = options.jar.resolve(strict=True)
tool = options.javap.resolve(strict=True)
out = options.output
if out.exists() or out.is_symlink():
    parser.error('Use a fresh output path')
env = os.environ.copy()
for key in ('JAVA_TOOL_OPTIONS', 'JDK_JAVA_OPTIONS', '_JAVA_OPTIONS', 'CLASSPATH'):
    env.pop(key, None)
version = subprocess.check_output([str(tool), '-version'], encoding='utf-8', env=env).strip()
if not re.fullmatch('21(?:\\.\\d+)+(?:[-+].+)?', version):
    parser.error('JDK 21 javap required')
jar_digest = sha(p)
with zipfile.ZipFile(p) as z:
    assert z.testzip() is None
    cls = [x[:-6] for x in z.namelist() if x.endswith('.class')]
    assert len(cls) == len(set(cls)) and cls and all((re.fullmatch('[\\w/$]+', k) for k in cls))
    primary = z.read('META-INF/MANIFEST.MF').decode('utf-8').splitlines()
    entries = [line for line in primary[:primary.index('')] if line.startswith('Main-Class:')]
    assert entries == ['Main-Class: org.jfzr.ServerEntry']
methods = {}
types = {}
events = c.Counter()

def ref(tag, value, source):
    owner, sp, name = value.partition(':')
    assert sp
    if '.' not in owner:
        owner = source + '.' + owner
    a, b = owner.rsplit('.', 1)
    return (a, b.strip('"'), name.split()[0])
cp = re.compile('^\\s+#(\\d+) = (\\w+)\\s+(.*?)(?:\\s+// (.*))?$')
inst = re.compile('^\\s+(\\d+):\\s+(\\w+)\\s+#(\\d+)')

def erase_generics(value):
    previous = None
    while value != previous:
        previous = value
        value = re.sub(r'<[^<>]*>', '', value)
    return value

def interfaces(declaration):
    segment = declaration.split(' implements ', 1)
    if len(segment) == 2:
        inherits = segment[1]
    elif 'interface ' in declaration and ' extends ' in declaration:
        inherits = declaration.split(' extends ', 1)[1]
    else:
        inherits = ''
    return [entry.strip().replace('.', '/') for entry in erase_generics(inherits).split(',')
            if entry.strip()]

def put_method(owner, signature, descriptor, entry):
    name = '<clinit>' if signature == 'static {};' else signature.split('(', 1)[0].split()[-1]
    name = '<init>' if name == owner.replace('/', '.') else name
    method = owner, name, descriptor.split(': ', 1)[1]
    assert method not in methods
    methods[method] = []
    entry['methods'].append(method)
    return method

def parse(stream):
    obj = None
    for raw in stream:
        l = raw.rstrip('\r\n')
        if l.startswith('Classfile '):
            owner = l.split('!/', 1)[1][:-6]
            assert owner not in types and owner in cls
            obj = types[owner] = {'cp': {}, 'sup': None, 'ifaces': [], 'methods': [], 'boot': {}}
            body = False
            inside = False
            bsm = False
            sig = None
            method = None
            continue
        if l.startswith('  super_class:'):
            if ' // ' in l:
                obj['sup'] = l.split(' // ', 1)[1]
            continue
        if l.startswith(('public ', 'class ', 'final ', 'abstract ', 'interface ')) and (not body):
            obj['ifaces'] = interfaces(l)
            continue
        if l == '{':
            body = True
            inside = True
            continue
        if l == '}':
            inside = False
            continue
        if l == 'BootstrapMethods:':
            bsm = True
            continue
        if bsm and re.match('^  \\d+: #\\d+', l):
            idx, num = map(int, re.match('^  (\\d+): #(\\d+)', l).groups())
            obj['boot'][idx] = [num]
            continue
        if bsm and re.match('^      #\\d+', l):
            obj['boot'][idx].append(int(re.match('^      #(\\d+)', l)[1]))
            continue
        if bsm and l and (not l.startswith(' ')):
            bsm = False
            continue
        if not body and (m := cp.match(l)):
            idx, kind, v, comment = m.groups()
            obj['cp'][int(idx)] = (kind, v.strip(), comment)
            continue
        if inside and l.startswith('  ') and (not l.startswith('   ')):
            sig = l.strip()
            method = None
            continue
        if inside and sig and l.startswith('    descriptor: ('):
            method = put_method(owner, sig, l, obj)
            continue
        if method and inside and (m := inst.match(l)):
            code, op, n = m.groups()
            if op.startswith('invoke') or op in ('new', 'putstatic', 'getstatic', 'ldc', 'ldc_w', 'ldc2_w'):
                methods[method].append((int(code), op, int(n)))
args = [str(tool), '-J-Xms128m', '-J-Xmx512m', '-p', '-v', '-c', '-classpath', str(p)]
for at in range(0, len(cls), 64):
    command = args + [entry.replace('/', '.') for entry in cls[at:at + 64]]
    with subprocess.Popen(command, stdout=subprocess.PIPE, encoding='utf-8', env=env) as child:
        parse(child.stdout)
        assert child.wait() == 0
assert set(types) == set(cls)
assert all((row['cp'] for row in types.values()))

def ancestors(k):
    seen = []
    lineage = c.deque([k])
    while lineage:
        a = lineage.popleft()
        if a in seen:
            continue
        seen.append(a)
        if a in types:
            lineage.extend([x for x in [types[a]['sup'], *types[a]['ifaces']] if x])
    return seen
family = {k: ancestors(k) for k in cls}

def resolve(t):
    a, n, d = t
    for owner in [a] if n == '<init>' else family.get(a, [a]):
        x = (owner, n, d)
        if x in methods:
            return x

def initializer(owner):
    while owner in types:
        t = (owner, '<clinit>', '()V')
        if t in methods:
            yield t
        owner = types[owner]['sup']
types_only = {}
exact = {}
virt = c.defaultdict(list)
dynamic = c.defaultdict(list)
alloc = c.defaultdict(set)
external = c.Counter()
for owner, obj in types.items():
    referenced = set()
    for kind, v, comment in obj['cp'].values():
        if kind == 'Class' and comment:
            t = comment.strip('"')
            if t in types:
                referenced.add(t)
            referenced.update((x for x in re.findall('L([^;]+);', t) if x in types))
        if kind in ('Methodref', 'InterfaceMethodref', 'Fieldref', 'NameAndType', 'MethodType') and comment:
            referenced.update((x for x in re.findall('L([^;]+);', comment) if x in types))
            a = comment.partition(':')[0].rpartition('.')[0]
            if a in types:
                referenced.add(a)
    types_only[owner] = sorted(referenced - {owner})
    for m in obj['methods']:
        targets = []
        for off, op, i in methods[m]:
            kind, v, comment = obj['cp'][i]
            events[op] += 1
            if op in ('new', 'getstatic', 'putstatic'):
                owner2 = comment if op == 'new' else ref(kind, comment, owner)[0]
                if op == 'new' and owner2 in types:
                    alloc[m].add(owner2)
                targets.extend(((off, 'init_' + op, t) for t in initializer(owner2)))
            if op == 'invokedynamic' or kind == 'Dynamic':
                b = int(re.match('#(\\d+):', comment)[1])
                bs = obj['boot'][b]
                bk, bv, bootstrap = obj['cp'][bs[0]]
                assert bk == 'MethodHandle'
                dynamic[m].append((off, 'bootstrap', bootstrap))
                for ptr in bs[1:]:
                    kx, vx, cx = obj['cp'][ptr]
                    if kx == 'MethodHandle':
                        handle, pair = cx.split(' ', 1)
                        t = resolve(ref(kx, pair, owner))
                        if t:
                            dynamic[m].append((off, handle, t))
            elif op.startswith('invoke'):
                t = ref(kind, comment, owner)
                d = resolve(t)
                if t[0] not in types:
                    external[t[0]] += 1
                if op in ('invokevirtual', 'invokeinterface'):
                    virt[m].append((off, op, t, d))
                elif d:
                    targets.append((off, op, d))
                if op == 'invokestatic':
                    targets.extend(((off, 'init_static', j) for j in initializer(d[0] if d else t[0])))
        exact[m] = targets

def callsite(m, opcode, owner, name):
    source = types[m[0]]['cp']
    return [(off, opcode) for off, op, index in methods[m]
            if op == opcode and ref(source[index][0], source[index][2], m[0])[:2] == (owner, name)]

def select(owner, name, desc=None):
    found = [m for m in types[owner]['methods'] if m[1] == name and (desc is None or m[2] == desc)]
    assert len(found) == 1, (owner, name, found)
    return found[0]
boot = select('org/jfzr/Bootstrap', 'main')
tcp = select('org/jfzr/net/TcpService', 'start')
assert callsite(tcp, 'invokevirtual', 'io/netty/bootstrap/ServerBootstrap', 'childHandler')
initializer_type = 'org/jfzr/net/TcpService$1'
assert initializer_type in alloc[tcp] and 'io/netty/channel/ChannelInitializer' in family[initializer_type]
init = select(initializer_type, 'initChannel', '(Lio/netty/channel/socket/SocketChannel;)V')
pipe = callsite(init, 'invokeinterface', 'io/netty/channel/ChannelPipeline', 'addLast')
assert pipe and 'org/jfzr/net/ConnectionHandler' in alloc[init]
registered = callsite(tcp, 'invokevirtual', 'io/netty/bootstrap/ServerBootstrap', 'childHandler')
attach = [(tcp, registered[0][0], 'netty_registered_initializer', init)]
handlers = ['WorldStatusHandler', 'GatewayHandler', 'GameHandler']
holders = []
for name in handlers:
    k = 'org/jfzr/handler/' + name
    holders.extend((m for m in methods if k in alloc[m] and 'org/jfzr/net/TcpService' in alloc[m]))
assert holders
for name in ('channelActive', 'channelRead', 'channelInactive', 'exceptionCaught',
             'userEventTriggered', 'channelWritabilityChanged'):
    candidates = [m for m in types['org/jfzr/net/ConnectionHandler']['methods'] if m[1] == name]
    for m in candidates:
        attach.append((init, pipe[0][0], 'netty_installed_handler', m))
callback_map = c.defaultdict(list)
for source, off, why, target in attach:
    callback_map[source].append((off, why, target))
root = ('org/jfzr/ServerEntry', 'main', '([Ljava/lang/String;)V')
assert root in methods
exact[root].extend(((-1, 'launcher_initialization', t) for t in initializer(root[0])))

def walk(mode):
    reached = {root: None}
    frontier = c.deque([root])
    while frontier:
        a = frontier.popleft()
        nexts = exact[a].copy()
        for off, why, ref, d in virt[a]:
            if d:
                nexts.append((off, 'symbolic_' + why, d))
            if mode in ('cha', 'installed'):
                receiver, n, desc = ref
                nexts.extend((off, 'cha_dispatch', target)
                             for k, family_members in family.items() if receiver in family_members
                             and (target := resolve((k, n, desc))))
        if mode != 'direct':
            nexts.extend((off, 'dynamic_handle_candidate', target)
                         for off, why, target in dynamic[a] if isinstance(target, tuple))
        if mode == 'installed':
            nexts.extend(callback_map[a])
        for off, why, target in nexts:
            if target not in reached:
                reached[target] = (a, off, why)
                frontier.append(target)
    return reached
tiers = {name: walk(name) for name in ['direct', 'dynamic', 'cha', 'installed']}

def fingerprint(graph):
    return hashlib.sha256(json.dumps(graph, sort_keys=True, separators=(',', ':')).encode()).hexdigest()
def tier_record(paths):
    owners = {method[0] for method in paths}
    return dict(methods=len(paths), classes=sorted(owners), unreached=sorted(set(cls) - owners),
                witnesses=sorted(paths.items()))

anchor_names = ('ServerEntry', 'Bootstrap', 'TcpService', 'UnifiedOpcodeDispatcher', 'AdminControlPlane')
assert sha(p) == jar_digest
report = dict(jar=jar_digest, javap=version, classes=len(types), methods=len(methods),
              constant_pool=sum(len(entry['cp']) for entry in types.values()), ops=events,
              type_graph=types_only, roots=[root], hierarchy=family,
              tiers={k: tier_record(v) for k, v in tiers.items()},
              anchors={k: {a: [m for m in v if m[0].endswith('/' + a)] for a in anchor_names}
                       for k, v in tiers.items()},
              external_ref_owners=external, attached_callback_evidence=attach,
              listener_allocation_methods=sorted(set(holders)),
              calls=[[m, exact[m], virt[m], dynamic[m]] for m in sorted(methods)
                     if exact[m] or virt[m] or dynamic[m]],
              control_allocations=[[m, sorted(alloc[m])] for m in sorted(alloc)],
              limits=[
                  'A path follows syntactic branches, not proved runtime conditions.',
                  'Direct tier includes symbolic resolution, not proven receiver types.',
                  'Dynamic handles and CHA are conservative candidates.',
                  'External callbacks not explicitly registered in this report are unproved.',
                  'Reflection and class initialization through inherited fields need another audit.',
                  'No native bridge, CLI, or formal pillar acceptance is inferred.'])
report['strict'] = dict(
    passed=False, production_core_coverage='unmeasured', auxiliary_jar_classes=len(types),
    reasons=['Reviewed per-pillar production-core inventory not supplied',
             'Runtime target and external dispatch completeness not certified',
             'Client native bridge and CLI require independent evidence'])
with out.open('x', encoding='utf-8') as stream:
    encoder = json.JSONEncoder(ensure_ascii=False, separators=(',', ':'))
    remaining = 100 * 1024 * 1024
    for fragment in encoder.iterencode(report):
        remaining -= len(fragment.encode('utf-8'))
        if remaining < 0:
            raise ValueError('diagnostic output exceeds the 100 MiB cap')
        stream.write(fragment)
raise SystemExit(1)
