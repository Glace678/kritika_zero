"""【模块职责】把先前已完成的回读回执与明确许可的独立证明打入私有恢复包。
【上游入口与下游输出】备份程序传工作根与临时归档目录；只读取有效回执和 evidence/ 白名单。
【线程模型与不变量】在同一备份锁内运行；新包不能包含它自己的最终回读回执，下一包才会记入。
【安全修改指南】不递归搜索、不接受通配符、不收录原始游戏资源、账号、日志、网址或工具链。
"""

import hashlib
import io
import json
from pathlib import Path
import re
import sqlite3
import struct
import tarfile
import zipfile

RECEIPT_FIELDS = ("archive", "bytes", "heads", "manifest", "sha256", "manifest_sha256", "verified_utc")
ALLOWED = (
    "data-only-install.json",
    "checkpoint-git-restore.json",
    "guild-equipment-parity.json",
    "settlement-loot-parity.json",
    "native-action-fidelity.json",
    "script-entry-compat.json",
    "quest-xml-graph.json",
    "quest-item-registry.json",
    "pet-original-observation.json",
    "pet-native-clock-proof.json",
    "quest-history-copy-proof.json",
    "voice-viseme-reference.json",
    "endgame-domain-parity.json",
    "garden-display-owner.json",
    "replay-archive-proof.json",
    "build-guide-stock-proof.json",
    "camera-gallery-proof.json",
    "stage-atlas-proof.json",
    "stage-atlas-workshop.png",
    "stage-stream-proof.json",
    "shore-world-proof.json",
    "shore-world-workshop.png",
    "p18-owned-shore-libraries.zip",
    "economy-stock-proof.json",
    "economy-stock-workshop.png",
    "timebox-pose-proof.json",
    "timebox-workshop.png",
    "p18-synthetic-600.dlr",
    "p18-owned-timebox-libraries.zip",
    "prop-section-proof.json",
    "prop-section-workshop.png",
    "perf-hud-proof.json",
    "perf-hud-workshop.png",
    "p18-owned-perf-libraries.zip",
    "job-arena-proof.json",
    "p18-owned-job-libraries.zip",
    "accessibility-display-proof.json",
    "accessibility-static-plates.png",
    "accessibility-workshop.png",
    "room-and-save-vault-proof.json",
    "room-invite-card.png",
    "motion-room-proof.json",
    "motion-workshop.png",
    "p18-owned-motion-libraries.zip",
    "acoustic-room-proof.json",
    "p18-acoustic-listening.wav",
    "p18-owned-acoustic-libraries.zip",
    "p18-build-guide.sqlite.zst",
    "p18-observed-dojo.kd2",
    "p18-four-track-fixture.kd2",
    "p18-dojo-4k.mp4",
    "replay-ob-workshop.png",
    "voice-viseme-workshop.png",
    "npc-stock-codex.json",
    "dojo-sparring-owner.json",
    "dojo-sparring-browser.json",
    "dojo-sparring-browser.png",
    "p18-npc-stock.sqlite.zst",
    "device-tier-policy.json",
    "p18-quest-graph.sqlite",
    "touch-practice-android.json",
    "touch-practice-apple.json",
    "touch-practice-browser.json",
    "p18-touch-practice-debug.apk",
    "touch-runtime-v2-android.json",
    "touch-runtime-v2-apple.json",
    "touch-runtime-v2-browser.json",
    "p18-touch-runtime-v2.apk",
    "locales.json",
    "returnee-projection.json",
    "shader-cross-build.json",
    "froxel-vulkan-witness.json",
    "froxel-vulkan-frame.png",
    "radiance-vulkan-witness.json",
    "radiance-vulkan-frame.png",
    "sixway-flow-witness.json",
    "sixway-vulkan-frame.png",
    "sixway-workshop-browser.png",
    "p18-sixway-workshop.sw6",
    "stock-index.json",
    "workshop-ast.json",
    "workshop-browser.json",
    "workshop-baseline.json",
    "wave1-lint-server.json",
    "wave1-lint-client.json",
    "workshop-map-changed.png",
    "workshop-map-initial.png",
    "workshop-view-changed.png",
    "workshop-view-initial.png",
)
IMAGE_LIMIT = 2 * 1024 * 1024


