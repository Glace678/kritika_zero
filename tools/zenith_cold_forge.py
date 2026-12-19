"""【模块职责】复算强化链蒙特卡洛样本与真实隔离 WAL 库存记录。
【上游入口与下游输出】冻结构建产生随机路径及三套库存事务；只读复算器检查每次动作和尾部概率。
【线程模型与不变量】三个库存 JVM 各有空白库。合法回放与统计域分开，不打开任何外来数据库。
【安全修改指南】对新增回执先验证字段和来源；证据验证时严禁执行回执内命令。"""
from collections import Counter
import csv
import gzip
import os

from zenith_cold_audit import same
from zenith_cold_contact import BUILD, run_fixed, window
from zenith_cold_inputs import original, require
from zenith_cold_prd import CAPS, COLD_FILES, JAR, TARGETS, server_product
from zenith_cold_run import resolve

ROOT = "clean/forge/"
TRACE = ROOT + "runs.json"
CHAIN = ROOT + "chains.csv.gz"
RUNS = tuple(ROOT + f"stock-{seed}.tsv" for seed in (412, 413, 414))
COMPILE = ROOT + "compile.log"
MONTE_LOG = ROOT + "monte.log"
STOCK_LOGS = tuple(ROOT + f"stock-{seed}.log" for seed in (412, 413, 414))
FEES = (70, 75, 90, 115, 150, 195, 250, 315, 390, 475, 570, 675, 790, 915, 1050)
PACKAGE = "org/jfzr/economy/zenith/"
JAVA = "server-source/src/test/java/" + PACKAGE
PRODUCERS = ("LedgerFixture", "ForgeWalReopen", "ZenithPrdOracle")
SOURCE = tuple(JAVA + name + ".java" for name in PRODUCERS)
CLASSES = tuple(ROOT + PACKAGE + name + ".class" for name in PRODUCERS)
EVIDENCE = (BUILD, JAR, TRACE, CHAIN, *CLASSES, *RUNS)
RAW_EVIDENCE = tuple(dict.fromkeys((*COLD_FILES, *EVIDENCE, COMPILE, MONTE_LOG, *STOCK_LOGS)))
PATHS = 100000
MASK = (1 << 64) - 1
GAMMA = 0x9E3779B97F4A7C15


def mix(value, first, second, shifts):
    up, middle, down = shifts
    value = ((value ^ (value >> up)) * first) & MASK
    value = ((value ^ (value >> middle)) * second) & MASK
    return value ^ (value >> down)


def mix64(value):
    return mix(value, 0xBF58476D1CE4E5B9, 0x94D049BB133111EB, (30, 27, 31))


def step_for(value):
    gamma = mix(value, 0xFF51AFD7ED558CCD, 0xC4CEB9FE1A85EC53, (33, 33, 33)) | 1
    if (gamma ^ (gamma >> 1)).bit_count() < 24:
        gamma ^= 0xAAAAAAAAAAAAAAAA
    return gamma


class Random:
    def __init__(self, state, gamma=GAMMA):
        self.state = state & MASK
        self.gamma = gamma

    def step(self):
        self.state = (self.state + self.gamma) & MASK
        return self.state

    def split(self):
        first = mix64(self.step())
        return Random(first, step_for(self.step()))

    def draw(self):
        return (mix64(self.step()) >> 11) * (2. ** -53)


def hazards(cap, target):
    low, high = 0., 1.
    for _ in range(64):
        slope = (low + high) / 2
        remaining, mean = 1., 1.
        for n in range(1, cap):
            remaining *= max(0., 1 - n * slope)
            mean += remaining
        if mean > 1 / target:
            low = slope
        else:
            high = slope
    return tuple(min(1., n * high) for n in range(1, cap)) + (1.,)


def quantile(histogram):
    remaining = PATHS * 99 // 100
    for value, count in sorted(histogram.items()):
        remaining -= count
        if remaining <= 0:
            return value
    raise ValueError("missing forge sample")


