"""【模块职责】独立重算 EO-11 全部三阶实球谐及生产耳侧系数。
【上游入口与下游输出】冷矩阵只读固定见证与当前客户端源码，返回积分和负控。
【线程模型与不变量】无外部命令；固定三轮、4096 球面点及六轴，所有输入有界。
【安全修改指南（供人类与轻量 AI 阅读）】未覆盖 FMOD、商业声轨或耳机定位，不扩大判定。
"""
import argparse
import json
from math import factorial, pi, sqrt
from pathlib import Path

from zenith_cold_inputs import digest, require


ROOT = "audio/basis/"
RUNS = (1, 2, 3)
SOURCES = {
    "tools/zenith_audio_native.py": "ab904c217080c4e741dbedc7fbbab79dc761930fd636c833bc4b2940b1c1f9fc",
    "tools/zenith_audio.py": "1cd9c16507f5c4bf943bcf0dc720d0f149afc182dbc42928359d48c9b137cb90",
    "zenith/audio/spatial.hpp": "0deeedfa2d9281f2a988f5f175612e1fa92bb22c397f9acf40559cb4395bf913",
    "zenith/audio/bus.hpp": "0d75b33a3c5bc01e260274dbc258a24a212677a45c1faad1b0a8208da38fdeb2",
    "zenith/audio/delay.hpp": "b58456cb837af250ea9414bdec41e88ed8b47cb93c803a1f582bec55c54c3c97",
    "zenith/audio/lagrange.hpp": "d46e0cf3c440e7c7c569007796e195fb1a601c4dca6d8ee9a547aeea6804a6ce",
    "zenith/audio/callback.cpp": "5be1e27160ea28892fbea25431517c8e17449057fce4ad36382a4ea9dac1949c",
    "tools/zenith_audio_basis.cpp": "f2ee56afe866e804d0b673d437e19da05a2ff5589e1ba8dad50a9b39675f7ae7",
    "tools/zenith_audio_basis.py": "9c25c8e8aad46ad0f76c151df3f9c044a9b1b2962648bcf7c342e859b8c05856",
}
PINNED = {
    "client-sha.txt": "274a0e13f932cbac032733ae5a60ae5b156e30453a31b45932aa9d36234dae5a",
    "run-1/basis.npz": "3f07ba60b07e31e8cfee369e3ee824b6d4cd602248c7772d9cc3868500533e6b",
    "run-2/basis.npz": "3f07ba60b07e31e8cfee369e3ee824b6d4cd602248c7772d9cc3868500533e6b",
    "run-3/basis.npz": "3f07ba60b07e31e8cfee369e3ee824b6d4cd602248c7772d9cc3868500533e6b",
    "run-1/receipt.json": "3760e031a002e073ed528b0d70643874c089c71a471d550b4f496d164857adb3",
    "run-2/receipt.json": "919a413171163d0d50ab3de399499c822158a7b52b611d47f0d532a8804f7c55",
    "run-3/receipt.json": "04028edeb1e3794e072fa1f49c463d7e4821cacbc683b297acd3cd233bdddf2e",
}
PROBE = "3280302310a13ca655072b8c6ac110de8e74d081b097db84afc7b8e15a52348e"
FROZEN = "ccc9b39caad74649f8c47bb63864c1aa18f4915c"
EVIDENCE = tuple(ROOT + name for name in PINNED)


def grid(np):
    index = np.arange(4096)
    height = (4095 - 2 * index) / 4096
    phase = index * (pi * (3 - sqrt(5)))
    radius = np.sqrt(1 - height**2)
    inner = np.stack([radius * np.cos(phase), radius * np.sin(phase), height], axis=1)
    return np.concatenate([inner, np.eye(3), -np.eye(3)])


def harmonics(np, directions):
    columns = []
    height = directions[:, 2]
    angle = np.arctan2(directions[:, 1], directions[:, 0])
    for degree in range(4):
        polynomial = np.polynomial.Legendre.basis(degree)
        for member in range(-degree, degree + 1):
            order = abs(member)
            scale = (2 * degree + 1) / (4 * pi)
            scale *= factorial(degree - order) / factorial(degree + order)
            associated = polynomial.deriv(order)(height) * (1 - height**2) ** (order / 2)
            if member < 0:
                associated *= sqrt(2) * np.sin(order * angle)
            if member > 0:
                associated *= sqrt(2) * np.cos(order * angle)
            columns.append(sqrt(scale) * associated)
    return np.stack(columns, axis=1)


def gram(np, basis):
    product = np.einsum("ia,ib->ab", basis[:4096], basis[:4096]) * (4 * pi / 4096)
    diagonal = np.diag(product)
    off = product - np.diag(diagonal)
    return float(np.max(np.abs(diagonal - 1))), float(np.max(np.abs(off)))


