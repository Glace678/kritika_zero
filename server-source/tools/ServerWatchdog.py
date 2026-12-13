"""Explicit foreground supervisor for an isolated community server. No service installation.
The working directory must be dedicated to this instance. It can only launch the sibling local Bootstrap.
"""

import argparse, hashlib, json, os, signal, subprocess, time, tempfile
from pathlib import Path


SER = Path(__file__).resolve().parents[2]


def raise_exit():
    raise SystemExit(143)


def preserve(db, dest, code, n):
    """Do not open sqlite on crash: hand WAL recovery to SQLite; preserve the files just as found."""
    out = dest / ("crash-%d-%02d" % (time.time_ns(), n))
    out.mkdir(parents=True, mode=0o700)
    files = []
    for suffix in ("-wal", "-shm"):
        src = db.with_name(db.name + suffix)
        if not src.exists():
            continue
        if src.is_symlink() or not src.is_file():
            raise ValueError("indirect WAL")
        sha = hashlib.sha256()
        with src.open("rb") as a, (out / ("database" + suffix)).open("xb") as b:
            while block := a.read(1048576):
                sha.update(block)
                b.write(block)
        files.append(
            dict(
                kind=suffix[1:],
                bytes=(out / ("database" + suffix)).stat().st_size,
                sha256=sha.hexdigest(),
            )
        )
    doc = {
        "at": int(time.time()),
        "rc": code,
        "attempt": n,
        "files": files,
        "backoffSeconds": min(60, 2**n),
    }
    (out / "summary.json").write_text(json.dumps(doc, indent=2), encoding="utf8")
    return doc


def supervise(db, work, launch, max_retries, wait=time.sleep):
    for n in range(max_retries + 1):
        rc = launch()
        if rc == 0:
            return 0
        doc = preserve(db, work / "diagnostics", rc, n)
        print(json.dumps(doc), flush=True)
        if n >= max_retries:
            return rc
        wait(doc["backoffSeconds"])
    raise AssertionError()


def run(work, root, attempts):
    jar = SER / "server-source/build/server.jar"
    if not jar.is_file():
        raise FileNotFoundError(jar)
    if not (root / "Common/Database/DBList.xml").is_file():
        raise FileNotFoundError("resource root")
    if work.is_symlink() or work == SER or work == root:
        raise ValueError("dedicated instance directory required")
    work.mkdir(mode=0o700, parents=True, exist_ok=True)
    db = work / "instance.db"
    if db.is_symlink():
        raise ValueError("no indirect database")

    def launch():
        args = [
            "java",
            "-Xms128m",
            "-Xmx512m",
            "-Djfzr.bind.address=127.0.0.1",
            "-Djfzr.db.path=" + str(db),
            "-Djfzr.resource.root=" + str(root),
            "-Djfzr.control.file=" + str(work / "control.json"),
            "-Djfzr.log.dir=" + str(work / "logs"),
            "-cp",
            str(jar) + os.pathsep + str(SER / "app/lib/*"),
            "org.jfzr.Bootstrap",
        ]
        child = subprocess.Popen(args, cwd=work)
        try:
            return child.wait()
        except (KeyboardInterrupt, SystemExit):
            if child.poll() is None:
                child.terminate()
            child.wait(timeout=20)
            raise

    lock = work / "watchdog.lock"
    with lock.open("xb") as f:
        f.write(str(os.getpid()).encode("ascii"))
    try:
        return supervise(db, work, launch, attempts)
    finally:
        lock.unlink(missing_ok=True)


def selftest():
    with tempfile.TemporaryDirectory() as temp:
        work = Path(temp)
        db = work / "isolated.db"
        wal = work / "isolated.db-wal"
        wal.write_bytes(bytes(range(256)) * 1024)
        returns = iter([4, 4, 0])
        times = []
        assert supervise(db, work, lambda: next(returns), 3, times.append) == 0 and times == [1, 2]
        snapshots = list(work.rglob("database-wal"))
        assert len(snapshots) == 2 and all(p.read_bytes() == wal.read_bytes() for p in snapshots)
        return 0


if __name__ == "__main__":
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--self-test", action="store_true")
    ap.add_argument("--work", type=Path)
    ap.add_argument("--resource", type=Path)
    ap.add_argument("--retries", type=int, choices=range(6), default=3)
    a = ap.parse_args()
    if a.self_test:
        raise SystemExit(selftest())
    if not a.work or not a.resource:
        ap.error("--work and --resource are required")
    signal.signal(signal.SIGTERM, lambda *_: raise_exit())
    raise SystemExit(run(a.work.absolute(), a.resource.resolve(), a.retries))
