"""【模块职责】只读重算两级真实阴影图的全过程，验证各像素亮度方差。
【上游入口与下游输出】绑定固定条款、冻结双源、指定浏览器和本机实测原证，再输出可验读数。
【线程模型与不变量】验证不执行证物；每轮 1000×2 路，三独立子进程，所有数组有界。
【安全修改指南】只针对 Linux 工坊模式，不替代真实客户端或原版 D3D9。
"""
import argparse
import gzip
from hashlib import sha256
import json
from math import dist, sin
import os
from pathlib import Path
import subprocess
import sys
from time import monotonic_ns

import numpy as np

from zenith_anti_shortcut_gatekeeper import fingerprint
from zenith_cold_book import authentic
from zenith_cold_inputs import digest, require
from zenith_cold_run import write

CODE = "GV-109"
BUILD = "clean/build.json"
INDEX = "clean/requirements.json"
ROOT = "clean/shadow-cascades/"
TRACE = ROOT + "capture.json"
BROWSER = "0439941c32889526ea77360a5c9bce63ab008bf13244aed5fb0c775d373b7ef4"
COLLECTOR = "tools/zenith_shadow_cascades_capture.py"
TAGS = ("one", "two", "three")
RAWS = ("draws.json", "snap.gz", "float.gz", "light.bin", "empty.bin")
EVIDENCE = (BUILD, INDEX, TRACE, *(ROOT + tag + "-" + raw for tag in TAGS for raw in RAWS))
RAW_EVIDENCE = EVIDENCE
SHAPE = (1000, 64, 128)
LENGTH = 1000 * 8192
FILES = ("model_viewer_upgrade/p9_workshop.py", "model_viewer_upgrade/zenith.html",
         "model_viewer_upgrade/zenith_geometry.py", "model_viewer_upgrade/zenith_shadow.js",
         "model_viewer_upgrade/zenith_view.js", "model_viewer_upgrade/zenith_optics.js",
         "zenith/optics/optics_math.hlsl", "zenith/optics/shadow_math.hlsl", "zenith/mesh/analytic.py")


def basis(context):
    require(context.read(BUILD)["source"] == context.source, "wrong shadow cold source")
    clause = authentic(context.read(INDEX))[CODE]["sha256"]
    data = [CODE, context.source, context.proof[BUILD], clause, BROWSER]
    return sha256(json.dumps(data, sort_keys=True).encode()).hexdigest()


def seed(challenge, index):
    return (int(challenge[4 * index:4 * index + 4], 16) % 1000 + 1) / 100.0


def sample_pose(tick, initial):
    return (round(-.112 + .226 * tick / 999, 6), round(.081 * sin(tick * .021 + initial * .033), 6))


def validate_draws(draws, expected_pose, slope, snapped, empty=False):
    require(len(draws) == 3, "wrong actual draw count")
    indices = 5016
    if empty:
        indices = 0
    expected = [("D", [4, indices, 5123], [0, 0, 64, 64], 1, 0),
                ("D", [4, indices, 5123], [0, 64, 64, 64], 1, 1),
                ("G", [4, 0, 3], [0, 0, 128, 64], 0, None)]
    for row, entry in zip(draws, expected, strict=True):
        mode, args, vp, bound, position, light, enabled, level = row
        kind, count, viewport, framebuffer, lane = entry
        require((mode, args, vp, bound)==(kind, count, viewport, framebuffer), "wrong D24/receiver GPU draw")
        require(level == [lane] or lane is None, "wrong cascade layer")
        require(len(position)==2 and dist(position, expected_pose)<5.e-8, "stationary or wrong applied camera")
        require(len(light)==1 and abs(light[0] - slope)<5.e-8 and enabled==[snapped], "wrong light/snap state")


def source_hashes(client):
    return {name:digest(client / name) for name in FILES}


def frame_bytes(path):
    require(0 < path.stat().st_size <= 4 * 1024 * 1024, "invalid compressed readback size")
    with gzip.open(path, "rb") as stream:
        source=stream.read(LENGTH + 1)
    require(len(source)==LENGTH, "incorrect 1000-frame cardinality")
    return np.frombuffer(source, np.uint8).reshape(SHAPE)


