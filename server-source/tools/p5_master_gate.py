#!/usr/bin/env python3
"""S10 Master Quality Gate for kritika_zero (Stage 1 Baseline & Stage 2 Full Audit).

Chains 5 deterministic verification gates in an isolated temporary directory
(/var/tmp/kritika_work/build_S10, 100% unlinked on exit via pathlib):
  Gate 1: Clean Java 21 (--release 21, classfile major=65) full source build via build.py.
  Gate 2: Core Java regression suites (RecoveryRegression, Phase4LocalChecks,
          ToughnessRegression, Phase4BalanceAndFeatureChecks) + per-package automatic
          discovery, compilation & execution of org.jfzr.{protocol.p5,balance.p5,
          combat.p5,concurrency}.* tests.
  Gate 3: frame_inventory.py static protocol catalog invariants + config.properties
          security invariants (gateway.auto.advance=false, loopback bind, etc.).
  Gate 4: S01 monolith line-count gate (GameHandler.java <= 450) & comment/string-stripped
          decompiler residual (\bvar[0-9]+\b) scanner (--stage1-baseline vs --stage2-full).
  Gate 5: Ironclad Git & worktree redline scanner (>10 MiB files, forbidden binary
          extensions, hardcoded secrets/tokens, and fabricated performance claims).
"""
from __future__ import annotations

import argparse
import datetime
import json
import os
from pathlib import Path
import re
import shutil
import sqlite3
import struct
import subprocess
import sys
import time
import uuid

TOOLS_DIR = Path(__file__).resolve().parent
SERVER_SOURCE = TOOLS_DIR.parent
REPO_ROOT = SERVER_SOURCE.parent

sys.path.insert(0, str(TOOLS_DIR))
import p5_chaos_fault_test as chaos_mod

FORBIDDEN_EXTENSIONS = {
    ".exe",
    ".dll",
    ".db",
    ".sqlite",
    ".sqlite3",
    ".rar",
    ".zst",
    ".alp",
    ".alph",
    ".bik",
    ".fsb",
    ".jar",
    ".class",
}

MAX_WORKTREE_FILE_BYTES = 10 * 1024 * 1024  # 10 MiB strict redline

SECRET_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    ("aws_access_key", re.compile(r"\bAKIA[0-9A-Z]{16}\b")),
    ("github_pat_classic", re.compile(r"\bghp_[A-Za-z0-9]{36}\b")),
    ("github_pat_fine", re.compile(r"\bgithub_pat_[A-Za-z0-9_]{50,}\b")),
    ("openai_or_api_secret", re.compile(r"\bsk-(?:proj-)?[A-Za-z0-9]{32,}\b")),
    ("google_api_key", re.compile(r"\bAIza[0-9A-Za-z\-_]{35}\b")),
    ("slack_token", re.compile(r"\bxox[baprs]-[0-9A-Za-z\-]{20,}\b")),
    (
        "pem_private_key",
        re.compile(r"-----BEGIN (?:RSA |EC |OPENSSH |DSA )?PRIVATE KEY-----"),
    ),
]

FAKE_PERF_PATTERNS: list[tuple[str, re.Pattern[str]]] = [
    (
        "false_windows_visual_verified",
        re.compile(r"windows_visual_verified\s*[\"']?\s*[:=]\s*true\b", re.IGNORECASE),
    ),
    (
        "false_windows_gpu_claim",
        re.compile(r"已在\s*Windows\s*(?:10|11|真机|物理机)[^。\n]{0,20}实测通过"),
    ),
    (
        "unbacked_10k_concurrency_claim",
        re.compile(
            r"(?:万级并发|10000\+\s*(?:并发|在线)实测|10,000\+\s*concurrent\s+verified)",
            re.IGNORECASE,
        ),
    ),
    (
        "exaggerated_fps_multiplier",
        re.compile(r"(?:FPS|帧率)\s*(?:提升|暴涨)\s*[2-9][0-9]{2}\s*%", re.IGNORECASE),
    ),
]

P5_TEST_PACKAGE_DIRS = (
    ("org.jfzr.protocol.p5", "org/jfzr/protocol/p5"),
    ("org.jfzr.balance.p5", "org/jfzr/balance/p5"),
    ("org.jfzr.combat.p5", "org/jfzr/combat/p5"),
    ("org.jfzr.concurrency", "org/jfzr/concurrency"),
)

SCANNER_SELF_FILES = {
    "server-source/tools/p5_master_gate.py",
    "server-source/tools/p5_chaos_fault_test.py",
    "docs/P5_CROSS_AUDIT_REPORT.md",
    "docs/P5_MASTER_QA_REPORT.md",
}


def find_javac_bin(env: dict[str, str]) -> str:
    jh = env.get("JAVA_HOME")
    if jh:
        candidate = Path(jh) / "bin" / ("javac.exe" if os.name == "nt" else "javac")
        if candidate.is_file():
            return str(candidate)
    found = shutil.which("javac")
    if found:
        return found
    return "javac"


