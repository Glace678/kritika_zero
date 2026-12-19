"""【模块职责】独立复算可单项签收的规范条款，而非用少量通过冒充整包验收。
【上游入口与下游输出】已冻结的两个源码树、经过钉住的新旧总纲之一和私有原始证物。
【线程模型与不变量】只读核查，复核前后源码应一致；输出新报告，不修改运行树。
【安全修改指南（供人类与轻量 AI 阅读）】只有能重算真实证据的判定器才登记，其他门禁留在正式总闸。
"""
import argparse
import json
from pathlib import Path
import sys

from zenith_anti_shortcut_gatekeeper import fingerprint
from zenith_camera_cold_capture import BUILD_LOGS, bind
from zenith_camera_witness_verify import EVIDENCE as CAMERA
from zenith_cold_book import read_catalog
from zenith_cold_duel_parity import EVIDENCE as DUEL
import zenith_cold_duel_bound as live_duel
from zenith_cold_audio_basis import EVIDENCE as AUDIO
import zenith_cold_lens as lens
import zenith_cold_workshop_gallery as gallery
import zenith_cold_shutter as shutter
import zenith_cold_shadow_cascades as cascades
import zenith_cold_pad_linux as pad_linux
from zenith_cold_pcss import EVIDENCE as PCSS
from zenith_cold_contact import BUILD
import zenith_cold_cotangent as cotangent
import zenith_cold_oct16_bound as live_oct
from zenith_cold_oct16 import EVIDENCE as OCT16
import zenith_cold_oklab_bound as live_oklab
from zenith_cold_oklab import EVIDENCE as OKLAB
import zenith_cold_preliminary as preliminary
import zenith_cold_stage as stage
import zenith_cold_slice as slices
import zenith_cold_orthogonality as orthogonal
from zenith_cold_inputs import require
from zenith_cold_matrix import Context, DUEL_CODES, NATIVE_ORACLES, evaluate, measure
from zenith_cold_metrics import LINT_FILES
from zenith_cold_run import write

CHECKS = {
    "GV-04": tuple("readability/" + leaf for leaf in LINT_FILES),
    "GV-05": ("readability/freeze.json",),
    preliminary.CODE: ("clean/build.json", *preliminary.EVIDENCE),
    stage.CODE: (*stage.RAW_EVIDENCE, "clean/checks/" + stage.CODE + ".json"),
    "GV-22": (*CAMERA, *BUILD_LOGS, "clean/requirements.json", "clean/checks/GV-22.json"),
    orthogonal.CODE: (*orthogonal.RAW_EVIDENCE, "clean/checks/" + orthogonal.CODE + ".json"),
    slices.CODE: (*slices.RAW_EVIDENCE, "clean/checks/" + slices.CODE + ".json"),
    cotangent.CODE: (*cotangent.RAW_EVIDENCE, "clean/checks/" + cotangent.CODE + ".json"),
    "EO-06": OCT16,
    "EO-10": OKLAB,
    "EO-11": AUDIO,
    **{code: DUEL for code in DUEL_CODES},
    "GV-110": PCSS,
}
FROZEN_OPTICS = (lens.CODE, shutter.CODE, cascades.CODE, gallery.CODE)
for oracle in (lens, shutter, cascades, gallery):
    CHECKS[oracle.CODE] = tuple(dict.fromkeys((BUILD, *oracle.EVIDENCE, "clean/checks/" + oracle.CODE + ".json")))
CHECKS[pad_linux.CODE] = (*pad_linux.RAW_EVIDENCE, "clean/checks/" + pad_linux.CODE + ".json")
# Native declarations (including GV-73) require tracked independent raw evidence.
for code, oracle in NATIVE_ORACLES.items():
    CHECKS[code] = (*oracle.RAW_EVIDENCE, "clean/checks/" + code + ".json")


def signature(roots):
    require(set(roots) == {"server", "client"} and roots["server"] != roots["client"], "need two source trees")
    return {name: fingerprint(path) for name, path in roots.items()}


def selected_witness(name, base):
    if name == live_oct.CODE and live_oct.present(base):
        return (*live_oct.RAW_EVIDENCE, "clean/checks/" + name + ".json"), True
    if name == live_oklab.CODE and live_oklab.present(base):
        return (*live_oklab.RAW_EVIDENCE, "clean/checks/" + name + ".json"), True
    if name not in DUEL_CODES:
        return CHECKS[name], False
    candidates = [base / part for part in live_duel.RAW_EVIDENCE if part.startswith(live_duel.ROOT)]
    if not any(part.exists() or part.is_symlink() for part in candidates):
        return CHECKS[name], False
    return (*live_duel.RAW_EVIDENCE, "clean/checks/" + name + ".json"), True


def proof_check(name, index, base, roots, source):
    paths, cold_work = selected_witness(name, base)
    proof = bind(base, paths)
    decision = Context(base, roots, proof, source, {})
    clause = index[name]
    paired = (stage.CODE, cotangent.CODE, "GV-22", orthogonal.CODE, slices.CODE, pad_linux.CODE, *FROZEN_OPTICS)
    if cold_work or name in NATIVE_ORACLES or name in paired:
        values = measure(name, clause, proof[BUILD], decision)
    else:
        values = evaluate(name, decision)
    require(same_proof(base, proof), "witness changed during check")
    return {"clause_sha256": clause["sha256"], "first_line": clause["first"],
            "last_line": clause["last"], "status": "PASS_VERIFIED_LINUX",
            "values": values, "witnesses": proof}


def same_proof(base, sent):
    return bind(base, tuple(sent)) == sent


def replay(roots, spec, base, chosen):
    require(all(not base.is_relative_to(root) for root in roots.values()), "evidence inside source")
    require(chosen and set(chosen) <= CHECKS.keys(), "unknown independent clause")
    doc = read_catalog(spec)
    start = signature(roots)
    results = {}
    for name in chosen:
        try:
            results[name] = proof_check(name, doc["rows"], base, roots, start)
        except (OSError, ValueError, KeyError, TypeError, IndexError, AttributeError) as error:
            results[name] = {"status": "NOT_VERIFIED", "reason": str(error)}
    require(start == signature(roots), "source changed during signoff")
    passed = sorted(name for name, row in results.items() if row["status"] == "PASS_VERIFIED_LINUX")
    return {"mode": "independent_clauses", "formal_release": False, "source": start,
            "spec_sha256": doc["original"], "index_sha256": doc["index"],
            "gates": results, "passed": passed, "exit": int(len(passed) != len(results))}


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    for name in ("server", "client", "spec", "evidence", "output"):
        parser.add_argument("--" + name, type=Path, required=True)
    parser.add_argument("clauses", nargs="+", choices=tuple(CHECKS))
    args = parser.parse_args()
    roots = {side: getattr(args, side).resolve(strict=True) for side in ("server", "client")}
    base = args.evidence.resolve(strict=True)
    output = args.output.absolute()
    require(output == output.resolve() and not any(output.is_relative_to(root) for root in roots.values()),
            "signoff location")
    result = replay(roots, args.spec, base, sorted(set(args.clauses)))
    write(output, result)
    print(json.dumps({"passed": result["passed"], "exit": result["exit"]}, ensure_ascii=False))
    return result["exit"]


if __name__ == "__main__":
    sys.exit(main())