def variance(frames):
    n=frames.shape[0]
    values=frames.astype(np.int64)
    numerator=n * np.einsum("ijk,ijk->jk", values, values, dtype=np.int64) - values.sum(axis=0)**2
    result=[]
    for lane in (slice(0, 64), slice(64, 128)):
        base=frames[0, :, lane]
        require(np.count_nonzero(base==255)>0 and np.count_nonzero(base<255)>0
                and np.unique(base).size>=3, "empty or flat static shadow")
        exact=numerator[:, lane]
        require(np.all(exact>=0), "invalid integer variance")
        result.append(dict(maximum_numerator=int(exact.max()), changed_pixels=int(np.count_nonzero(exact))))
    return result


def readback(context, prefix):
    stable=frame_bytes(context.bound(prefix + "snap.gz"))
    loose=frame_bytes(context.bound(prefix + "float.gz"))
    snap, floating=variance(stable), variance(loose)
    require(all(x["maximum_numerator"]==0 for x in snap), "nonzero snapped brightness variance")
    require(all(x["maximum_numerator"]>0 for x in floating), "missing unquantized movement control")
    raw=context.bound(prefix + "light.bin").read_bytes()
    require(len(raw)==16384, "wrong light pair length")
    one, two=np.frombuffer(raw, np.uint8).reshape((2, 64, 128))
    require(np.array_equal(one, stable[0]), "unrelated fixed-light pixels")
    changed=(one!=two)
    bright=[int(changed[:, :64].sum()), int(changed[:, 64:].sum())]
    require(min(bright)>0, "changing light must move both shadow images")
    empty=context.bound(prefix + "empty.bin").read_bytes()
    require(empty==bytes([255]) * 8192, "nonempty zero-geometry witness")
    return dict(snap=snap, float=floating, light_changed=bright)


def inputs(context, run, challenge, index):
    tag=TAGS[index]
    prefix=ROOT + tag + "-"
    path=context.bound(prefix + "draws.json")
    require(0<path.stat().st_size<2 * 1024 * 1024, "invalid GPU call trace size")
    points=json.loads(path.read_bytes())
    initial=seed(challenge, index)
    require(points["challenge"]==challenge and points["seed"]==initial, "stale shadow trace")
    require(points["browser"]=="156.0.8078.149" and set(points["source_responses"])==
            {"/zenith/sample", "/zenith/shadow-source"}, "wrong browser responses")
    last=(0., 0.)
    for target, mode in ((1, "snap"), (0, "floating")):
        require(len(points[mode])==1000, "wrong camera pose cardinality")
        for tick, draws in enumerate(points[mode]):
            current=sample_pose(tick, initial)
            if tick:
                require(0 < dist(last, current) < .018, "not a subpixel trajectory")
            validate_draws(draws, current, .38, target)
            last=current
    first, second=points["light"]
    validate_draws(first, last, .38, 1)
    validate_draws(second, last, .65, 1)
    validate_draws(points["empty"], (0, 0), .38, 1, empty=True)
    response = points["source_responses"]
    require(response == expected_responses(context.roots["client"]), "unrelated first-party WebGL response")
    return readback(context, prefix), response


def expected_responses(client):
    optics = client / "zenith/optics"
    leaves = (("math", "optics_math.hlsl"), ("shadow", "shadow_math.hlsl"))
    shaders = {key: (optics / leaf).read_text(encoding="utf-8") for key, leaf in leaves}
    body = json.dumps(shaders, allow_nan=False, ensure_ascii=False, separators=(",", ":")).encode()
    geometry = "3e7385a566d2f7fc346a0a84af35513c25a632b1209b467cf326bd9a5f625d74"
    return {"/zenith/sample": geometry, "/zenith/shadow-source": sha256(body).hexdigest()}


def evaluate(context, preview=False):
    challenge=basis(context)
    doc=context.read(TRACE)
    require(challenge==doc["challenge"] and doc["browser"]==BROWSER, "stale cold challenge or browser")
    require(doc["sources"]==source_hashes(context.roots["client"]), "wrong shadow production source")
    if not preview:
        collector = context.roots["client"] / COLLECTOR
        require(doc["preview"] is False and collector.resolve(strict=True)==collector,
                "preview or indirect collector cannot qualify")
        require(doc["collector"]==digest(collector), "wrong frozen shadow collector")
    last=max(step["end_ns"] for step in context.read(BUILD)["steps"].values())
    pids=set()
    results=[]
    responses=[]
    for index, row in enumerate(doc["runs"]):
        pid, start, end=(row[key] for key in ("pid", "start_ns", "end_ns"))
        require(all(type(x) is int for x in (pid, start, end)) and pid>0 and last<=start<end
                and pid not in pids and row["exit"]==0, "invalid capture process window")
        pids.add(pid)
        last=end
        values, selected=inputs(context, row, challenge, index)
        results.append(values)
        responses.append(selected)
    require(len(results)==3 and all(item==responses[0] for item in responses), "ambiguous capture sources")
    require(len({seed(challenge, index) for index in range(3)}) == 3, "repeated shadow pose seeds")
    return dict(scope="Linux Workshop two orthographic light cascades; not D3D9, full game, or Windows",
                frames=6000, pixels=49152000, results=results)