def strip_java_comments_and_strings(source: str) -> str:
    """Lexically strip Java comments, text blocks, strings, and char literals."""
    out: list[str] = []
    n = len(source)
    i = 0
    while i < n:
        ch = source[i]
        nxt = source[i + 1] if i + 1 < n else ""
        if ch == "/" and nxt == "/":
            i += 2
            while i < n and source[i] != "\n":
                i += 1
            continue
        if ch == "/" and nxt == "*":
            i += 2
            while i + 1 < n and not (source[i] == "*" and source[i + 1] == "/"):
                if source[i] == "\n":
                    out.append("\n")
                i += 1
            i += 2
            continue
        if ch == '"' and source[i : i + 3] == '"""':
            out.append('""')
            i += 3
            while i < n:
                if source[i] == "\\" and i + 1 < n:
                    if source[i + 1] == "\n":
                        out.append("\n")
                    i += 2
                    continue
                if source[i : i + 3] == '"""':
                    i += 3
                    break
                if source[i] == "\n":
                    out.append("\n")
                i += 1
            continue
        if ch == '"':
            out.append('""')
            i += 1
            while i < n and source[i] != '"':
                if source[i] == "\\" and i + 1 < n:
                    i += 2
                    continue
                if source[i] == "\n":
                    out.append("\n")
                i += 1
            i += 1
            continue
        if ch == "'":
            out.append("'a'")
            i += 1
            while i < n and source[i] != "'":
                if source[i] == "\\" and i + 1 < n:
                    i += 2
                    continue
                i += 1
            i += 1
            continue
        out.append(ch)
        i += 1
    return "".join(out)


# ---- Gate 1: Isolated Java 21 Compilation ----


def gate_1_compile_java21(build_dir: Path, env: dict[str, str]) -> dict[str, object]:
    t0 = time.perf_counter()
    proc = subprocess.run(
        [sys.executable, str(SERVER_SOURCE / "build.py"), "--build-dir", str(build_dir)],
        cwd=str(SERVER_SOURCE),
        env=env,
        capture_output=True,
        text=True,
        timeout=180,
    )
    server_jar = build_dir / "server.jar"
    classes_dir = build_dir / "classes"
    class_files = sorted(classes_dir.rglob("*.class")) if classes_dir.is_dir() else []

    bad_versions: list[str] = []
    major_versions: set[int] = set()
    for cf in class_files:
        raw = cf.read_bytes()[:8]
        if len(raw) < 8:
            bad_versions.append(f"{cf.name}:truncated")
            continue
        magic, _minor, major = struct.unpack(">IHH", raw)
        if magic != 0xCAFEBABE:
            bad_versions.append(f"{cf.name}:bad_magic")
            continue
        major_versions.add(major)
        if major != 65:
            bad_versions.append(f"{cf.name}:major={major}")

    ok = (
        proc.returncode == 0
        and server_jar.is_file()
        and len(class_files) > 0
        and not bad_versions
    )
    return {
        "status": "PASS" if ok else "FAIL",
        "returncode": proc.returncode,
        "compiled_classes": len(class_files),
        "bytecode_major_versions": sorted(major_versions),
        "java21_major65_verified": major_versions == {65} and not bad_versions,
        "bad_class_versions": bad_versions[:10],
        "server_jar_bytes": server_jar.stat().st_size if server_jar.is_file() else 0,
        "elapsed_ms": round((time.perf_counter() - t0) * 1000.0, 1),
        "build_output": (proc.stdout + proc.stderr).strip()[-1200:],
    }


# ---- Gate 2: Core Java Regressions + Per-Package P5 Auto-Discovered Tests ----


HARNESS_JAVA_SRC = """\
package org.jfzr.qa;

import java.lang.annotation.Annotation;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

public final class P5ReflectiveTestHarness {
  public static void main(String[] args) throws Throwable {
    if (args.length < 4) {
      throw new IllegalArgumentException("Usage: P5ReflectiveTestHarness <fqcn> <resourceRoot> <dbPath> <scratchDir>");
    }
    String fqcn = args[0];
    String resRoot = args[1];
    String dbPath = args[2];
    String scratch = args[3];

    Class<?> cls = Class.forName(fqcn);
    if (cls.isInterface() || cls.isEnum() || cls.isAnnotation() || Modifier.isAbstract(cls.getModifiers())) {
      System.out.println("[P5Harness] SKIP_NON_CONCRETE: " + fqcn);
      return;
    }

    Method mainMethod = null;
    try {
      Method m = cls.getMethod("main", String[].class);
      if (Modifier.isStatic(m.getModifiers())) {
        mainMethod = m;
      }
    } catch (NoSuchMethodException ignored) {
    }

    if (mainMethod != null) {
      String[][] candidates = new String[][]{
        new String[]{resRoot, dbPath},
        new String[0],
        new String[]{resRoot},
        new String[]{resRoot, dbPath, scratch}
      };
      Throwable lastArgFailure = null;
      for (String[] candidate : candidates) {
        try {
          mainMethod.invoke(null, (Object) candidate);
          System.out.println("[P5Harness] main() PASS: " + fqcn + " (arity=" + candidate.length + ")");
          return;
        } catch (InvocationTargetException ite) {
          Throwable cause = ite.getCause() != null ? ite.getCause() : ite;
          StackTraceElement[] st = cause.getStackTrace();
          boolean topLevelArgCheck = (cause instanceof IllegalArgumentException || cause instanceof IndexOutOfBoundsException)
              && st.length > 0 && st[0].getClassName().equals(fqcn) && "main".equals(st[0].getMethodName());
          if (topLevelArgCheck) {
            lastArgFailure = cause;
            continue;
          }
          throw cause;
        }
      }
      if (lastArgFailure != null) {
        throw lastArgFailure;
      }
    }

    List<Method> testMethods = new ArrayList<>();
    for (Method m : cls.getDeclaredMethods()) {
      if (m.getParameterCount() != 0) continue;
      boolean annotated = false;
      for (Annotation a : m.getAnnotations()) {
        if (a.annotationType().getSimpleName().equals("Test")) {
          annotated = true;
          break;
        }
      }
      if (annotated || m.getName().startsWith("test")) {
        m.setAccessible(true);
        testMethods.add(m);
      }
    }

    if (testMethods.isEmpty()) {
      System.out.println("[P5Harness] SKIP_HELPER (no main or zero-arg test methods): " + fqcn);
      return;
    }

    Object instance = null;
    for (Method m : testMethods) {
      if (!Modifier.isStatic(m.getModifiers()) && instance == null) {
        var ctor = cls.getDeclaredConstructor();
        ctor.setAccessible(true);
        instance = ctor.newInstance();
      }
      try {
        m.invoke(Modifier.isStatic(m.getModifiers()) ? null : instance);
      } catch (InvocationTargetException ite) {
        throw ite.getCause() != null ? ite.getCause() : ite;
      }
    }
    System.out.println("[P5Harness] methods PASS: " + fqcn + " (count=" + testMethods.size() + ")");
  }
}
"""