def receipt_line(data):
    clean = {key: data[key] for key in RECEIPT_FIELDS}
    slot = re.fullmatch(r"p18_ckpt_(\d{8}_\d{4})\.tar\.zst", clean["archive"])
    if not slot or clean["manifest"] != "p18_manifest_" + slot[1] + ".json":
        raise ValueError("unexpected prior checkpoint name")
    if clean["bytes"] <= 0 or sorted(clean["heads"]) != ["client", "server"]:
        raise ValueError("incomplete previous checkpoint")
    hashes = (clean["sha256"], clean["manifest_sha256"])
    if not all(re.fullmatch("[a-f0-9]{64}", value) for value in hashes):
        raise ValueError("invalid prior checkpoint digest")
    if not all(re.fullmatch("[a-f0-9]{40}", value) for value in clean["heads"].values()):
        raise ValueError("invalid prior feature-branch head")
    if not re.fullmatch(r"\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:\.\d{1,6})?\+00:00", clean["verified_utc"]):
        raise ValueError("invalid prior verification time")
    return json.dumps(clean, sort_keys=True, separators=(",", ":"))


def history(root, temp):
    source = root / "checkpoints" / "receipts.jsonl"
    if not source.exists():
        return
    if source.is_symlink() or not source.is_file() or source.stat().st_size > IMAGE_LIMIT:
        raise ValueError("unexpected receipt log")
    prior = {}
    for line in source.read_text(encoding="utf-8").splitlines():
        item = json.loads(line)
        normalized = receipt_line(item)
        key = item["archive"]
        if key in prior and prior[key] != normalized:
            raise ValueError("conflicting receipts for one archive")
        prior[key] = normalized
    if prior:
        rows = [prior[key] for key in sorted(prior)]
        (temp / "P18_BACKUP_HISTORY.jsonl").write_text("\n".join(rows) + "\n", encoding="utf-8")


def pack_item(output, name, data):
    entry = tarfile.TarInfo(name)
    entry.mode = 0o600
    entry.size = len(data)
    output.addfile(entry, io.BytesIO(data))


PRACTICE_BUILDS = {
    "p18-touch-practice-debug.apk": ("touch-practice-android.json", ()),
    "p18-touch-runtime-v2.apk": ("touch-runtime-v2-android.json", ("host.js", "tier-data.js")),
}


def checked_practice_apk(folder, name, data):
    report_name, extension = PRACTICE_BUILDS[name]
    report = json.loads(evidence_bytes(folder, report_name))
    actual = hashlib.sha256(data).hexdigest()
    if actual != report["sha256"] or len(data) != report["bytes"]:
        raise ValueError("private practice APK differs from the recorded verified build")
    names = {"AndroidManifest.xml", "classes.dex", "META-INF/MANIFEST.MF",
             "META-INF/P18PRACT.SF", "META-INF/P18PRACT.RSA"}
    names.update("assets/touch_practice/" + n for n in
                 ("index.html", "style.css", "layout.js", "gestures.js", "paint.js", "practice.js") + extension)
    with zipfile.ZipFile(io.BytesIO(data)) as apk:
        if len(apk.namelist()) != len(names) or set(apk.namelist()) != names:
            raise ValueError("practice APK has unapproved members")


def checked_quest_graph(folder, data):
    report = json.loads(evidence_bytes(folder, "quest-xml-graph.json"))
    expected = report["derived_recovery"]["new_index_exact_sha256"]
    if hashlib.sha256(data).hexdigest() != expected:
        raise ValueError("private generated quest graph differs from verified recovery")
    db = sqlite3.connect(":memory:")
    try:
        db.deserialize(data)
        db.execute("PRAGMA query_only=ON")
        db.execute("PRAGMA trusted_schema=OFF")
        if db.execute("PRAGMA application_id").fetchone()[0] != 0x50313851:
            raise ValueError("not a generated loose XML quest index")
        names = {r[0] for r in db.execute("SELECT name FROM sqlite_schema WHERE type='table'")}
        if names != {"meta", "source_file", "quest", "requirement", "item_need"}:
            raise ValueError("unapproved tables in private derived index")
        if db.execute("PRAGMA user_version").fetchone()[0] != 1:
            raise ValueError("unrecognized generated quest projection version")
    finally:
        db.close()


