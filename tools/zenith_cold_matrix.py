"""【模块职责】把每条验收结论绑定到审批过的条款、同轮构建、具体进程和原始证物。
【上游入口与下游输出】九锁先完整复算其余八锁和回滚，再以进程证物核对独立验收；阈值不由回执指定。
【线程模型与不变量】只读；严禁从 JSON 导入校验器或执行命令。没有独立判定器即缺证，不计通过。
【安全修改指南（供人类与轻量 AI 阅读）】登记新判定器须重算设备或数值原始量，不能依赖自报布尔。
"""
from dataclasses import dataclass
from pathlib import Path

from zenith_camera_witness_verify import EVIDENCE as CAMERA, capture_window, measure_cold
from zenith_cold_audit import claim, same
from zenith_cold_book import ALL, authentic
from zenith_cold_catalog import EVIDENCE, recheck
import zenith_cold_contact
import zenith_cold_camera_domain as camera_domain
import zenith_cold_camera_arm as camera_arm
import zenith_cold_ccd as ccd
import zenith_cold_contact_corner_native as corner
import zenith_cold_duel_bound as live_duel
import zenith_cold_duel_gv56 as duel56
import zenith_cold_duel_gv57 as duel57
import zenith_cold_cotangent as cotangent
import zenith_cold_prd
import zenith_cold_face as face
import zenith_cold_rotation
import zenith_cold_preliminary as preliminary
import zenith_cold_stage as stage
import zenith_cold_slice as slices
import zenith_cold_orthogonality as orthogonal
import zenith_cold_forge
import zenith_cold_fisher_bound as fisher
from zenith_cold_duel_parity import EVIDENCE as DUEL, recheck as duel
from zenith_cold_duel_gv30 import recheck as duel_gv30
from zenith_cold_audio_basis import EVIDENCE as AUDIO, recheck as audio
import zenith_cold_lens as lens
import zenith_cold_bokeh as bokeh
import zenith_cold_workshop_gallery as gallery
import zenith_cold_shutter as shutter
import zenith_cold_shadow_cascades as cascades
import zenith_cold_pad_linux as pad_linux
from zenith_cold_pcss import EVIDENCE as PCSS, recheck as pcss
import zenith_cold_oklab_bound as live_oklab
from zenith_cold_oklab import EVIDENCE as OKLAB, recheck as oklab
import zenith_cold_ribbon
import zenith_cold_ribbon_sweep as sweep
import zenith_cold_water
import zenith_cold_oct16_bound as live_oct
from zenith_cold_oct16 import EVIDENCE as OCT16, recheck as oct16
from zenith_cold_guide import checked_guides
from zenith_cold_inputs import digest, require
from zenith_cold_metrics import LINT_FILES, checked_lint
from zenith_stock_rollback import relative


NATIVE_ORACLES = {
    camera_domain.CODE: camera_domain,
    camera_arm.CODE: camera_arm,
    fisher.CODE: fisher,
    ccd.CODE: ccd,
    corner.CODE: corner,
    duel56.CODE: duel56,
    duel57.CODE: duel57,
    "EO-01": zenith_cold_contact,
    "EO-14": zenith_cold_prd,
    "GV-65": zenith_cold_forge,
    "EO-02": zenith_cold_rotation,
    "EO-03": zenith_cold_water,
    "EO-04": zenith_cold_ribbon,
    sweep.CODE: sweep,
    face.CODE: face,
}
WINDOWED = (fisher.CODE, "EO-02", "EO-03", "EO-04", face.CODE, "EO-14", "GV-65", sweep.CODE,
            ccd.CODE, corner.CODE, duel56.CODE, duel57.CODE, camera_domain.CODE, camera_arm.CODE)

LINKS = {
    "GV-139": ("01", "02"),
    "GV-140": ("03",),
    "GV-141": ("04",),
    "GV-142": ("05",),
    "GV-143": ("06", "07"),
    "GV-144": ("10",),
}


@dataclass(frozen=True)
class Context:
    base: Path
    roots: dict
    proof: dict
    source: dict
    locks: dict

    def bound(self, name):
        relative(name)
        expected = self.proof[name]
        path = self.base / name
        require(path.is_absolute() and path.is_relative_to(self.base), "observation location")
        require(path.resolve(strict=True) == path and path.is_file(), "indirect observation")
        require(digest(path) == expected, "observation changed: " + name)
        return path

    def read(self, name):
        return claim(self.bound(name))