def _seed_phase4_fixture_db(
    java_bin: str,
    cp: str,
    fixture_db: Path,
    resource_root: Path,
    work_dir: Path,
    env: dict[str, str],
) -> int:
    cfg_text = (REPO_ROOT / "config.properties").read_text(encoding="utf-8")
    cfg_file = work_dir / "fixture-schema.properties"
    cfg_file.write_text(
        cfg_text
        + f"\ndb.path={fixture_db.as_posix()}\nresource.root={resource_root.as_posix()}\n",
        encoding="utf-8",
    )
    r = subprocess.run(
        [
            java_bin,
            "-Xmx768m",
            "-Dfile.encoding=UTF-8",
            "--enable-native-access=ALL-UNNAMED",
            f"-Djfzr.config={cfg_file}",
            f"-Djfzr.log.dir={work_dir}",
            "-cp",
            cp,
            "org.jfzr.Bootstrap",
            "--schema-only",
        ],
        cwd=str(work_dir),
        env=env,
        capture_output=True,
        text=True,
        timeout=90,
    )
    if r.returncode != 0:
        raise RuntimeError(f"Bootstrap --schema-only failed:\n{r.stdout}\n{r.stderr}")

    conn = sqlite3.connect(str(fixture_db), timeout=10.0)
    try:
        conn.execute(
            "INSERT OR IGNORE INTO account(login, password_hash) VALUES('p4_local_fixture_a', '')"
        )
        acc_id = conn.execute(
            "SELECT id FROM account WHERE login='p4_local_fixture_a'"
        ).fetchone()[0]
        cls_row = conn.execute(
            "SELECT CAST(ClassType AS INTEGER) FROM ClassInfo WHERE Id='WARRIOR' LIMIT 1"
        ).fetchone()
        cls_id = int(cls_row[0]) if cls_row else 1
        existing = conn.execute(
            "SELECT id FROM game_character WHERE account_id=? LIMIT 1", (acc_id,)
        ).fetchone()
        if existing:
            char_id = int(existing[0])
        else:
            cur = conn.execute(
                "INSERT INTO game_character(account_id, slot_index, name, class_id, level, gold) "
                "VALUES(?, 0, '门禁基准角', ?, 25, 50000)",
                (acc_id, cls_id),
            )
            char_id = int(cur.lastrowid)
        conn.commit()
    finally:
        conn.close()
    return char_id


def _compile_java_list(
    javac_bin: str,
    cp: str,
    out_dir: Path,
    sources: list[Path],
    args_file: Path,
    env: dict[str, str],
) -> subprocess.CompletedProcess[str]:
    args_file.write_text(
        "\n".join('"' + p.as_posix() + '"' for p in sources),
        encoding="utf-8",
    )
    return subprocess.run(
        [
            javac_bin,
            "-J-Duser.language=en",
            "-J-Duser.country=US",
            "-J-Dfile.encoding=UTF-8",
            "--release",
            "21",
            "-encoding",
            "UTF-8",
            "-cp",
            cp,
            "-d",
            str(out_dir),
            "@" + str(args_file),
        ],
        cwd=str(SERVER_SOURCE),
        env=env,
        capture_output=True,
        text=True,
        timeout=120,
    )