def checked_npc_codex(folder, packed):
    import zstandard
    report = json.loads(evidence_bytes(folder, "npc-stock-codex.json"))["index"]
    size = report["index_bytes"]
    if not 0 < size <= 16 * 1024**2 or zstandard.frame_content_size(packed) != size:
        raise ValueError("unexpected NPC projection frame size")
    data = zstandard.ZstdDecompressor().decompress(packed, max_output_size=size, allow_extra_data=False)
    if len(data) != size or hashlib.sha256(data).hexdigest() != report["index_sha256"]:
        raise ValueError("NPC projection differs from its verified private digest")
    tables = {"meta", "registry", "signal", "source", "npc", "band", "choice", "type_count"}
    db = sqlite3.connect(":memory:")
    try:
        db.deserialize(data)
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("PRAGMA query_only=ON")
        names = {r[0] for r in db.execute("SELECT name FROM sqlite_schema WHERE type='table'")}
        if names != tables or db.execute("PRAGMA application_id").fetchone()[0] != 0x5031384e:
            raise ValueError("not the allowed non-player neutral NPC index")
        if db.execute("PRAGMA user_version").fetchone()[0] != 1:
            raise ValueError("unrecognized NPC projection schema")
    finally:
        db.close()


def checked_sixway(folder, data):
    import struct
    witness = json.loads(evidence_bytes(folder, "sixway-flow-witness.json"))
    if len(data) < 12 or data[:8] != b"P18SWAY1":
        raise ValueError("unexpected six-way workshop header")
    w, h = struct.unpack("<HH", data[8:12])
    if not 1 <= w <= 128 or not 1 <= h <= 128 or len(data) != 12 + 9 * w * h:
        raise ValueError("unexpected six-way workshop dimensions")
    if hashlib.sha256(data).hexdigest() != witness["workshop_atlas_sha256"]:
        raise ValueError("six-way workshop atlas differs from measured output")


def checked_acoustic_wav(folder, data):
    import wave
    report = json.loads(evidence_bytes(folder, "acoustic-room-proof.json"))["native"]["media"]
    if report["source"] != "self_authored_tones" or hashlib.sha256(data).hexdigest() != report["wav_sha256"]:
        raise ValueError("not the measured self-authored acoustic lab waveform")
    with wave.open(io.BytesIO(data), "rb") as sound:
        if sound.getparams()[:4] != (2, 2, 48000, 168000):
            raise ValueError("unapproved sample geometry in acoustic evidence")


def checked_engine_zip(folder, data, kind="job"):
    base = "job-arena-proof.json"
    build_key = "native_release_build"
    names = {"libp18_fiber_arena.so": b"\x7fELF", "p18_fiber_arena_i686.dll": b"MZ",
             "p18_fiber_arena_x64.dll": b"MZ"}
    if kind == "perf":
        base = "perf-hud-proof.json"
        build_key = "release_build"
        names = {"libp18_telemetry_input.so": b"\x7fELF", "p18_telemetry_i686.dll": b"MZ",
                 "p18_telemetry_x64.dll": b"MZ"}
    if kind == "shore":
        base = "shore-world-proof.json"
        build_key = "release_build"
        names = {"libp18_shore_world.so": b"\x7fELF", "p18_shore_i686.dll": b"MZ",
                 "p18_shore_x64.dll": b"MZ"}
    if kind == "timebox":
        base = "timebox-pose-proof.json"
        build_key = "release_build"
        names = {"libp18_pose_timebox.so": b"\x7fELF", "p18_pose_timebox_i686.dll": b"MZ",
                 "p18_pose_timebox_x64.dll": b"MZ"}
    report = json.loads(evidence_bytes(folder, base))
    if hashlib.sha256(data).hexdigest() != report["private_package"]["sha256"]:
        raise ValueError("owned native package differs from measured build")
    with zipfile.ZipFile(io.BytesIO(data)) as z:
        if sorted(z.namelist()) != sorted(names):
            raise ValueError("unexpected owned native library members")
        for name, signature in names.items():
            target = report[build_key][name]
            if not 0 < z.getinfo(name).file_size == target["bytes"] < IMAGE_LIMIT:
                raise ValueError("unexpected owned native library size")
            b = z.read(name)
            if not b.startswith(signature) or hashlib.sha256(b).hexdigest() != target["sha256"]:
                raise ValueError("owned library differs from measured product")


