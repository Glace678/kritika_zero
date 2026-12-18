"""【模块职责】独立冷算 EO-06：正式客户端编码器与 GLSL 软件顶点读回的角误差。
【上游入口与下游输出】读取冻结的三组输入、SNORM16 和读回，不执行回执或编译器。
【线程模型与不变量】顺序只读；九个私有证物固定摘要，解析等面积分布与量化独立对比。
【安全修改指南（供人类与轻量 AI 阅读）】新采集须重新审核原始证物与源码，只能证明此算法。
"""
import argparse
from hashlib import sha256
import json
from pathlib import Path
import re

from zenith_cold_inputs import digest, require


ROOT = "geometry/oct16/"
SHA = "319631c861bc4cd10b6ec4533342a865d47378a5"
ENCODER = "zenith/mesh/oct.py"
VIEW = "model_viewer_upgrade/zenith_view.js"
SOURCES = {
    ENCODER: "23d670b692a0f92d65fbf78a2dbc6685605ba053fd4e939a16a3c3dd995a30f7",
    VIEW: "0bd26f8d5a5375f48f5d9c0693ace469f6d79ceaaf86829299c5ae0caaed7848",
}
SHADER = "81b57f5d1a22b2cac7b5a4127a32f44b93939b4234f85e6dcb2c7c3cfd326e42"
RENDERER = "llvmpipe (LLVM 19.1.7, 256 bits)"
RUNS = (34855, 68412, 99727)
PINNED = {
    "check.py": "2f8235076b57e456d5580b2f998bf5c5c083a2a1c1157a72fa91ce515454249a",
    "client-sha.txt": "4b489a7fac20d5bcc8fff49394d6c89235f2624c442d80d1dbfe559be66d908e",
    "sources.sha256": "43ab981ae6e27c0e7fd61e1bd519fe5e7757576992261fd0071577a90c69f27b",
    "34855/arrays.npz": "34a35518b5e0f55cabead0c4090aad9fcd1ce16c0b3bc8cec8ff466a42596e03",
    "68412/arrays.npz": "caf44f145535a30d53e25b912cb7782351f5f2daf622b7078dc353eb991b6764",
    "99727/arrays.npz": "1d1c517b153f72ab3e155b808c99e85f4df346068bd2d0eed030043cfa7964ae",
    "34855/result.json": "627981be84678a87decd4acf64cf176ef83460ff4c600abac9c094fdb85277ce",
    "68412/result.json": "77e6b7da7f2b70d7f0dcc38a637f3042d8757ebc9454c2eed3bb3f843a086eb5",
    "99727/result.json": "5fec934d65f72e159dcc373dfb27b428e3265dcd790b387202012d467b4f0d46",
}
EVIDENCE = tuple(ROOT + name for name in PINNED)


def check_sources(client, files):
    require(files["client-sha.txt"].read_text().strip() == SHA, "wrong captured client commit")
    for name, expected in SOURCES.items():
        require(digest(client / name) == expected, "Oct16 client source changed")
    js = (client / VIEW).read_text()
    snippets = re.findall(r"vec3 octDirection\(vec2 code\) \{[^}]+\}", js)
    require(len(snippets) == 1 and sha256(snippets[0].encode()).hexdigest() == SHADER, "Oct16 shader changed")
    require("octDirection(outlineCode)" in js, "Oct16 shader is not wired")
    require("new Int16Array(mesh.oct), 2, gl.SHORT, true" in js, "Oct16 vertex format changed")


def angles(np, expected, decoded):
    require(np.isfinite(decoded).all(), "nonfinite shader output")
    lengths = np.linalg.norm(decoded, axis=1)
    require(np.max(np.abs(lengths - 1)) < 2e-6, "non-unit shader output")
    cross = np.linalg.norm(np.cross(expected, decoded), axis=1)
    dot = np.einsum("ij,ij->i", expected, decoded)
    return np.rad2deg(np.arctan2(cross, dot))