def capture_window(context, row):
    runs=context.read(TRACE)["runs"]
    require(row["pid"]==runs[0]["pid"] and row["start_ns"]<=runs[0]["start_ns"]
            and runs[-1]["end_ns"]<=row["end_ns"], "shadow capture escaped observation")


def child(command, scratch):
    env={"PATH":os.defpath, "LC_ALL":"C.UTF-8", "TMPDIR":str(scratch)}
    start=monotonic_ns()
    options = dict(cwd=scratch, env=env, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    with subprocess.Popen(command, **options) as process:
        try:
            output, errors=process.communicate(timeout=180)
        except subprocess.TimeoutExpired:
            process.kill()
            process.communicate()
            raise
        end=monotonic_ns()
        require(process.returncode==0, (output + errors)[-2500:].decode(errors="replace"))
        return dict(pid=process.pid, start_ns=start, end_ns=end, exit=process.returncode)


def collect(context, browser, trusted_collector, preview):
    require(digest(browser)==BROWSER, "incorrect local browser")
    challenge=basis(context)
    out=context.base / ROOT
    out.mkdir()
    pre=source_hashes(context.roots["client"])
    collector_hash=digest(trusted_collector)
    runs=[]
    for index, tag in enumerate(TAGS):
        command=[sys.executable, "-B", str(trusted_collector), "--client", str(context.roots["client"]),
                 "--browser", str(browser), "--output", str(out), "--tag", tag,
                 "--seed", str(seed(challenge, index)), "--challenge", challenge]
        runs.append(child(command, out))
    require(pre==source_hashes(context.roots["client"]), "changed source during capture")
    require(collector_hash==digest(trusted_collector), "changed collector during capture")
    write(context.base / TRACE, dict(challenge=challenge, browser=BROWSER, sources=pre, runs=runs,
                                  preview=preview, collector=collector_hash))
    return runs


def cli():
    parser=argparse.ArgumentParser(description=__doc__)
    for name in ("server", "client", "evidence", "browser"):
        parser.add_argument("--" + name, required=True, type=Path)
    parser.add_argument("--expected-build", required=True)
    parser.add_argument("--capture-preview", action="store_true")
    args=parser.parse_args()
    roots={side:getattr(args, side).resolve(strict=True) for side in ("server", "client")}
    evidence=args.evidence.resolve(strict=True)
    require(not any(evidence.is_relative_to(path) for path in roots.values()), "unsafe evidence location")
    from zenith_camera_cold_capture import bind
    from zenith_cold_matrix import Context
    proof=bind(evidence, (BUILD, INDEX))
    require(proof[BUILD]==args.expected_build, "unapproved build hash")
    source={side:fingerprint(path) for side, path in roots.items()}
    context=Context(evidence, roots, proof, source, {})
    official=roots["client"] / COLLECTOR
    if args.capture_preview:
        official=Path(__file__).with_name(Path(COLLECTOR).name)
    runs=collect(context, args.browser.resolve(strict=True), official, args.capture_preview)
    proof.update(bind(evidence, EVIDENCE))
    require(source=={side:fingerprint(path) for side, path in roots.items()}, "dirty source")
    result=evaluate(context, preview=args.capture_preview)
    canon=authentic(context.read(INDEX))[CODE]["sha256"]
    receipt=dict(pid=runs[0]["pid"], start_ns=runs[0]["start_ns"], end_ns=runs[-1]["end_ns"],
                 name=CODE, contract=canon, source=source, build=proof[BUILD], exit=0, measured=True,
                 values=result, evidence_hashes={name:proof[name] for name in EVIDENCE})
    if args.capture_preview:
        receipt["formal_acceptance"]=False
        print(json.dumps(receipt, sort_keys=True))
        return
    path=evidence / ("clean/checks/" + CODE + ".json")
    require(not path.exists() and not path.is_symlink(), "existing shadow observation")
    write(path, receipt)
    print(json.dumps(receipt, sort_keys=True))


if __name__=="__main__":
    cli()