def replay_pair(control, prd, losses, baseline, wins, target):
    require(0 <= losses < len(wins) and 0 <= baseline <= 512, "invalid losses")
    for missed in range(losses):
        require(prd.draw() >= wins[missed] - 2e-15, "incorrect PRD miss")
    require(prd.draw() < wins[losses] + 2e-15, "incorrect PRD win")
    for _ in range(baseline):
        require(control.draw() >= target, "incorrect geometric miss")
    require(control.draw() < target, "incorrect geometric win")


def recompute_monte(path, seed):
    require(0 < path.stat().st_size <= 4_000_000, "invalid gzip size")
    chooser = Random(seed)
    chooser.split()  # The producer first gives its independent root checks a stream.
    chooser = chooser.split()
    levels = tuple(hazards(cap, target) for cap, target in zip(CAPS, TARGETS, strict=True))
    prd_hist, control_hist = Counter(), Counter()
    with gzip.open(path, "rt", encoding="ascii") as stream:
        header = ["seed", "max_prd", "max_geometric"]
        for level in range(1, 16):
            header.extend((f"prd_{level}", f"geometric_{level}"))
        require(next(csv.reader([stream.readline(512)])) == header, "wrong forge header")
        for _ in range(PATHS):
            row = stream.readline(512).strip().split(",")
            require(len(row) == 33, "truncated forge path")
            marker, best, worst, *values = map(int, row)
            require(marker & MASK == mix64(chooser.step()), "wrong Monte Carlo stream")
            control = Random(marker)
            prd = control.split()
            hot, base = values[::2], values[1::2]
            for a, b, wins, target in zip(hot, base, levels, TARGETS, strict=True):
                replay_pair(control, prd, a, b, wins, target)
            require((max(hot), max(base)) == (best, worst), "forge path maximum mismatch")
            prd_hist[best] += 1
            control_hist[worst] += 1
        require(stream.read(1) == "", "trailing forge path")
    before, after = quantile(control_hist), quantile(prd_hist)
    require(before > 0 and 5 * after <= 2 * before, "insufficient tail compression")
    return dict(paths=prd_hist.total(), p99_geometric=before, p99_prd=after, simulated_breaks=0)


def read_stock(stream, old, random):
    uid, count, level, pity, gold, stones, tx = map(int, stream.readline(128).split())
    old_level, old_pity, old_gold, old_stones, old_tx = old
    require(uid == 0x400000069 and count == 1, "lost or replaced gear")
    require(level in (old_level, old_level + 1), "lost gear level")
    chance = hazards(CAPS[old_level], TARGETS[old_level])[old_pity]
    rolled = random.draw()
    if level == old_level:
        require(pity == old_pity + 1 and pity < CAPS[level] and rolled >= chance - 2e-15, "bad failure pity")
    else:
        require(pity == 0 and rolled < chance + 2e-15, "bad success pity")
    require(gold == old_gold - FEES[old_level] and stones == old_stones - 1, "asset mismatch")
    require(tx == old_tx + 1, "journal mismatch")
    return level, pity, gold, stones, tx


def recompute_stock(path, seed, pid):
    require(0 < path.stat().st_size < 16000, "stock log size")
    random = Random(seed)
    state = (0, 0, 1_000_000, 99, 0)
    failures = 0
    with path.open(encoding="ascii") as stream:
        require(stream.readline(128).strip() == f"gv65 {pid} {seed} wal", "wrong WAL run")
        while state[0] < 15:
            next_state = read_stock(stream, state, random)
            failures += int(next_state[0] == state[0])
            state = next_state
        require(stream.read(1) == "", "trailing stock rows")
    require(failures > 0 and state[3] > 0, "missing failure or stock")
    return dict(items=1, attempts=state[4], failures=failures, production_breaks=0)


