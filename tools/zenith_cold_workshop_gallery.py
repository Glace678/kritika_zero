"""【模块职责】复核升级版旧查看器的高清摄影棚是否同一帧真正消费四种效果。
【上游入口与下游输出】三个独立原查看器回环启动产生的原始 PNG、授权拓扑与来源；复算变化。
【线程模型与不变量】只读，不解压原商业资产、不修改原程序；已绑定的源码和证物不得改写。
【安全修改指南】只有完整旧入口、原样几何交接及像素证据才能签 GV-138；未测原游戏或 Windows。
"""

from hashlib import sha256
import json
from statistics import median

import numpy as np
from PIL import Image

from zenith_cold_inputs import digest, require

CODE = "GV-138"
ROOT = "optics/legacy-gallery/"
SHOTS = ("portrait", "main-band-1", "main-band-2", "main-band-3", "no-dof", "no-face",
         "subsequent-pose", "restored", "frozen-during-encode")
RECEIPTS = ("1", "2", "3")
EVIDENCE = tuple(ROOT + lane + "/" + shot + ".png" for lane in RECEIPTS for shot in SHOTS)
EVIDENCE += tuple(ROOT + lane + "/proof.json" for lane in RECEIPTS)
OLD_VIEWER = {
    "server.py": "51d26bf87f5afa1467baa0fa3554ff8d1b962d42c36fdf10722691074cf7c716",
    "kritika_parser.py": "a6a70efdc3661299bf17d5a22dfc2fb46dcfdf09b2aea6291239add491f692a1",
    "static/index.html": "246003f8166eb4cd3c444bf4de483c2da07e56ab267f107927f5de3ed3a71594",
}
PINNED = {
    "model_viewer_upgrade/zenith_legacy_start.py":
        "67aaaab7894b0320a759c9b5d3477b780561fc6cb2e685d33cafc6180718cedc",
    "model_viewer_upgrade/zenith_legacy_adapter.py":
        "46fd230ca34dcc16e65061d1bb7786ea9f1057a43022c8cc726383f032985e53",
    "model_viewer_upgrade/zenith_legacy_select.js":
        "f671a196c47044dc390350fcc145891e73441304ef66f450cc825ba118445c8f",
    "model_viewer_upgrade/zenith_legacy_import.js":
        "f56164207d9f4237ea003d5be1fc207b635b71dcdcaab6d51d0ca392767c4a20",
    "model_viewer_upgrade/p9_workshop.py":
        "d4753eb191c67bfa5a5b53befc311944030d14f75b2e88d1f1d07f0e5eecfc4a",
    "model_viewer_upgrade/zenith.html":
        "0011ed1b3afc1178e9aa9b4134636455cbb2b83377f3151db99e48db530fe925",
    "model_viewer_upgrade/zenith_geometry.py":
        "b2cd705c348e62dba9fdf2d6ad530b017d8a88ddb2cb363f8596728362b1e39d",
    "model_viewer_upgrade/zenith_view.js":
        "191d4031a5de17de8d9fe2e0d052b4dcd9e369ba01fee645ebff4338ff7c8aee",
    "model_viewer_upgrade/zenith_face_style.js":
        "5656008a5212975943b518d5bca9972f0804071cf44b514464e9047077a21102",
    "model_viewer_upgrade/zenith_face_material.py":
        "597938c62e91d6feedebd92d97f9817e32e82d350b0d215f1ec2340fea4aff00",
    "model_viewer_upgrade/zenith_face_material.glsl":
        "1251718292f06b4eb64745a472d90f69f4919028b50b8b49b3ce4f281fafdcb8",
    "model_viewer_upgrade/zenith_optics.js":
        "91f791e6a2b724b8d39d5093f56cd351ae31484c2db71e96e44de4429b9decc5",
    "model_viewer_upgrade/zenith_motion_view.py":
        "87b5c2b35a016b6cbb52dbd2afea6213c30e748bbe9d0d1bf9f98e8cdb152c80",
    "model_viewer_upgrade/zenith_expressions.py":
        "61073b2effb25bdde44f48a0d98e3b666304fc787d479b71903491fa610a7cc6",
    "model_viewer_upgrade/kritika_skin_addon.py":
        "79cbfcea58f188ce292b13c9c1b77544fa5d4c509a73b6d74aa28aaac129d282",
    "zenith/mesh/rig.py":
        "6e0652d0a3a631b76362109b669a61dbac6ee36dbd8bf7c099b10331e89f74a2",
    "zenith/mesh/face.py":
        "c297a58a6efe6a01102883a5f7a281eaad9c7d9eae81430f6b79a3ea046604a0",
}
BROWSER = "0439941c32889526ea77360a5c9bce63ab008bf13244aed5fb0c775d373b7ef4"


def pixels(path):
    require(0 < path.stat().st_size <= 9_000_000, "Unexpected screenshot byte count")
    with Image.open(path) as picture:
        require(picture.format == "PNG" and picture.size == (1920, 1080), "Not a full HD lossless screenshot")
        require(picture.mode in ("RGB", "RGBA"), "Unsupported screenshot color mode")
        return np.asarray(picture.convert("RGB")).copy()