def gate_2_java_regressions_and_p5_tests(
    build_dir: Path,
    resource_root: Path,
    source_db: Path,
    env: dict[str, str],
    stage2_full: bool,
    strict: bool,
) -> dict[str, object]:
    t0 = time.perf_counter()
    server_jar = build_dir / "server.jar"
    if not server_jar.is_file():
        return {"status": "FAIL", "reason": "server.jar missing from Gate 1"}

    test_src_root = SERVER_SOURCE / "src/test/java"
    test_classes_dir = build_dir / "test-classes"
    test_classes_dir.mkdir(parents=True, exist_ok=True)

    harness_src = build_dir / "harness_src/org/jfzr/qa/P5ReflectiveTestHarness.java"
    harness_src.parent.mkdir(parents=True, exist_ok=True)
    harness_src.write_text(HARNESS_JAVA_SRC, encoding="utf-8")

    # Separate Core baseline test files from P5 track test packages for fault isolation
    p5_rel_prefixes = tuple(rel_dir + "/" for _, rel_dir in P5_TEST_PACKAGE_DIRS)
    core_test_javas: list[Path] = [harness_src]
    for jf in sorted(test_src_root.rglob("*.java")):
        rel = jf.relative_to(test_src_root).as_posix()
        if not rel.startswith(p5_rel_prefixes):
            core_test_javas.append(jf)

    lib_cp = os.pathsep.join(str(p) for p in sorted((REPO_ROOT / "app/lib").glob("*.jar")))
    compile_cp = os.pathsep.join([str(server_jar), lib_cp])
    javac_bin = find_javac_bin(env)
    java_bin = chaos_mod.find_java_bin(env)

    core_comp = _compile_java_list(
        javac_bin,
        compile_cp,
        test_classes_dir,
        core_test_javas,
        build_dir / "core_tests.args",
        env,
    )
    if core_comp.returncode != 0:
        return {
            "status": "FAIL",
            "reason": "core_test_compilation_failed",
            "compiler_output": (core_comp.stdout + core_comp.stderr)[-2000:],
        }

    fixture_dir = build_dir / "fixture"
    fixture_dir.mkdir(parents=True, exist_ok=True)
    fixture_db = fixture_dir / "test-only.db"
    scratch_dir = build_dir / "scratch"
    scratch_dir.mkdir(parents=True, exist_ok=True)

    try:
        db_meta = chaos_mod.build_lightweight_sqlite_db(
            source_db, fixture_db, SERVER_SOURCE / "src"
        )
        char_id = _seed_phase4_fixture_db(
            java_bin, compile_cp, fixture_db, resource_root, fixture_dir, env
        )

        run_cp = os.pathsep.join([str(test_classes_dir), compile_cp])
        core_results: list[dict[str, object]] = []

        def _run_java_test(label: str, main_cls: str, cli_args: list[str], timeout_s: int = 90) -> None:
            ts = time.perf_counter()
            r = subprocess.run(
                [
                    java_bin,
                    "-ea",
                    "-Xmx768m",
                    "-Dfile.encoding=UTF-8",
                    "--enable-native-access=ALL-UNNAMED",
                    "-cp",
                    run_cp,
                    main_cls,
                    *cli_args,
                ],
                cwd=str(fixture_dir),
                env=env,
                capture_output=True,
                text=True,
                timeout=timeout_s,
            )
            core_results.append(
                {
                    "test": label,
                    "class": main_cls,
                    "status": "PASS" if r.returncode == 0 else "FAIL",
                    "returncode": r.returncode,
                    "elapsed_ms": round((time.perf_counter() - ts) * 1000.0, 1),
                    "output_tail": (r.stdout + r.stderr).strip()[-500:],
                }
            )

        _run_java_test("RecoveryRegression", "RecoveryRegression", [str(resource_root)])
        _run_java_test(
            "Phase4LocalChecks:account-option",
            "Phase4LocalChecks",
            ["account-option", "1001", '{"IC":{"Commands":[]},"OP":[],"Ver":1}'],
        )
        _run_java_test(
            "Phase4LocalChecks:calc",
            "Phase4LocalChecks",
            ["calc", str(fixture_db), str(resource_root), str(char_id), "MaxHp"],
        )
        _run_java_test(
            "Phase4LocalChecks:clock",
            "Phase4LocalChecks",
            ["clock", str(fixture_db), str(resource_root), str(char_id), "unused"],
        )
        _run_java_test(
            "Phase4LocalChecks:system-mail",
            "Phase4LocalChecks",
            ["system-mail", str(fixture_db), str(resource_root), str(char_id), "unused"],
        )
        _run_java_test(
            "ToughnessRegression",
            "org.jfzr.combat.ToughnessRegression",
            [str(resource_root), str(fixture_db), str(scratch_dir / "toughness-vectors.tsv")],
        )
        _run_java_test(
            "Phase4BalanceAndFeatureChecks",
            "org.jfzr.balance.Phase4BalanceAndFeatureChecks",
            [str(resource_root), str(fixture_db), str(scratch_dir)],
        )
        _run_java_test(
            "Phase4TransportRegression",
            "org.jfzr.net.Phase4TransportRegression",
            [],
        )
        _run_java_test(
            "Phase4PersistenceRegression",
            "org.jfzr.net.Phase4PersistenceRegression",
            [str(scratch_dir / "p4-persist")],
        )
        _run_java_test(
            "ReadLeaseCheck",
            "org.jfzr.feature.ReadLeaseCheck",
            [str(scratch_dir / "read-lease.db")],
        )

        # Verify 18 golden probes against tracked baseline app/server.jar when present
        golden_probes_result: dict[str, object] = {"status": "SKIPPED", "reason": "app/server.jar missing"}
        baseline_jar = REPO_ROOT / "app/server.jar"
        if baseline_jar.is_file():
            ts_gp = time.perf_counter()
            probe_env = dict(env)
            if not probe_env.get("JFZR_PROBE_JAVA"):
                for cand_java in (
                    Path(r"E:\疾风之刃\kritika_test\ser\runtime\bin\java.exe"),
                    REPO_ROOT / "runtime/bin/java.exe",
                    REPO_ROOT / "runtime/bin/java",
                ):
                    if cand_java.is_file():
                        probe_env["JFZR_PROBE_JAVA"] = str(cand_java)
                        break
            gp = subprocess.run(
                [sys.executable, str(TOOLS_DIR / "compare_recovery.py"), "--jar", str(server_jar)],
                cwd=str(SERVER_SOURCE),
                env=probe_env,
                capture_output=True,
                text=True,
                timeout=120,
            )
            golden_probes_result = {
                "status": "PASS" if gp.returncode == 0 else "FAIL",
                "returncode": gp.returncode,
                "elapsed_ms": round((time.perf_counter() - ts_gp) * 1000.0, 1),
                "output_tail": (gp.stdout + gp.stderr).strip()[-600:],
            }
            core_results.append(
                {
                    "test": "GoldenProbes18",
                    "class": "tools/compare_recovery.py",
                    "status": golden_probes_result["status"],
                    "returncode": gp.returncode,
                    "elapsed_ms": golden_probes_result["elapsed_ms"],
                    "output_tail": golden_probes_result["output_tail"],
                }
            )

        # Also run main's offline Python audit test suites
        for py_test in ("test_audit_build.py", "test_offline_audit_tools.py", "test_phase4_e2e_suite.py"):
            py_path = TOOLS_DIR / py_test
            if not py_path.is_file():
                continue
            ts_py = time.perf_counter()
            pr = subprocess.run(
                [sys.executable, "-m", "unittest", py_path.stem],
                cwd=str(TOOLS_DIR),
                env=env,
                capture_output=True,
                text=True,
                timeout=90,
            )
            core_results.append(
                {
                    "test": py_test,
                    "class": py_test,
                    "status": "PASS" if pr.returncode == 0 else "FAIL",
                    "returncode": pr.returncode,
                    "elapsed_ms": round((time.perf_counter() - ts_py) * 1000.0, 1),
                    "output_tail": (pr.stdout + pr.stderr).strip()[-500:],
                }
            )

        # Per-package P5 test discovery, compilation, and execution
        discovered_p5: list[str] = []
        p5_results: list[dict[str, object]] = []
        p5_package_compile_errors: list[dict[str, object]] = []

        for pkg_name, rel_dir in P5_TEST_PACKAGE_DIRS:
            pkg_path = test_src_root / rel_dir
            if not pkg_path.is_dir():
                continue
            pkg_javas = sorted(pkg_path.rglob("*.java"))
            if not pkg_javas:
                continue
            pkg_fqcns = [
                jf.relative_to(test_src_root).with_suffix("").as_posix().replace("/", ".")
                for jf in pkg_javas
            ]
            discovered_p5.extend(pkg_fqcns)

            p_comp = _compile_java_list(
                javac_bin,
                run_cp,
                test_classes_dir,
                pkg_javas,
                build_dir / f"p5_{pkg_name}.args",
                env,
            )
            if p_comp.returncode != 0:
                p5_package_compile_errors.append(
                    {
                        "package": pkg_name,
                        "classes": pkg_fqcns,
                        "compiler_output": (p_comp.stdout + p_comp.stderr).strip()[-1500:],
                    }
                )
                continue

            exec_fqcns = [
                c for c in pkg_fqcns
                if c.rsplit(".", 1)[-1].endswith(("Test", "Tests", "Check", "Checks", "Regression"))
            ]
            for fqcn in exec_fqcns:
                ts = time.perf_counter()
                # Always pass disposable fixture_db (never expose production source_db to test execution)
                db_arg = str(fixture_db)
                r = subprocess.run(
                    [
                        java_bin,
                        "-ea",
                        "-Xmx768m",
                        "-Dfile.encoding=UTF-8",
                        "--enable-native-access=ALL-UNNAMED",
                        "-cp",
                        run_cp,
                        "org.jfzr.qa.P5ReflectiveTestHarness",
                        fqcn,
                        str(resource_root),
                        db_arg,
                        str(scratch_dir),
                    ],
                    cwd=str(SERVER_SOURCE),
                    env=env,
                    capture_output=True,
                    text=True,
                    timeout=120,
                )
                p5_results.append(
                    {
                        "package": pkg_name,
                        "class": fqcn,
                        "status": "PASS" if r.returncode == 0 else "FAIL",
                        "returncode": r.returncode,
                        "elapsed_ms": round((time.perf_counter() - ts) * 1000.0, 1),
                        "output_tail": (r.stdout + r.stderr).strip()[-500:],
                    }
                )

        peak_bytes = chaos_mod.sqlite_family_bytes(fixture_db)
        core_ok = all(item["status"] == "PASS" for item in core_results)
        p5_exec_ok = all(item["status"] == "PASS" for item in p5_results)
        p5_comp_ok = len(p5_package_compile_errors) == 0

        warnings: list[str] = []
        if stage2_full or strict:
            gate_ok = (
                core_ok
                and p5_comp_ok
                and p5_exec_ok
                and (not stage2_full or len(discovered_p5) > 0)
                and peak_bytes < chaos_mod.MAX_TEMP_DB_BYTES
            )
        else:
            # Stage 1 baseline: Core baseline suites MUST 100% pass; in-flight sibling P5 issues are logged as warnings
            if not p5_comp_ok or not p5_exec_ok:
                warnings.append(
                    "Stage 1 baseline observed in-flight P5 test compile/runtime errors (hard-blocked in --stage2-full/--strict)"
                )
            gate_ok = core_ok and peak_bytes < chaos_mod.MAX_TEMP_DB_BYTES

        return {
            "status": "PASS" if gate_ok else "FAIL",
            "compiled_core_test_sources": len(core_test_javas) - 1,
            "fixture_db_mib": round(peak_bytes / (1024 * 1024), 3),
            "fixture_db_under_15mib": peak_bytes < chaos_mod.MAX_TEMP_DB_BYTES,
            "fixture_db_tables": db_meta["tables_created"],
            "core_regressions": core_results,
            "discovered_p5_test_classes": discovered_p5,
            "p5_package_compile_errors": p5_package_compile_errors,
            "p5_test_results": p5_results,
            "warnings": warnings,
            "elapsed_ms": round((time.perf_counter() - t0) * 1000.0, 1),
        }
    finally:
        chaos_mod.unlink_sqlite_family(fixture_db)


