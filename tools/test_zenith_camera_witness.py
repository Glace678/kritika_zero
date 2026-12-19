"""【模块职责】测试真实相机轨迹的独立复算器，注入单轴或身份反例验证会被拒绝。
【上游入口与下游输出】仅复制已记录证物和改本机测试副本，绝不执行库文件。
【线程模型与不变量】每个对照独立目录并重新散列，不把文件破坏检测当数学复算通过。
【安全修改指南】仍需保留正例、单轴错误、跨独立进程交换和旧挑战反例。
"""

import argparse
from hashlib import file_digest
import json
from pathlib import Path
import shutil
from struct import pack_into, unpack_from
import tempfile

from zenith_camera_witness_verify import FPS, HEADER, SAMPLE, verify


def hash_file(path):
    with path.open("rb") as handle:
        return file_digest(handle, "sha256").hexdigest()


def replace_digest(root, slot):
    path = root / "runs.json"
    manifest = json.loads(path.read_text(encoding="utf-8"))
    trace = root / f"run-{slot}.bin"
    manifest["runs"][slot]["sha256"] = hash_file(trace)
    manifest["runs"][slot]["size"] = trace.stat().st_size
    path.write_text(json.dumps(manifest), encoding="utf-8")


def copy_run(source, temporary, name):
    folder = temporary / name
    shutil.copytree(source, folder)
    return folder


def reject(source, root, nonce, reason):
    try:
        verify(source, root, nonce)
    except ValueError as error:
        assert reason in str(error), error
        return
    raise AssertionError("Unexpected accepted camera witness")



def replace_peaks_with_frame_ends(root, fps):
    trace = root / "run-0.bin"
    payload = bytearray(trace.read_bytes())
    for index in range(HEADER.size, len(payload), SAMPLE.size):
        row = SAMPLE.unpack_from(payload, index)
        if row[1] == fps:
            SAMPLE.pack_into(payload, index, *row[:12], *row[4:8])
    trace.write_bytes(payload)
    replace_digest(root, 0)

def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for key in ("source", "evidence", "work"):
        parser.add_argument(f"--{key}", required=True, type=Path)
    parser.add_argument("--expected-challenge", required=True)
    args = parser.parse_args()
    source, root = args.source.resolve(), args.evidence.resolve()
    challenge = args.expected_challenge
    result = verify(source, root, challenge)
    assert result["processes"] == 3
    assert set(result["rates"]) == {str(fps) for fps in FPS}
    with tempfile.TemporaryDirectory(dir=args.work) as temporary:
        directory = Path(temporary).resolve()
        broken = copy_run(root, directory, "wrong-fov")
        blob = broken / "run-0.bin"
        payload = bytearray(blob.read_bytes())
        offset = HEADER.size + 8 + 11 * 8
        value, = unpack_from("<d", payload, offset)
        pack_into("<d", payload, offset, value + .001)
        blob.write_bytes(payload)
        replace_digest(broken, 0)
        reject(source, broken, challenge, "fov_rad true_peak drift")
        swapped = copy_run(root, directory, "swapped-slot")
        shutil.copyfile(swapped / "run-1.bin", swapped / "run-0.bin")
        replace_digest(swapped, 0)
        reject(source, swapped, challenge, "wrong capture identity")
        for fps in FPS:
            last_only = copy_run(root, directory, f"endpoints-{fps}")
            replace_peaks_with_frame_ends(last_only, fps)
            reject(source, last_only, challenge, "true_peak drift")
            shutil.rmtree(last_only)
    stale = f"{int(challenge, 16) ^ 1:064x}"
    reject(source, root, stale, "old challenge")
    print("PASS true witness, rehashed FOV error, swapped rehashed PID/slot lane, stale challenge")


if __name__ == "__main__":
    main()