def checked_acoustic_zip(folder, data):
    report = json.loads(evidence_bytes(folder, "acoustic-room-proof.json"))
    if hashlib.sha256(data).hexdigest() != report["private_package"]["sha256"]:
        raise ValueError("private acoustic library bundle differs from measured build")
    expected = {"elf": "libzenith_audio_mixer.so", "pe32": "zenith_audio_mixer_x86.dll",
                "pe64": "zenith_audio_mixer.dll"}
    with zipfile.ZipFile(io.BytesIO(data)) as source:
        if sorted(source.namelist()) != sorted(expected.values()):
            raise ValueError("unexpected member in the independent acoustic build")
        for key, name in expected.items():
            target = report["native_build"][key]
            if not 0 < source.getinfo(name).file_size == target["bytes"] < IMAGE_LIMIT:
                raise ValueError("unapproved acoustic binary size")
            content = source.read(name)
            if hashlib.sha256(content).hexdigest() != target["sha256"]:
                raise ValueError("acoustic binary differs from verified compiled output")
            if key == "elf" and content[:4] != b"\x7fELF":
                raise ValueError("unexpected ELF identifier")
            if key != "elf" and content[:2] != b"MZ":
                raise ValueError("unexpected PE identifier")


def checked_motion_zip(folder, data):
    report = json.loads(evidence_bytes(folder, "motion-room-proof.json"))
    package = report["private_package"]
    if len(data) != package["bytes"] or hashlib.sha256(data).hexdigest() != package["sha256"]:
        raise ValueError("private motion bundle differs from measured build")
    expected = {"libzenith_motion_match.so": b"\x7fELF", "motion_i686.dll": b"MZ", "motion_x86_64.dll": b"MZ"}
    with zipfile.ZipFile(io.BytesIO(data)) as source:
        if sorted(source.namelist()) != sorted(expected):
            raise ValueError("unexpected files in independent motion module")
        for name, prefix in expected.items():
            target = report["native_build"][name]
            if not 0 < source.getinfo(name).file_size == target["bytes"] < IMAGE_LIMIT:
                raise ValueError("motion library size mismatch")
            item = source.read(name)
            if not item.startswith(prefix) or hashlib.sha256(item).hexdigest() != target["sha256"]:
                raise ValueError("motion library is not the verified architecture output")


def checked_build_guide(folder, packed):
    import zstandard
    report = json.loads(evidence_bytes(folder, "build-guide-stock-proof.json"))["derived"]
    n = report["index_bytes"]
    if not 0 < n <= 8 * 1024**2 or zstandard.frame_content_size(packed) != n:
        raise ValueError("unexpected guide catalog size")
    data = zstandard.ZstdDecompressor().decompress(packed, max_output_size=n, allow_extra_data=False)
    if len(data) != n or hashlib.sha256(data).hexdigest() != report["index_sha256"]:
        raise ValueError("guide catalog differs from measured native projection")
    names = {
        "meta", "registry", "anchor", "source", "native_class", "class_link", "skill", "usable",
        "prerequisite", "item", "native_set", "set_member", "set_threshold", "imprint", "sp",
        "attachment", "support", "preset",
    }
    db = sqlite3.connect(":memory:")
    try:
        db.deserialize(data)
        db.execute("PRAGMA trusted_schema=OFF")
        db.execute("PRAGMA query_only=ON")
        physical = {x[0] for x in db.execute("SELECT name FROM sqlite_schema WHERE type='table'")}
        if physical != names or db.execute("PRAGMA application_id").fetchone()[0] != 0x50313842:
            raise ValueError("not the approved nonplayer guide catalog")
        if db.execute("PRAGMA user_version").fetchone()[0] != 1:
            raise ValueError("unrecognized guide catalog schema")
    finally:
        db.close()