# ---- Gate 3: frame_inventory.py & config.properties Security ----


def gate_3_protocol_inventory_and_config(
    build_dir: Path, env: dict[str, str]
) -> dict[str, object]:
    t0 = time.perf_counter()
    inv_dir = build_dir / "frame_inventory"
    inv_proc = subprocess.run(
        [
            sys.executable,
            str(TOOLS_DIR / "frame_inventory.py"),
            "--output-dir",
            str(inv_dir),
        ],
        cwd=str(SERVER_SOURCE),
        env=env,
        capture_output=True,
        text=True,
        timeout=60,
    )
    inv_summary: dict[str, object] = {}
    inv_errors: list[str] = []
    if inv_proc.returncode != 0:
        inv_errors.append(
            f"frame_inventory.py failed (rc={inv_proc.returncode}): {(inv_proc.stdout + inv_proc.stderr).strip()}"
        )
    else:
        summary_file = inv_dir / "summary.json"
        if not summary_file.is_file():
            inv_errors.append("frame_inventory.py did not produce summary.json")
        else:
            inv_summary = json.loads(summary_file.read_text(encoding="utf-8"))
            if int(inv_summary.get("unresolved_secondary_registrations", -1)) != 0:
                inv_errors.append("unresolved_secondary_registrations != 0")
            routes = inv_summary.get("route_counts", {})
            if isinstance(routes, dict) and int(routes.get("not classified; requires manual review", 0)) != 0:
                inv_errors.append("unclassified frame routes detected in ServerFrameCatalog")
            if int(inv_summary.get("scheduled_rows", 0)) < 140:
                inv_errors.append("scheduled_rows unexpectedly dropped below 140")

    cfg_path = REPO_ROOT / "config.properties"
    props: dict[str, str] = {}
    for raw_line in cfg_path.read_text(encoding="utf-8", errors="replace").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        k, v = line.split("=", 1)
        props[k.strip()] = v.strip()

    cfg_errors: list[str] = []
    if props.get("gateway.auto.advance") != "false":
        cfg_errors.append(
            f"gateway.auto.advance must be 'false', got {props.get('gateway.auto.advance')!r}"
        )
    if props.get("bind.address") != "127.0.0.1":
        cfg_errors.append(
            f"bind.address must stay loopback '127.0.0.1', got {props.get('bind.address')!r}"
        )
    if props.get("gateway.advertise.host") != "127.0.0.1":
        cfg_errors.append(
            f"gateway.advertise.host must stay '127.0.0.1', got {props.get('gateway.advertise.host')!r}"
        )
    if props.get("frame.mode") != "framed":
        cfg_errors.append(f"frame.mode must be 'framed', got {props.get('frame.mode')!r}")
    if props.get("keepalive.enabled") != "true":
        cfg_errors.append("keepalive.enabled must be 'true'")

    ports_seen: set[int] = set()
    for pk in ("port.worldstatus", "port.gateway", "port.game"):
        try:
            pval = int(props.get(pk, "0"))
            if not (1 <= pval <= 65535) or pval in ports_seen:
                cfg_errors.append(f"Invalid or duplicate port {pk}={pval}")
            ports_seen.add(pval)
        except ValueError:
            cfg_errors.append(f"Non-numeric port {pk}={props.get(pk)!r}")

    ok = not inv_errors and not cfg_errors
    return {
        "status": "PASS" if ok else "FAIL",
        "frame_inventory_summary": inv_summary,
        "frame_inventory_errors": inv_errors,
        "config_security_checks": {
            "gateway.auto.advance": props.get("gateway.auto.advance"),
            "bind.address": props.get("bind.address"),
            "gateway.advertise.host": props.get("gateway.advertise.host"),
            "frame.mode": props.get("frame.mode"),
            "ports": sorted(ports_seen),
        },
        "config_errors": cfg_errors,
        "elapsed_ms": round((time.perf_counter() - t0) * 1000.0, 1),
    }


