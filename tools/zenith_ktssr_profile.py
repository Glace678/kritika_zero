# 【模块职责】独立复核 720p 及 1080p 至 4K 空域着色与小尺寸时域对照，保留冷进程逐次墙钟记录。
# 【上游入口与下游输出】调用同版客户端 EGL 浮点渲染器，逐一核对源和输出摘要、CPU 对照和独立样本。
# 【线程模型与不变量】软件 GLES 单核串行。每次冷启动不复用程序缓存，不合并各阶段的最佳时间。
# 【安全修改指南（供人类与轻量 AI 阅读）】输出是软件渲染时间而非显卡时间。负对照必须保留，不能跳过慢轮。
import math
import os
import re
import subprocess
import sys

from zenith_anti_shortcut_gatekeeper import digest, read_json
from zenith_checkpoint import require
from zenith_hot_profiles import row, table


PIXELS = 3840 * 2160
REPEATS = 8
LABELS = ("720p", "1080p")


def resolve(values, pid, pixels, count):
    require(len(values) == count, "omitted timed passes")
    return row(pid, values, pixels)


def quality(frame):
    data = frame["quality"]
    metrics = ("psnrDb", "ssimLuma")
    require(data["independentPixels"] == PIXELS, "incomplete pixel count")
    require(frame["output"] == [3840, 2160], "unexpected resolution")
    for metric in metrics:
        for variant in ("actual", "bicubic"):
            require(math.isfinite(data[variant][metric]), "non-finite image score")
    return {key: data["actual"][key] > data["bicubic"][key] for key in metrics} | {
        "bounded": data["antiRingingMaxViolation"] == 0.0,
    }


def temporal(result):
    original, weaker, cut = result["cases"]
    require(not original["disabledDepthGuard"] and not original["cameraCut"], "missing normal case")
    require(weaker["disabledDepthGuard"] and not weaker["cameraCut"], "missing negative case")
    require(cut["cameraCut"] and not cut["disabledDepthGuard"], "missing camera reset")
    require(original["revealedPixels"] > 0 and original["revealedGhostAbsoluteMax"] == 0.0, "revealed history")
    require(weaker["revealedGhostAbsoluteMax"] > .005, "weak control not distinguished")
    require(cut["historyMax"] == 0 and all(r["referenceMaxError"] <= 5e-6 for r in result["cases"]), "CPU check")
    for stage in result["cases"]:
        require(len(stage["gpuWallSamplesNs"]) == 30, "short control history")
        require(all(type(t) is int and t > 0 for t in stage["gpuWallSamplesNs"]), "invalid temporal timer")
    return original["gpuWallSamplesNs"]


def measure(client, output, index):
    receipt = output / f"actual-{index}.json"
    target = client / "tools/zenith_optics_spatial.py"
    env = dict(os.environ, LIBGL_ALWAYS_SOFTWARE="1", MESA_SHADER_CACHE_DISABLE="true",
               OMP_NUM_THREADS="1", OPENBLAS_NUM_THREADS="1", LP_NUM_THREADS="1")
    cmd = [sys.executable, "-B", target, "--output", receipt, "--temporal-plates", "--repeats", str(REPEATS)]
    with (output / f"cold-{index}.log").open("xb") as log:
        with subprocess.Popen(cmd, cwd=client, stdout=log, stderr=subprocess.STDOUT, env=env) as proc:
            code = proc.wait(timeout=1200)
            require(code == 0, "software render failed")
    data = read_json(receipt)
    require(data["pid"] == proc.pid and 0 < data["rssPeakBytes"] < 1288490188, "process mismatch or RSS")
    return data


def inspect(data, arrays):
    sequence = []
    scores = {}
    pid = data["pid"]
    inputs = ([1280, 720], [1920, 1080])
    for frame, shape, label in zip(data["actual"], inputs, LABELS, strict=True):
        require(frame["input"] == shape, "missing or substituted scale")
        current = (frame["inputSha256"], frame["outputSha256"])
        require(all(re.fullmatch("[a-f0-9]{64}", h) for h in current), "missing RGB fingerprint")
        sequence.extend(current)
        record = frame["software"]
        require(record["driver"] == data["timeProbe"]["renderer"], "inconsistent renderer")
        low = shape[0] * shape[1]
        arrays["tensor_" + label].append(resolve(record["tensorWallNs"], pid, low, REPEATS))
        arrays["spatial_" + label].append(resolve(record["spatialWallNs"], pid, PIXELS, REPEATS))
        scores[label] = quality(frame)
    require(len(set(sequence)) == 4, "reused image")
    arrays["temporal"].append(resolve(temporal(data["timeProbe"]), pid, 64 * 48, 30))
    return sequence, scores


def profile(client, output):
    output.mkdir(mode=0o700)
    probe = client / "tools/zenith_optics_spatial.py"
    before = digest(probe)
    runs = [measure(client, output, i) for i in range(1, 4)]
    counters = {"temporal": []}
    for label in LABELS:
        counters["spatial_" + label] = []
        counters["tensor_" + label] = []
    checks = [inspect(record, counters) for record in runs]
    require(all(row[0] == checks[0][0] for row in checks), "restart image drift")
    require(digest(probe) == before, "renderer changed")
    stats = {key: table(records) for key, records in counters.items()}
    proof = dict(source=before, raw=runs, quality=[item[1] for item in checks], by_pass_ns=stats,
                 scope="GLES software times; primary 1080p-to-4K spatial draw. Temporal is a 64 by 48 control.")
    return {"ktssr": counters["spatial_1080p"]}, {"ktssr.json": proof}
