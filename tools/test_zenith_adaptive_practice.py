"""【模块职责】独立复算本地陪练的策略、发招与真扣血，不把其解释为线上副本。
【上游入口与下游输出】从 stdin 进入成品 JAR 的 PracticeSeason，回写原始日志及复算摘要。
【线程模型与不变量】每组一个 JVM；先收到警告再给输入，不借测试控制器调用策略内部。
【安全修改指南】不修改运行时、游戏存档或原版协议；严格区分认招、扣血与连击胜率。
"""
import argparse
import json
from pathlib import Path
import re
import subprocess
import time

import numpy as np


ROUNDS = 18
TICKS = 48
WARNING_NS = 400_000_000
UPDATE = re.compile(r"UPDATE (\d+) (\[[^\[\]]+\]) (\[\[.+?\]\]) (\[[^\[\]]+\]) "
                    r"(\[[^\[\]]+\]) ([^ ]+) (\[[^\[\]]+\]) ([^ ]+)")


def require(good, message):
    if not good:
        raise ValueError(message)


def read_line(child, log):
    line = child.stdout.readline()
    require(line.endswith("\n"), "missing practice output")
    log.write(line)
    return line.rstrip("\n")


def vector(raw):
    return np.asarray(json.loads(raw), dtype=float)


def check_equal(a, b, message):
    require(np.max(np.abs(a - b)) < 2e-14, message)


def entropy(policy):
    return float(-np.dot(policy, np.log(policy)))


def math_update(before, observed, raw):
    prior, fisher, gradient, natural, mix, weights, h = raw
    matrix = np.diag(before) - np.outer(before, before)
    target = np.zeros(3)
    target[observed] = 1.0
    expected = before[observed] * (target - before)
    damped = matrix + .05 * np.eye(3)
    solution = np.linalg.solve(damped, expected)
    check_equal(before, vector(prior), "prior weights")
    check_equal(matrix, vector(fisher), "not Fisher covariance")
    check_equal(expected, vector(gradient), "not score-function gradient")
    check_equal(solution, vector(natural), "natural gradient solve")
    require(np.max(np.abs(solution - expected)) > .01, "euclidean control not separated")
    logits = np.log(before) + .45 * solution
    candidate = np.exp(logits - max(logits))
    candidate /= candidate.sum()
    fraction = float(mix)
    result = (1 - fraction) * candidate + fraction / 3
    check_equal(result, vector(weights), "not the declared projection")
    check_equal(entropy(result), float(h), "incorrect reported entropy")
    require(0 <= fraction <= 1 and float(h) >= .9, "below the fixed entropy floor")
    if fraction:
        require(entropy(candidate) < .9 and abs(entropy(result) - .9) < 2e-14, "unnecessary projection")
    return result, float(np.max(np.abs(damped @ vector(natural) - expected))), fraction > 0


def report(raw, policy, should_adapt):
    if not should_adapt:
        tag, value = raw.split()
        require(tag == "NO_OBSERVATION", "policy did not honor lack of observed player dodge")
        check_equal(entropy(policy), float(value), "unchanged policy entropy")
        return policy, 0.0, False
    updated = UPDATE.fullmatch(raw)
    require(updated and int(updated[1]) == 2, "no accepted right dodge observed")
    return math_update(policy, 2, updated.groups()[1:])


def cue_round(child, log, round_no, policy, adapt):
    tag, first, due, lane, pending = read_line(child, log).split(" ", 4)
    arrived = time.monotonic_ns()
    first, due, lane = int(first), int(due), int(lane)
    require(tag == "WARN" and first == round_no * TICKS and due == first + 24, "bad warning tick")
    require(lane in (-1, 0, 1), "bad advised lane")
    check_equal(policy, vector(pending), "warning changed the frozen policy")
    words = [0] * TICKS
    if adapt:
        words[0] = 36  # Ordinary local right dodge, using the same DuelTimeline inputs.
    child.stdin.write(" ".join(map(str, words)) + "\n")
    child.stdin.flush()
    return words, first, due, lane, arrived