# ---- Gate 4: S01 Monolith Line-Count & Decompiler var[0-9]+ Audit ----


def gate_4_monolith_and_decompiler_var_scan(
    stage2_full: bool, strict: bool
) -> dict[str, object]:
    t0 = time.perf_counter()
    java_root = SERVER_SOURCE / "src/main/java"
    var_re = re.compile(r"\bvar[0-9]+\b")

    p5_new_dir_tokens = (
        "/p5/",
        "/handler/domain/",
        "/feature/store/",
        "/protocol/combatstate/",
        "/concurrency/",
    )

    game_handler_lines = 0
    classes_over_450: list[dict[str, object]] = []
    p5_classes_over_450: list[dict[str, object]] = []
    p5_var_violations: list[dict[str, object]] = []
    total_java_files = 0
    total_var_matches_stripped = 0
    files_with_var = 0

    for jf in sorted(java_root.rglob("*.java")):
        total_java_files += 1
        rel = jf.relative_to(java_root).as_posix()
        raw_text = jf.read_text(encoding="utf-8", errors="replace")
        line_count = len(raw_text.splitlines())
        stripped = strip_java_comments_and_strings(raw_text)
        var_matches = var_re.findall(stripped)
        v_cnt = len(var_matches)
        if v_cnt > 0:
            total_var_matches_stripped += v_cnt
            files_with_var += 1

        is_p5_or_s01 = (
            any(tok in "/" + rel for tok in p5_new_dir_tokens)
            or rel in (
                "org/jfzr/handler/GameHandler.java",
                "org/jfzr/handler/OpcodeDispatcher.java",
                "org/jfzr/feature/FeatureDb.java",
                "org/jfzr/protocol/StageCombatState.java",
            )
        )

        if rel == "org/jfzr/handler/GameHandler.java":
            game_handler_lines = line_count

        if line_count > 450:
            entry = {"file": rel, "lines": line_count, "varN_count": v_cnt}
            classes_over_450.append(entry)
            if is_p5_or_s01:
                p5_classes_over_450.append(entry)

        if is_p5_or_s01 and v_cnt > 0:
            p5_var_violations.append(
                {
                    "file": rel,
                    "varN_count": v_cnt,
                    "samples": sorted(set(var_matches))[:8],
                }
            )

    failures: list[str] = []
    warnings: list[str] = []

    if game_handler_lines > 450:
        msg = f"GameHandler.java has {game_handler_lines} lines (limit <= 450)"
        if stage2_full or strict:
            failures.append(msg)
        else:
            warnings.append(f"[Stage1-Baseline] {msg}")

    if p5_var_violations:
        msg = f"Decompiler var[0-9]+ residuals found in {len(p5_var_violations)} P5/S01 refactored file(s)"
        if stage2_full or strict:
            failures.append(msg)
        else:
            warnings.append(f"[Stage1-Baseline] {msg}")

    s01_split_over_450 = [
        x
        for x in p5_classes_over_450
        if any(
            seg in x["file"]
            for seg in ("handler/domain/", "feature/store/", "protocol/combatstate/")
        )
    ]
    if s01_split_over_450:
        msg = f"{len(s01_split_over_450)} S01 split domain/store/combatstate class(es) exceed 450 lines"
        if stage2_full or strict:
            failures.append(msg)
        else:
            warnings.append(f"[Stage1-Baseline] {msg}")

    return {
        "status": "PASS" if not failures else "FAIL",
        "mode": "stage2-full" if stage2_full else "stage1-baseline",
        "total_main_java_files": total_java_files,
        "game_handler_lines": game_handler_lines,
        "game_handler_under_450": game_handler_lines <= 450,
        "legacy_plus_all_classes_over_450_count": len(classes_over_450),
        "p5_or_s01_classes_over_450": p5_classes_over_450,
        "s01_split_classes_over_450": s01_split_over_450,
        "p5_or_s01_varN_violations": p5_var_violations,
        "repo_wide_varN_stripped_total": total_var_matches_stripped,
        "repo_wide_files_with_varN": files_with_var,
        "top_10_largest_classes": sorted(
            classes_over_450, key=lambda x: int(x["lines"]), reverse=True
        )[:10],
        "warnings": warnings,
        "failures": failures,
        "elapsed_ms": round((time.perf_counter() - t0) * 1000.0, 1),
    }