def evaluate(ctx):
    for path in RAW_EVIDENCE:
        ctx.bound(path)
    jar, earlier = server_product(ctx)
    trace = ctx.read(TRACE)
    require(trace["cold"] == ctx.proof[BUILD] and same(trace["jar"], jar), "wrong forge cold build")
    for source, artifact in zip(SOURCE, CLASSES, strict=True):
        require(same(original(ctx.roots["server"] / source), trace["sources"][source]), "wrong forge source")
        require(same(original(ctx.bound(artifact)), trace["classes"][artifact]), "wrong forge class")
    seen = set()
    earlier = window(trace["compile"], ctx.bound(COMPILE), earlier, seen)
    monte, *stock_runs = trace["runs"]
    # Bounded fixed process records are checked separately from the replayed rows.
    earlier = window(monte, ctx.bound(MONTE_LOG), earlier, seen)
    require(same(original(ctx.bound(CHAIN)), trace["chain"]), "forge Monte Carlo artifact drift")
    expect = (412, 413, 414)
    stock = []
    for seed, name, log, run in zip(expect, RUNS, STOCK_LOGS, stock_runs, strict=True):
        path = ctx.bound(name)
        earlier = window(run, ctx.bound(log), earlier, seen)
        stock.append(recompute_stock(path, seed, run["pid"]))
    return dict(monte_carlo=recompute_monte(ctx.bound(CHAIN), 843), stock=stock,
                monte_processes=1, stock_processes=3, cold_receipt=ctx.proof[BUILD])


def collect(ctx, unused):
    """Run pinned test source only, against the frozen actual server artifact."""
    jar, _ = server_product(ctx)
    build = ctx.read(BUILD)
    java = resolve("java").resolve(strict=True)
    javac = resolve("javac").resolve(strict=True)
    for key, executable in (("java", java), ("javac", javac)):
        require(same(original(executable), build["compilers"][key]), "wrong forge Java toolchain")
    directory = ctx.base / ROOT
    directory.mkdir()
    env = {"LC_ALL": "C", "PATH": "/usr/bin:/bin", "TMPDIR": str(directory)}
    root = ctx.roots["server"]
    library = ctx.bound(JAR)
    java_files = [str(root / item) for item in SOURCE]
    args = [str(javac), "-J-Xmx256m", "--release", "21", "-encoding", "UTF-8"]
    tests = os.pathsep.join((str(library), str(root / "app/lib/*")))
    compiled = run_fixed([*args, "-cp", tests, "-d", ".", *java_files],
                         directory, env, ctx.base / COMPILE, merge=True)
    classpath = os.pathsep.join((str(directory), tests))
    command = [str(java), "-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2",
               "-Djava.io.tmpdir=" + str(directory), "-cp", classpath]
    monte = run_fixed([*command, "org.jfzr.economy.zenith.ZenithPrdOracle", "843", ".", "--gzip-chains"],
                      directory, env, ctx.base / MONTE_LOG, merge=True)
    stock = run_stock(command, directory, env, ctx.base)
    return dict(cold=ctx.proof[BUILD], jar=jar, compile=compiled, runs=[monte, *stock],
                sources={name: original(root / name) for name in SOURCE},
                classes={name: original(ctx.base / name) for name in CLASSES},
                chain=original(ctx.base / CHAIN))


def run_stock(command, directory, env, base):
    runs = []
    for seed, path, log in zip((412, 413, 414), RUNS, STOCK_LOGS, strict=True):
        args = [*command, "org.jfzr.economy.zenith.ForgeWalReopen", str(seed), str(base / path)]
        runs.append(run_fixed(args, directory, env, base / log, merge=True))
    return runs


def capture_window(ctx, outer):
    trace = ctx.read(TRACE)
    first, last = trace["runs"][0], trace["runs"][-1]
    require(outer["pid"] == first["pid"], "wrong forge leader")
    require(outer["start_ns"] <= first["start_ns"] and last["end_ns"] <= outer["end_ns"],
            "forge capture outside observation")