def read_round(child, log, cue, stats):
    words, first, due, lane, arrived = cue
    for step, wanted in enumerate(words, start=1):
        tag, *fields = read_line(child, log).split()
        tick, word, request, actual, casts, warned, scores, evades, hp = map(int, fields)
        require(tag == "FRAME" and tick == first + step and word == wanted and request == actual,
                "unexpected command in the real duel")
        if tick == due:
            actual_wait = time.monotonic_ns() - arrived
            require(warned >= WARNING_NS and actual_wait >= 360_000_000, "warning released too late")
            label = {0: 0, 1: 4, -1: 8}[lane]
            require(request == 16 + label and casts == stats["casts"] + 1, "warned move was not cast")
            stats["minimumWarningNs"] = min(stats["minimumWarningNs"], warned)
            stats["minimumObservedWarningNs"] = min(stats["minimumObservedWarningNs"], actual_wait)
        else:
            require(request == warned == 0 and casts == stats["casts"], "unannounced cast")
        monotone = hp <= stats["hp"] and scores >= stats["scores"] and evades >= stats["evades"]
        require(monotone, "invalid duel state")
        if hp < stats["hp"]:
            require(tick == due and scores == stats["scores"] + 1, "unattributed real damage")
        stats.update(casts=casts, scores=scores, evades=evades, hp=hp)


def trial(command, path, seed, adapt):
    args = (*command, str(seed), str(ROUNDS))
    p = np.full(3, 1 / 3)
    stats = dict(seed=seed, adaptation=adapt, casts=0, scores=0, evades=0, hp=10_000,
                 minimumWarningNs=1 << 42, minimumObservedWarningNs=1 << 42,
                 projected=0, maxResidual=0., minEntropy=entropy(p))
    with path.open("x", encoding="utf8") as log, subprocess.Popen(args, stdin=subprocess.PIPE,
            stdout=subprocess.PIPE, stderr=subprocess.PIPE, text=True, bufsize=1) as child:
        stats["pid"] = child.pid
        for number in range(ROUNDS):
            observe = adapt and number != 0
            read_round(child, log, cue_round(child, log, number, p, observe), stats)
            p, residual, projected = report(read_line(child, log), p, observe)
            stats["projected"] += int(projected)
            stats["maxResidual"] = max(stats["maxResidual"], residual)
            stats["minEntropy"] = min(stats["minEntropy"], entropy(p))
        child.stdin.close()
        require(child.wait(timeout=5) == 0 and not child.stderr.read(), "JVM did not exit cleanly")
    require(stats["casts"] == ROUNDS and stats["scores"] > 0 and 0 < stats["hp"] < 10_000, "no real hit")
    if adapt:
        require(stats["projected"] > 0 and p[2] > .55, "natural gradient did not adapt")
    else:
        check_equal(p, np.full(3, 1 / 3), "control departed from fixed policy")
    return dict(stats, finalPolicy=p.tolist())


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for flag in ("java", "jar", "output", "temp"):
        parser.add_argument("--" + flag, required=True, type=Path)
    args = parser.parse_args()
    require(args.output.is_dir() and args.temp.is_dir(), "use newly created local output/temp directories")
    command = (str(args.java), "-Xms256m", "-Xmx768m", "-XX:-UsePerfData", "-XX:ActiveProcessorCount=2",
               f"-Djava.io.tmpdir={args.temp}", "-cp", str(args.jar),
               "org.jfzr.pvp.arena.PracticeSeason", "--adaptive")
    rows = []
    for seed in (171, 449, 883):
        for adaptation in (False, True):
            rows.append(trial(command, args.output / f"seed-{seed}-{int(adaptation)}.log", seed, adaptation))
    require(len({row["pid"] for row in rows}) == 6, "expected six independent processes")
    invalid = subprocess.run((*command, "171", "0"), text=True, capture_output=True, timeout=5, check=False)
    require(invalid.returncode != 0 and not invalid.stdout and "1 to 64 practice rounds" in invalid.stderr,
            "bad round count did not fail before warning")
    report = {"rows": rows, "invalidRoundsRejected": True, "scope": "local authored practice"}
    print(json.dumps(report, sort_keys=True))


if __name__ == "__main__":
    main()