# ---- Gate 5: Ironclad Git & Worktree Safety Redline Scanner ----


def gate_5_git_and_redline_scan() -> dict[str, object]:
    t0 = time.perf_counter()
    git_status = subprocess.check_output(
        ["git", "-C", str(REPO_ROOT), "status", "--porcelain", "-uall"],
        text=True,
    ).splitlines()

    pending_files: list[str] = []
    for line in git_status:
        if len(line) < 4:
            continue
        raw_path = line[3:].strip()
        if " -> " in raw_path:
            raw_path = raw_path.split(" -> ", 1)[1].strip()
        pending_files.append(raw_path.strip('"'))

    tracked_files = subprocess.check_output(
        ["git", "-C", str(REPO_ROOT), "ls-files"],
        text=True,
    ).splitlines()
    git_visible_set = set(pending_files) | set(tracked_files)

    oversized_files: list[dict[str, object]] = []
    forbidden_binaries: list[dict[str, object]] = []
    secret_hits: list[dict[str, object]] = []
    fake_perf_hits: list[dict[str, object]] = []
    scanned_files = 0

    # Baseline pre-existing tracked repo artifacts that must NOT be modified by PRs
    baseline_allowed_binaries = {"app/server.jar"}
    baseline_allowed_oversized = {"server-source/src/main/resources/locale_zh.json"}
    ignored_local_prefixes = (
        "app/lib/",
        "server-source/build/",
        "server-source/logs/",
        "server-source/run/",
        "server-source/test-run/",
    )

    for path in sorted(REPO_ROOT.rglob("*")):
        if not path.is_file():
            continue
        rel = path.relative_to(REPO_ROOT).as_posix()
        if rel.startswith(".git/") or "/__pycache__/" in "/" + rel:
            continue
        scanned_files += 1
        fsize = path.stat().st_size

        is_pending = rel in pending_files
        is_baseline_jar = (rel in baseline_allowed_binaries or rel.startswith("app/lib/")) and not is_pending
        if fsize > MAX_WORKTREE_FILE_BYTES and (rel not in baseline_allowed_oversized or is_pending) and not is_baseline_jar:
            oversized_files.append(
                {
                    "file": rel,
                    "bytes": fsize,
                    "mib": round(fsize / (1024 * 1024), 3),
                }
            )

        in_git_scope = rel in git_visible_set or not rel.startswith(ignored_local_prefixes)
        ext = path.suffix.lower()

        if in_git_scope and ext in FORBIDDEN_EXTENSIONS and not is_baseline_jar:
            forbidden_binaries.append(
                {
                    "file": rel,
                    "ext": ext,
                    "bytes": fsize,
                    "git_pending_or_tracked": rel in git_visible_set,
                }
            )

        if not in_git_scope or fsize > 4 * 1024 * 1024:
            continue

        if ext in {
            ".java",
            ".py",
            ".md",
            ".properties",
            ".xml",
            ".json",
            ".tsv",
            ".csv",
            ".sql",
            ".ps1",
            ".cmd",
            ".lua",
            ".yml",
            ".yaml",
            ".txt",
        }:
            text = path.read_text(encoding="utf-8", errors="replace")
            for rule_name, pat in SECRET_PATTERNS:
                m = pat.search(text)
                if m:
                    secret_hits.append(
                        {
                            "file": rel,
                            "rule": rule_name,
                            "match_prefix": m.group(0)[:12] + "...",
                        }
                    )
            if rel not in SCANNER_SELF_FILES and (
                ext == ".md" or rel in pending_files
            ):
                for rule_name, pat in FAKE_PERF_PATTERNS:
                    m = pat.search(text)
                    if m:
                        fake_perf_hits.append(
                            {
                                "file": rel,
                                "rule": rule_name,
                                "snippet": m.group(0)[:80],
                            }
                        )

    ok = (
        not oversized_files
        and not forbidden_binaries
        and not secret_hits
        and not fake_perf_hits
    )
    return {
        "status": "PASS" if ok else "FAIL",
        "scanned_worktree_files": scanned_files,
        "git_pending_or_modified_count": len(pending_files),
        "oversized_gt_10mib": oversized_files,
        "forbidden_binary_files": forbidden_binaries,
        "hardcoded_secret_hits": secret_hits,
        "fabricated_perf_claim_hits": fake_perf_hits,
        "elapsed_ms": round((time.perf_counter() - t0) * 1000.0, 1),
    }


