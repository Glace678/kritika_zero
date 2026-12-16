# 【模块职责】把三轮全路径寻址和实际音频回调计时接入总账，保留原始数组和所有未达标结果。
# 【上游入口与下游输出】仅在指定冻结源码上编译自有校验器；从只读清单建新索引，记录程序摘要和每轮 PID。
# 【线程模型与不变量】串行执行，不预筛轮次。不把预先计算的指纹或单声源耗时代替完整工作负载。
# 【安全修改指南（供人类与轻量 AI 阅读）】仅在确认源码可信时显式启用；保留毫无删减的整批墙钟计时。
import csv
import io
import math
import statistics
import subprocess
import sys

from zenith_anti_shortcut_gatekeeper import digest, read_json
from zenith_checkpoint import require
from zenith_records import quantiles, timing


MODULE = "kritika_client_toolkit.fast_streaming."
SCENES = {(1, 0): "mono", (2, 1): "one_impact", (2, 8): "eight_impacts"}


def row(pid, samples, units):
    require(type(pid) is int and pid > 0, "invalid process id")
    require(samples and all(type(ns) is int and ns > 0 for ns in samples), "bad raw block")
    return dict(pid=pid, samples_ns=samples, units_per_sample=units, percentiles_ns=quantiles(samples))


def table(rows):
    require(len(rows) == 3, "expected three cold processes")
    summary = timing(rows)
    require(summary["passed"], "incomplete process or percentile evidence")
    return summary["range_median_range"]


def compile_tools(client, output):
    common = ["g++", "-std=c++20", "-O3", "-ffp-contract=off", "-Wall", "-Wextra", "-Werror"]
    wrap = "-Wl,--wrap=malloc,--wrap=calloc,--wrap=realloc,--wrap=_Znwm,--wrap=_Znam"
    programs = {
        "index-oracle": ["kritika_client_toolkit/fast_streaming/chd_oracle.cpp"],
        "mix-host": ["-fno-builtin", "zenith/audio/callback.cpp", "tools/zenith_audio_host.cpp", wrap],
    }
    hashes = {}
    for name, args in programs.items():
        binary = output / name
        require(not binary.exists() and not binary.is_symlink(), "would overwrite program")
        subprocess.run([*common, *args, "-o", binary], cwd=client, timeout=180, check=True)
        hashes[name] = digest(binary)
    return hashes


def parse_audio(raw, pid):
    seen = {}
    for fields in csv.reader(io.StringIO(raw)):
        require(len(fields) == 104, "missing callback block")
        key = tuple(map(int, fields[:2]))
        require(key in SCENES and key not in seen, "unexpected host scene")
        require(int(fields[2]) == 0, "audio allocated")
        energy = float(fields[3])
        require(math.isfinite(energy) and energy > 0.0, "invalid output energy")
        record = row(pid, list(map(int, fields[4:])), 1024)
        record.update(mode=key[0], voices=key[1], allocations=0, energy=energy)
        seen[key] = record
    require(seen.keys() == SCENES.keys(), "missing host mode")
    return {SCENES[k]: v for k, v in seen.items()}


def audio(output):
    history = {name: [] for name in SCENES.values()}
    for attempt in range(3):
        with subprocess.Popen([output / "mix-host"], stdout=subprocess.PIPE, cwd=output) as process:
            raw, _ = process.communicate(timeout=90)
            require(process.returncode == 0, "callback test failed")
        with (output / f"mix-{attempt}.csv").open("xb") as record:
            record.write(raw)
        for key, value in parse_audio(raw.decode("ascii"), process.pid).items():
            history[key].append(value)
    distributions = {name: table(rows) for name, rows in history.items()}
    for group in history.values():
        require(len({r["energy"] for r in group}) == 1, "non-reproducible callback output")
    return dict(raw=history, block_ns=distributions, frames_per_block=1024, blocks_per_scene=100,
                scope="GNU host and project allocations; not the commercial audio host.")


def lookup_records(witness):
    native = witness["native"]
    domain = witness["domain"]
    require(domain["unique_keys"] == domain["table_slots"] == domain["image_size"] > 0, "wrong address image")
    require(domain["collisions"] == 0, "slot collision")
    full = []
    means = []
    for run in native["runs"]:
        samples = run["canonical_utf8"]["raw_ns"]
        require(run["batch"] == run["blocks"] == len(samples) == 1024, "missing random batches")
        require(run["slots"] == domain["table_slots"], "native size mismatch")
        full.append(row(run["pid"], samples, run["batch"]))
        means.append(statistics.median(samples) / run["batch"])
    distribution = table(full)
    require(native["medians_ns"]["canonical_utf8"] == sorted(means), "inconsistent full-path median")
    require(native["paths_below_35ns"] is (statistics.median(means) < 35), "incorrect lookup threshold")
    require(native["paths_below_40ns"] is (statistics.median(means) < 40), "incorrect GV lookup threshold")
    return dict(rows=full, batch_ns=distribution, paths_per_batch=1024, median_ns_per_path=sorted(means))


def addresses(client, output, inventory, hashes):
    commands = [sys.executable, "-B", "-m"]
    folder = output / "index"
    receipt = output / "witness.json"
    expected = digest(inventory)
    maker = [*commands, MODULE + "chd_catalog", inventory, folder]
    with (output / "catalog.log").open("xb") as stream:
        subprocess.run(maker, stdout=stream, check=True, timeout=1800, cwd=client)
    verify = [*commands, MODULE + "chd_witness", "--inventory", inventory, "--folder", folder,
              "--oracle", output / "index-oracle", "--output", receipt]
    with (output / "witness.log").open("xb") as stream:
        result = subprocess.run(verify, stdout=stream, timeout=1800, cwd=client)
    evidence = read_json(receipt)
    require(expected == digest(inventory) == evidence["verified"]["catalog"], "inventory drift")
    require(hashes["index-oracle"] == evidence["verified"]["native"], "wrong native binary")
    records = lookup_records(evidence)
    require(result.returncode == int(not evidence["native"]["paths_below_35ns"]), "unexpected lookup exit")
    return records, evidence


def profile(client, output, inventory):
    output.mkdir(mode=0o700)
    hashes = compile_tools(client, output)
    signal = audio(output)
    lookup, witness = addresses(client, output, inventory, hashes)
    for name, expected in hashes.items():
        require(digest(output / name) == expected, "measuring binary changed")
    proof = {"binaries.json": hashes, "mixer.json": signal, "address.json": lookup, "witness.json": witness}
    # 以实跑的八个并行打击声为主回调，其他两种负载的分位与完整计时同样保留。
    runs = {"lookup": lookup["rows"], "dsp": signal["raw"]["eight_impacts"]}
    return runs, proof
