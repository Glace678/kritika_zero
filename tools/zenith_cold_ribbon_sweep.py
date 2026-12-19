"""【模块职责】绑定 GV-20 原生全轨迹证物到同轮、同源冷构建。
【上游入口与下游输出】实例为三组独立原生进程，全原始几何由另一实现只读复算。
【线程模型与不变量】模板、冷库、编译结果及三个进程分开对账；不从清单运行命令。
【安全修改指南】不会执行输入证物中的程序。只认证限定的数值轨迹，不代表游戏客户端已经接线。
"""
from pathlib import Path

from zenith_camera_witness_verify import BUILD, COLD, NATIVE, cold_product, normalized
from zenith_cold_audit import same
from zenith_cold_book import authentic
from zenith_cold_contact import window
from zenith_cold_inputs import original, require

CODE = "GV-20"
ROOT = "clean/ribbon-sweep/"
INDEX = "clean/requirements.json"
LIB = COLD + "compiled/" + NATIVE.output
PROBE = "tools/zenith_ribbon_sweep_probe.cpp"
EXE = ROOT + "own-ribbon-sweep"
LOG = ROOT + "compile.log"
TRACE = ROOT + "runs.json"
META = TRACE
NATIVE_LOG = COLD + "logs/native.json"
COLD_FILES = (BUILD, NATIVE_LOG, COLD + "logs/native.out", COLD + "logs/native.err", LIB)
OUTPUT = tuple(ROOT + f"run-{i}.gz" for i in range(3))
STDERR = tuple(ROOT + f"run-{i}.err" for i in range(3))
SUMMARY = tuple(ROOT + f"run-{i}.tsv" for i in range(3))
EVIDENCE = (INDEX, META, EXE, LOG, *OUTPUT, *SUMMARY, BUILD, NATIVE_LOG, LIB)
RAW_EVIDENCE = (*EVIDENCE, *STDERR, *(p for p in COLD_FILES if p not in EVIDENCE))

# 标准 C++ 固定规则，不从证物中接受编译器、旗标或链接配置。
COMPILE_FLAGS = ("-std=c++20", "-O2", "-Wall", "-Wextra", "-Werror", "-ffp-contract=off")


def challenge(context, spec):
    return normalized({"code": CODE, "source": context.source, "build": context.proof[BUILD],
                       "original": spec[CODE]["sha256"], "format": "gv20-original-f64-v1"})


def seeds(nonce):
    return tuple(int(nonce[i:i + 8], 16) for i in (0, 8, 16))


def verify_compiler(record, library_done, context):
    client = context.roots["client"]
    require(record["probe"] == original(client / PROBE), "different native trajectory driver")
    checker = Path(__file__).resolve().with_name("zenith_cold_ribbon_sweep_math.py")
    require(record["reference"] == original(checker), "different independent checker")
    require(record["compile_flags"] == list(COMPILE_FLAGS), "unverified probe compiler recipe")
    require(record["binary"] == original(context.bound(EXE)), "changed probe executable")
    require(record["compile_log"] == original(context.bound(LOG)), "changed compiler log")
    begin, end = record["compile_begin_ns"], record["compile_end_ns"]
    require(type(begin) is int and type(end) is int and library_done <= begin < end,
            "probe not compiled after trusted cold engine")
    return end


def verify_run(context, slot, meta, start, seen):
    from zenith_cold_ribbon_sweep_math import measure

    path = context.bound(OUTPUT[slot])
    last = window(meta, path, start, seen)
    err, table = context.bound(STDERR[slot]), context.bound(SUMMARY[slot])
    require(meta["stderr"] == original(err) and err.stat().st_size == 0, "native sweep wrote error output")
    require(meta["table"] == original(table) and table.stat().st_size > 0, "missing per-path direct output")
    return last, measure(path)


def evaluate(context):
    specs = authentic(context.read(INDEX))
    lib, done = cold_product(context)
    witness = context.read(META)
    nonce = challenge(context, specs)
    require(witness["challenge"] == nonce and witness["cold_receipt"] == context.proof[BUILD],
            "old or unrelated sweep challenge")
    require(same(witness["library"], lib), "wrong native product")
    last = verify_compiler(witness, done, context)
    runs = witness["runs"]
    require(type(runs) is list and len(runs) == len(OUTPUT), "need three independent high-speed runs")
    require(tuple(row["seed"] for row in runs) == seeds(nonce), "wrong deterministic seed sequence")
    require(len({row["output"]["sha256"] for row in runs}) == len(OUTPUT), "duplicate raw geometry")
    seen, stats = set(), []
    for slot, meta in enumerate(runs):
        last, raw = verify_run(context, slot, meta, last, seen)
        stats.append(raw)
    return dict(cold_receipt=context.proof[BUILD], runs=stats, controls_per_process=4,
                scope="Linux native authored high-speed S ribbon; not graphical or Win11 playback")


def capture_window(context, outer):
    runs = context.read(META)["runs"]
    require(type(runs) is list and len(runs) == 3, "missing independent sweep processes")
    require(outer["pid"] == runs[0]["pid"] and outer["start_ns"] <= runs[0]["start_ns"],
            "wrong sweep first process")
    require(runs[-1]["end_ns"] <= outer["end_ns"], "outside sweep measurement")


def collect(context, compiler):
    from zenith_ribbon_sweep_capture import collect as capture

    return capture(context, compiler)