def run_master_gate(args: argparse.Namespace) -> dict[str, object]:
    t0 = time.perf_counter()
    env = chaos_mod.build_runtime_env()
    stage2_full = bool(args.stage2_full)
    strict = bool(args.strict) or stage2_full

    base_build_root = Path(args.build_dir).resolve()
    gate_work = base_build_root / f"master_gate_{uuid.uuid4().hex[:8]}"
    resource_root = Path(args.resource_root).resolve()
    source_db = Path(args.source_db).resolve()

    with chaos_mod.heavy_lock():
        try:
            gate_work.mkdir(parents=True, exist_ok=True)
            main_build = gate_work / "main_build"

            g1 = gate_1_compile_java21(main_build, env)
            if g1["status"] == "PASS":
                g2 = gate_2_java_regressions_and_p5_tests(
                    main_build, resource_root, source_db, env, stage2_full, strict
                )
            else:
                g2 = {"status": "FAIL", "reason": "Skipped because Gate 1 compilation failed"}

            g3 = gate_3_protocol_inventory_and_config(gate_work, env)
            g4 = gate_4_monolith_and_decompiler_var_scan(stage2_full, strict)
            g5 = gate_5_git_and_redline_scan()

            gates: dict[str, dict[str, object]] = {
                "1_java21_clean_compile": g1,
                "2_java_regressions_and_p5_tests": g2,
                "3_frame_inventory_and_config_security": g3,
                "4_monolith_and_decompiler_varN_scan": g4,
                "5_git_redline_secrets_and_fake_perf": g5,
            }

            if args.with_chaos and g1["status"] == "PASS":
                chaos_ns = argparse.Namespace(
                    build_dir=str(gate_work / "chaos_sub"),
                    jar=str(main_build / "server.jar"),
                    source_db=str(source_db),
                    resource_root=str(resource_root),
                    json_out=None,
                )
                chaos_res = chaos_mod.run_chaos_suite(chaos_ns)
                gates["6_chaos_fault_injection"] = {
                    "status": chaos_res["overall_status"],
                    "summary": chaos_res,
                }

            overall_ok = all(v.get("status") == "PASS" for v in gates.values())
            return {
                "gate": "kritika_zero_p5_master_gate",
                "date": datetime.date.today().isoformat(),
                "mode": "stage2-full" if stage2_full else "stage1-baseline",
                "strict": strict,
                "overall_status": "PASS" if overall_ok else "FAIL",
                "gates": gates,
                "total_elapsed_ms": round((time.perf_counter() - t0) * 1000.0, 2),
            }
        finally:
            chaos_mod.cleanup_path_tree(gate_work)
            if base_build_root == chaos_mod.DEFAULT_BUILD_ROOT and base_build_root.is_dir():
                if not any(base_build_root.iterdir()):
                    try:
                        base_build_root.rmdir()
                    except OSError:
                        pass


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__)
    mode_grp = ap.add_mutually_exclusive_group()
    mode_grp.add_argument(
        "--stage1-baseline",
        action="store_true",
        help="Run Stage 1 baseline gate (records in-flight/legacy debt while enforcing core compile/test/redlines)",
    )
    mode_grp.add_argument(
        "--stage2-full",
        action="store_true",
        help="Run Stage 2 full P5 audit gate (enforces S01-S05 refactoring & P5 test targets)",
    )
    ap.add_argument(
        "--strict",
        action="store_true",
        help="Promote all Stage 1 baseline warnings to hard FAIL",
    )
    ap.add_argument(
        "--with-chaos",
        action="store_true",
        help="Also run p5_chaos_fault_test suite reusing the compiled server.jar",
    )
    ap.add_argument(
        "--build-dir",
        default=str(chaos_mod.DEFAULT_BUILD_ROOT),
        help="Isolated temporary directory outside repo (cleaned 100%% on exit)",
    )
    ap.add_argument(
        "--source-db",
        default=str(chaos_mod.DEFAULT_SOURCE_DB),
        help="Read-only reference jfzr.db path",
    )
    ap.add_argument(
        "--resource-root",
        default=str(chaos_mod.DEFAULT_RESOURCE_ROOT),
        help="Unpacked Resource root directory",
    )
    ap.add_argument(
        "--json-out",
        default=None,
        help="Optional path to save structured JSON gate report",
    )
    args = ap.parse_args()

    report = run_master_gate(args)
    report["temp_cleanup_verified"] = not Path(args.build_dir).exists() or (
        Path(args.build_dir).is_dir()
        and not any(Path(args.build_dir).glob("master_gate_*"))
    )

    encoded = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    if args.json_out:
        out_p = Path(args.json_out).resolve()
        out_p.parent.mkdir(parents=True, exist_ok=True)
        out_p.write_text(encoded, encoding="utf-8")
    sys.stdout.write(encoded)
    return 0 if report["overall_status"] == "PASS" else 1


if __name__ == "__main__":
    raise SystemExit(main())