def repeat_lock(code, context):
    readings = {}
    for key in LINKS[code]:
        raw = context.locks[key]
        require(raw["passed"] is True, code + ": linked lock did not pass")
        readings[key] = raw
    return readings


DUEL_CODES = ("EO-15", "GV-30")


def current_duel(context):
    fresh = {part for part in live_duel.EVIDENCE if part.startswith(live_duel.ROOT)}
    legacy = set(DUEL)
    names = set(context.proof)
    if names & fresh:
        require(not names & legacy, "mixed legacy and cold duel witnesses")
        require(set(live_duel.RAW_EVIDENCE) <= names, "incomplete cold duel capture")
        return True
    return False


def evaluate(code, context):
    if code == "GV-04":
        for leaf in LINT_FILES:
            context.bound("readability/" + leaf)
        return checked_lint(context.roots, context.base / "readability")
    if code == "GV-05":
        return checked_guides(context.roots, context.read("readability/freeze.json"))
    if code == "GV-22":
        requirements = authentic(context.read("clean/requirements.json"))
        return measure_cold(context, requirements[code])
    if code == preliminary.CODE:
        return preliminary.evaluate(context)
    if code == stage.CODE:
        return stage.evaluate(context)
    if code == cotangent.CODE:
        return cotangent.evaluate(context)
    if code == orthogonal.CODE:
        return orthogonal.evaluate(context)
    if code == slices.CODE:
        return slices.evaluate(context)
    if code in NATIVE_ORACLES:
        return NATIVE_ORACLES[code].evaluate(context)
    if code == "EO-06":
        if live_oct.attempt(context.proof):
            return live_oct.evaluate(context)
        return oct16(context)
    if code == "EO-09":
        return recheck(context)
    if code == "EO-10":
        if live_oklab.attempt(context.proof):
            return live_oklab.evaluate(context)
        return oklab(context)
    if code == "EO-11":
        return audio(context)
    if code == lens.CODE:
        return lens.recheck(context)
    if code == bokeh.CODE:
        return bokeh.recheck(context)
    if code == gallery.CODE:
        return gallery.recheck(context)
    if code == shutter.CODE:
        return shutter.evaluate(context)
    if code == pad_linux.CODE:
        return pad_linux.evaluate(context)
    if code == cascades.CODE:
        return cascades.evaluate(context)
    if code == "GV-110":
        return pcss(context)
    if code in DUEL_CODES:
        if current_duel(context):
            return live_duel.evaluate(context, code)
        if code == "EO-15":
            return duel(context)
        return duel_gv30(context)
    if code in LINKS:
        return repeat_lock(code, context)
    raise ValueError(code + ": no independent domain reading")


def trace(row, requirement, build, context):
    require(row["contract"] == requirement["sha256"], "wrong normative clause")
    require(same(row["source"], context.source) and row["build"] == build, "wrong observation origin")
    require(type(row["exit"]) is int and row["exit"] == 0 and row["measured"] is True, "nonzero or not measured")
    for key in ("pid", "start_ns", "end_ns"):
        require(type(row[key]) is int and row[key] > 0, "unmeasured process")
    require(row["end_ns"] > row["start_ns"], "inverted time")
    require(isinstance(row["values"], dict) and row["values"], "no measured values")
    witnesses = row["evidence_hashes"]
    require(isinstance(witnesses, dict) and witnesses, "no raw files")
    for name, expected in witnesses.items():
        require(not name.startswith("clean/checks/"), "circular reference")
        path = context.bound(name)
        require(path.stat().st_size > 0 and expected == context.proof[name], "unrelated or empty evidence")


def exact_native_witness(code, row, build, context):
    oracle = NATIVE_ORACLES[code]
    require(context.proof["clean/build.json"] == build, "not the designated native cold build")
    require(set(row["evidence_hashes"]) == set(oracle.EVIDENCE), "incomplete native oracle witness")
    if code in WINDOWED:
        oracle.capture_window(context, row)


def checked_duel_window(row, build, context):
    names = set(row["evidence_hashes"])
    if current_duel(context):
        require(context.proof[live_duel.BUILD] == build, "wrong cold duel build")
        require(names == set(live_duel.EVIDENCE), "wrong cold duel witness set")
        live_duel.capture_window(context, row)
    else:
        require(names == set(DUEL), "incomplete legacy duel parity witness")