def reference(np, seed):
    n = 100000
    row = np.arange(n)
    height = (n - 2 * row - 1) / n
    phase = np.random.default_rng(seed).uniform()
    azimuth = np.remainder(row * ((np.sqrt(5) - 1) / 2) + phase, 1) * (2 * np.pi)
    radius = np.sqrt(1 - height**2)
    sphere = np.stack((radius * np.cos(azimuth), radius * np.sin(azimuth), height), axis=1)
    phi = np.arange(32) * (2 * np.pi / 32)
    axes = np.concatenate((np.eye(3), -np.eye(3)))
    edge = []
    for height_offset in (0, 1e-7, -1e-7):
        edge.extend((np.cos(angle), np.sin(angle), height_offset) for angle in phi)
    return np.concatenate((sphere, axes, edge))


def codes(np, directions):
    x, y, z = directions.T / np.abs(directions).sum(axis=1)
    fold = z < 0
    first = np.where(fold, (1 - np.abs(y)) * np.where(x < 0, -1, 1), x)
    second = np.where(fold, (1 - np.abs(x)) * np.where(y < 0, -1, 1), y)
    return np.rint(np.stack((first, second), axis=1) * 32767).astype("<i2")


def read_run(np, files, seed):
    process = json.loads(files[f"{seed}/result.json"].read_bytes())
    require(process["seed"] == seed and type(process["pid"]) is int and process["pid"] > 0, "wrong process")
    require(process["renderer"] == RENDERER and process["productionShaderSha256"] == SHADER, "wrong shader run")
    with np.load(files[f"{seed}/arrays.npz"], allow_pickle=False) as arrays:
        expected = reference(np, seed)
        inputs = arrays["directions"]
        require(inputs.dtype == np.dtype("<f8") and inputs.shape == (100102, 3), "wrong direction domain")
        require(np.max(np.abs(inputs - expected)) < 1e-12, "wrong analytic directions")
        pairs = arrays["pairs"]
        require(pairs.dtype == np.dtype("<i2") and np.array_equal(pairs, codes(np, expected)), "wrong encoder")
        coarse = np.rint(np.rint(pairs.astype(float) * (127 / 32767)) * (32767 / 127)).astype("<i2")
        require(np.array_equal(coarse, arrays["coarse"]), "wrong negative code")
        decoded, negative = arrays["decoded"], arrays["negative"]
        for array in (decoded, negative):
            require(array.dtype == np.dtype("<f4") and array.shape == inputs.shape, "wrong shader readback shape")
        require(sha256(decoded.tobytes()).hexdigest() == process["digest"], "wrong vertex readback")
    err = angles(np, expected, decoded)
    bad = float(angles(np, expected, negative).max())
    worst = float(err.max())
    require(worst < 0.045 < bad, "Oct16 threshold or negative control failed")
    lower = expected[:100000, 2] < 0
    return process["pid"], {
        "equal_area": 100000, "boundary": 102, "lower": int(lower.sum()),
        "max_degrees": worst, "boundary_max_degrees": float(err[100000:].max()),
        "lower_max_degrees": float(err[:100000][lower].max()), "negative_max_degrees": bad,
    }


def verify(client, files):
    try:
        import numpy as np
    except ImportError as error:
        raise ValueError("EO-06 requires NumPy") from error
    require(set(files) == set(PINNED), "incomplete Oct16 witness")
    for name, expected in PINNED.items():
        path = files[name]
        require(path.is_file() and path.stat().st_size <= 8 << 20, "invalid Oct16 evidence file")
        require(digest(path) == expected, "wrong Oct16 evidence: " + name)
    check_sources(client, files)
    results = [read_run(np, files, seed) for seed in RUNS]
    require(len({pid for pid, _ in results}) == 3, "no independent Oct16 processes")
    return {
        "software_renderer": RENDERER, "frozen_client_sha": SHA, "shader_sha256": SHADER,
        "runs": [row for _, row in results],
    }


def recheck(context):
    files = {name: context.bound(ROOT + name) for name in PINNED}
    result = verify(context.roots["client"], files)
    for name, path in files.items():
        require(context.bound(ROOT + name) == path, "changed during Oct16 proof")
    return result


def main():
    cli = argparse.ArgumentParser(description="Recompute sealed EO-06 Oct16 software vertex evidence")
    cli.add_argument("client", type=Path)
    cli.add_argument("witness", type=Path)
    args = cli.parse_args()
    files = {name: args.witness / name for name in PINNED}
    print(json.dumps(verify(args.client, files), sort_keys=True))


if __name__ == "__main__":
    main()