REPLAY_FIELDS = {
    "p18-observed-dojo.kd2": ("actual_dojo_owner", 1),
    "p18-four-track-fixture.kd2": ("controlled_four_track", 0),
    "p18-dojo-4k.mp4": ("export", None),
}


def checked_replay_media(folder, name, data):
    tag, source = REPLAY_FIELDS[name]
    report = json.loads(evidence_bytes(folder, "replay-archive-proof.json"))[tag]
    if hashlib.sha256(data).hexdigest() != report["sha256"] or len(data) != report["bytes"]:
        raise ValueError("private replay media differs from its measured offline source")
    if source is None:
        if data[4:8] != b"ftyp" or report["source"] != "observed_dojo":
            raise ValueError("not the measured dojo movie container")
        return
    if data[:8] != b"KD2P18\x01\n" or data[8] != source:
        raise ValueError("unexpected anonymous replay source type")


def evidence_bytes(folder, name):
    source = folder / name
    if source.is_symlink() or not source.is_file() or source.stat().st_size > IMAGE_LIMIT:
        raise ValueError("unexpected evidence member: " + name)
    data = source.read_bytes()
    if name == "p18-acoustic-listening.wav":
        checked_acoustic_wav(folder, data)
        return data
    if name == "p18-synthetic-600.dlr":
        report = json.loads(evidence_bytes(folder, "timebox-pose-proof.json"))["owner"]
        if len(data) != report["dlr_bytes"] or hashlib.sha256(data).hexdigest() != report["dlr_sha256"]:
            raise ValueError("unrecognized offline two-seat evidence")
        if len(data)<32 or data[:4]!=b"DLR1" or struct.unpack_from("<III",data,4)!=(len(data),720,600):
            raise ValueError("not the 600-frame anonymous synthetic practice recording")
        return data
    if name == "p18-owned-shore-libraries.zip":
        checked_engine_zip(folder,data,"shore")
        return data
    if name == "p18-owned-timebox-libraries.zip":
        checked_engine_zip(folder,data,"timebox")
        return data
    if name == "p18-owned-perf-libraries.zip":
        checked_engine_zip(folder, data, "perf")
        return data
    if name == "p18-owned-job-libraries.zip":
        checked_engine_zip(folder, data)
        return data
    if name == "p18-owned-motion-libraries.zip":
        checked_motion_zip(folder, data)
        return data
    if name == "p18-owned-acoustic-libraries.zip":
        checked_acoustic_zip(folder, data)
        return data
    if name == "p18-build-guide.sqlite.zst":
        checked_build_guide(folder, data)
        return data
    if name in REPLAY_FIELDS:
        checked_replay_media(folder, name, data)
        return data
    if name == "p18-sixway-workshop.sw6":
        checked_sixway(folder, data)
        return data
    if name in PRACTICE_BUILDS:
        checked_practice_apk(folder, name, data)
        return data
    if name == "p18-npc-stock.sqlite.zst":
        checked_npc_codex(folder, data)
        return data
    if name == "p18-quest-graph.sqlite":
        checked_quest_graph(folder, data)
        return data
    if source.suffix == ".png":
        if not data.startswith(b"\x89PNG\r\n\x1a\n"):
            raise ValueError("invalid evidence image: " + name)
        return data
    json.loads(data)
    return data


def stage(root, temp):
    history(root, temp)
    folder = root / "evidence"
    if not folder.exists():
        return
    if folder.is_symlink() or not folder.is_dir():
        raise ValueError("expected a regular evidence directory")
    names = [name for name in ALLOWED if (folder / name).exists()]
    if not names:
        return
    manifest = {}
    with tarfile.open(temp / "P18_EVIDENCE.tar", "x") as output:
        for name in names:
            data = evidence_bytes(folder, name)
            pack_item(output, name, data)
            manifest[name] = {"bytes": len(data), "sha256": hashlib.sha256(data).hexdigest()}
        pack_item(output, "SHA256.json", json.dumps(manifest, sort_keys=True).encode("ascii"))