def difference(reference, result):
    delta = np.abs(reference.astype(np.int16) - result.astype(np.int16))
    return {"count": int(np.count_nonzero(np.any(delta != 0, axis=2))),
            "channel_delta": int(delta.max())}


def claim(row, expected):
    require(row["browser"] == "156.0.8078.149" and row["browser_sha256"] == BROWSER
            and row["chromium_sandbox"] is True, "Browser proof is not the reviewed test runtime")
    scope = row["actual_legacy"] is True and row["authored_fixture"] is True and row["actual_game"] is False
    require(scope and row["win11"] is False, "Wrong executable coverage")
    require(row["launch"] == "zenith_legacy_start.py" and row["old_sources"] == OLD_VIEWER,
            "The actual pinned legacy viewer was not loaded")
    require(row["same_shape_at_unapproved_path_refused"] is True and row["document_sources_untouched"] is True
            and row["wrong_clip_refused"] is True, "Incomplete authorization and unchanged-file controls")
    require(row["serving_first_party_sources"] == expected, "Capture used another source bundle")
    topology = row["topology_uv_sha256"]
    require(type(topology) is str and len(topology) == 64, "Unbound old model topology")
    require(topology == row["transported_pose_topology_sha256"], "Old-viewer geometry is not the selected pose")
    require(type(row["pid"]) is int and row["pid"] > 0 and type(row["browser_pid"]) is int
            and row["browser_pid"] > 0 and type(row["http_pid"]) is int and row["http_pid"] > 0,
            "Missing independent process identities")
    require(type(row["start_ns"]) is int and type(row["end_ns"]) is int and row["end_ns"] > row["start_ns"],
            "Invalid capture time range")


def verified_frame(row, files):
    shot = row["portrait"]
    require(files["portrait"].read_bytes() == files["restored"].read_bytes()
            == files["frozen-during-encode"].read_bytes(), "Current style or selected pose drifted")
    main = pixels(files["portrait"])
    main_digest = sha256(main.tobytes()).hexdigest()
    require(shot["image"]["sha256"] == main_digest, "Authored frame bytes do not match the actual PNG")
    require(shot["three_bands_byte_restored"] is True, "Dye changes did not restore exactly")
    mapping = {"main-band-1": "dye1", "main-band-2": "dye2", "main-band-3": "dye3",
               "no-dof": "dof", "no-face": "face", "subsequent-pose": "next_pose"}
    measurements, dye_digests = {}, set()
    for path_name, label in mapping.items():
        data = pixels(files[path_name])
        measured = difference(main, data)
        stated = shot["counts"][label]
        require(measured["count"] >= 100 and all(stated[key] == value for key, value in measured.items()),
                "Missing effect changes without changing the selected pose: " + label)
        if label.startswith("dye"):
            actual = sha256(data.tobytes()).hexdigest()
            require(stated["rgb"] == actual, "Dye-zone pixel claim is not from the raw image")
            dye_digests.add(actual)
        measurements[label] = measured
    require(len(dye_digests) == 3, "Three dye controls were not independent")
    require(sha256(pixels(files["subsequent-pose"]).tobytes()).hexdigest() == shot["new_pose"]["sha256"],
            "Capture did not follow the newly committed pose")
    return {"rgb_sha256": main_digest, "effects": measurements}


def recheck(context):
    require(bool(PINNED), "Missing independently reproduced source bindings")
    source = context.roots["client"]
    for name, expected in PINNED.items():
        require(digest(source / name) == expected, "Unreviewed production source: " + name)
    collected, spans, process, browser, server, times = [], [], set(), set(), set(), []
    for lane in RECEIPTS:
        prefix = ROOT + lane + "/"
        file = context.bound(prefix + "proof.json")
        require(file.stat().st_size < (24 << 10), "Unbounded gallery provenance")
        capture = json.loads(file.read_bytes())
        claim(capture, PINNED)
        process.add(capture["pid"])
        browser.add(capture["browser_pid"])
        server.add(capture["http_pid"])
        spans.append((capture["start_ns"], capture["end_ns"]))
        times.append((capture["end_ns"] - capture["start_ns"]) / 1e9)
        images = {shot: context.bound(prefix + shot + ".png") for shot in SHOTS}
        collected.append(verified_frame(capture, images))
    require(len(process) == len(browser) == len(server) == 3, "Use three independent launch and browser processes")
    require(all(a[1] < b[0] for a, b in zip(spans, spans[1:])), "Capture intervals overlap")
    require(all(row == collected[0] for row in collected), "Raw authored gallery is not reproducible")
    return {"scope": "genuine KritikaModelViewer loopback entry, owner-authorized authored loose fixture",
            "images_per_process": len(SHOTS), "size": [1920, 1080], "measurements": collected[0],
            "seconds": {"raw": times, "median": median(times), "range": [min(times), max(times)]},
            "win11": False, "original_game_renderer": False, "original_expression_catalog_complete": False}


def capture_window(context, outer):
    rows = [context.read(ROOT + lane + "/proof.json") for lane in RECEIPTS]
    require(outer["pid"] == rows[0]["pid"] and outer["start_ns"] <= rows[0]["start_ns"],
            "Gallery process is not in the declared verification window")
    require(rows[-1]["end_ns"] <= outer["end_ns"], "Gallery capture exceeds its verification window")