def checked_oklab_window(row, build, context):
    if live_oklab.attempt(context.proof):
        live_oklab.capture_window(context, row, build)
    else:
        require(set(row["evidence_hashes"]) == set(OKLAB), "incomplete Oklab witness")


def checked_oct_window(row, build, context):
    if live_oct.attempt(context.proof):
        live_oct.capture_window(context, row, build)
    else:
        require(set(row["evidence_hashes"]) == set(OCT16), "incomplete Oct16 witness")


def measure(code, requirement, build, context):
    row = context.read("clean/checks/" + code + ".json")
    require(code == row["name"], "gate name mismatch")
    trace(row, requirement, build, context)
    if code == "GV-04":
        expected = {"readability/" + leaf for leaf in LINT_FILES}
        require(set(row["evidence_hashes"]) == expected, "different lint evidence")
    if code == "GV-05":
        require(set(row["evidence_hashes"]) == {"readability/freeze.json"}, "different navigation evidence")
    if code == "GV-22":
        require(context.proof["clean/build.json"] == build, "not the designated cold build")
        indexed = authentic(context.read("clean/requirements.json"))[code]
        require(same(requirement, indexed), "different camera clause")
        require(set(row["evidence_hashes"]) == set(CAMERA), "incomplete native camera witness")
        capture_window(context, row)
    if code == stage.CODE:
        require(context.proof[stage.BUILD] == build, "wrong cold stage build")
        require(set(row["evidence_hashes"]) == set(stage.EVIDENCE), "incomplete stage evidence")
        stage.capture_window(context, row)
    if code in NATIVE_ORACLES:
        exact_native_witness(code, row, build, context)
    if code == cotangent.CODE:
        require(context.proof[cotangent.BUILD] == build, "wrong cotangent cold build")
        require(set(row["evidence_hashes"]) == set(cotangent.EVIDENCE), "incomplete cotangent witness")
        runs = context.read(cotangent.TRACE)["runs"]
        require(row["pid"] == runs[0]["pid"] and row["start_ns"] <= runs[0]["start_ns"], "geometry window")
        require(runs[-1]["end_ns"] <= row["end_ns"], "geometry exceeded observation")
    if code == orthogonal.CODE:
        require(context.proof["clean/build.json"] == build, "wrong rotation build")
        require(set(row["evidence_hashes"]) == set(orthogonal.EVIDENCE), "incomplete rotation witness")
        zenith_cold_rotation.capture_window(context, row)
    if code == slices.CODE:
        require(context.proof[slices.BUILD] == build, "wrong slicing build")
        require(set(row["evidence_hashes"]) == set(slices.EVIDENCE), "incomplete slicing witness")
        entries = context.read(slices.TRACE)["runs"]
        require(row["pid"] == entries[0]["pid"] and row["start_ns"] <= entries[0]["start_ns"], "slice window")
        require(entries[-1]["end_ns"] <= row["end_ns"], "slice exceeded observation")
    if code == "EO-06":
        checked_oct_window(row, build, context)
    if code == "EO-09":
        require(set(row["evidence_hashes"]) == set(EVIDENCE), "incomplete CHD witness")
    if code == "EO-10":
        checked_oklab_window(row, build, context)
    if code == "EO-11":
        require(set(row["evidence_hashes"]) == set(AUDIO), "incomplete spherical audio witness")
    for oracle in (lens, bokeh, shutter, pad_linux, cascades, gallery):
        if code != oracle.CODE:
            continue
        require(context.proof["clean/build.json"] == build, "wrong frozen source build")
        require(set(row["evidence_hashes"]) == set(oracle.EVIDENCE), "incomplete device witness")
        oracle.capture_window(context, row)
    if code == "GV-110":
        require(set(row["evidence_hashes"]) == set(PCSS), "incomplete contact shadow witness")
    if code in DUEL_CODES:
        checked_duel_window(row, build, context)
    resolved = evaluate(code, context)
    require(same(resolved, row["values"]), "values disagree with independent calculation")
    return resolved


def matrix(data, context, build):
    require(set(data) == set(ALL), "incomplete or extra checks")
    requirements = authentic(context.read("clean/requirements.json"))
    passed = {}
    failed = {}
    for code in ALL:
        try:
            reference = context.proof["clean/checks/" + code + ".json"]
            require(reference == data[code], "check file not referenced by its hash")
            passed[code] = measure(code, requirements[code], build, context)
        except (OSError, ValueError, TypeError, KeyError, IndexError, AttributeError) as error:
            failed[code] = str(error)
    return passed, failed