def ear(np, directions, sign):
    front, left, up = directions.T
    side = sign * left
    head = .0875 / (4 * (.0875 + 343 / (2 * pi * 3000))) * (1 - side)
    ridge = .10 * (1 + .65 * up - .30 * front + .07 * side)
    cavity = .065 * (1 - .50 * front - .40 * up - .25 * side)
    a, b, c = head, ridge, cavity
    p, q, r = 1 - a, 1 - b, 1 - c
    direct = p * q * r
    early = a * q * r + p * b * r + p * q * c
    late = a * b * r + a * q * c + p * b * c
    tail = a * b * c
    return np.stack([direct, early, late, tail], axis=1)


def controls(np, basis, measured, points):
    truncated = basis.copy()
    truncated[:, 9:] = 0
    cutoff, _ = gram(np, truncated)
    require(cutoff == 1, "missing early truncation negative control")
    side = points[:, 1]
    left_pan = np.cos((1 - side) * pi / 4)
    right_pan = np.cos((1 + side) * pi / 4)
    pans = np.stack((left_pan, right_pan), axis=1)
    taps = measured[:, [16, 20]]
    gain_error = float(np.max(np.abs(taps - pans)))
    require(gain_error > .05, "stereo cosine control not distinguishable")
    return cutoff, gain_error


def ear_and_delay(np, points, observed):
    reference_delay = (.0875 * 48000 / 343) * (np.arcsin(points[:, 1]) + points[:, 1])
    delay = float(np.max(np.abs(observed[:, 24] - reference_delay)))
    left = float(np.max(np.abs(observed[:, 16:20] - ear(np, points, 1))))
    right = float(np.max(np.abs(observed[:, 20:24] - ear(np, points, -1))))
    require(left < 1e-12 and right < 1e-12 and delay < 1e-10, "direction response mismatch")
    return left, right, delay


def read_run(np, files, number):
    receipt = json.loads(files[f"run-{number}/receipt.json"].read_bytes())
    require(type(receipt["process"]) is int and receipt["process"] > 0, "missing audio process")
    require(receipt["probe_sha256"] == PROBE, "wrong native probe")
    raw = files[f"run-{number}/basis.npz"]
    require(digest(raw) == receipt["raw_sha256"], "wrong audio readback")
    with np.load(raw, allow_pickle=False) as bundle:
        points = bundle["directions"]
        observed = bundle["measured"]
    for raw, shape in ((points, (4102, 3)), (observed, (4102, 25))):
        require(raw.shape == shape and raw.dtype == np.dtype("<f8"), "wrong native audio raw dimensions")
        require(np.isfinite(raw).all(), "nonfinite native audio raw data")
    require(np.max(np.abs(points - grid(np))) < 3e-12, "wrong weighted direction grid")
    basis = observed[:, :16]
    error = float(np.max(np.abs(basis - harmonics(np, points))))
    diagonal, off = gram(np, basis)
    require(diagonal < 1e-4 and off < 1e-4 and error < 1e-12, "real spherical harmonic gate failed")
    left, right, delay = ear_and_delay(np, points, observed)
    cutoff, cosine = controls(np, basis, observed, points)
    return receipt["process"], {
        "samples": 4096, "axes": 6, "basis": 16, "diagonal": diagonal, "off_diagonal": off,
        "reference": error, "left_fir": left, "right_fir": right, "arrival_samples": delay,
        "truncate_negative": cutoff, "cosine_negative": cosine,
    }


def verify(client, files):
    try:
        import numpy as np
    except ImportError as error:
        raise ValueError("EO-11 requires NumPy") from error
    require(set(files) == set(PINNED), "incomplete EO-11 witness")
    for name, expected in PINNED.items():
        path = files[name]
        require(path.is_file() and path.stat().st_size < 2 << 20, "invalid audio witness size")
        require(digest(path) == expected, "EO-11 evidence differs: " + name)
    require(files["client-sha.txt"].read_text().strip() == FROZEN, "wrong frozen client")
    for name, expected in SOURCES.items():
        require(digest(client / name) == expected, "EO-11 source changed: " + name)
    runs = [read_run(np, files, number) for number in RUNS]
    require(len({pid for pid, _ in runs}) == 3, "missing independent audio processes")
    return {"frozen_client_sha": FROZEN, "probe_sha256": PROBE, "runs": [row for _, row in runs]}


def recheck(context):
    files = {name: context.bound(ROOT + name) for name in PINNED}
    outcome = verify(context.roots["client"], files)
    for name, path in files.items():
        require(context.bound(ROOT + name) == path, "changed during audio proof")
    return outcome


def main():
    cli = argparse.ArgumentParser(description="Recompute the sealed EO-11 speaker evidence")
    cli.add_argument("client", type=Path)
    cli.add_argument("witness", type=Path)
    args = cli.parse_args()
    print(json.dumps(verify(args.client, {name: args.witness / name for name in PINNED}), sort_keys=True))


if __name__ == "__main__":
    main()
