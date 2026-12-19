# 【模块职责】复验真实 TCP、正常启动器授权与已证三段宝石任务。
# 【上游入口与下游输出】读取固定静态目录和冻结 JAR，只产出私有回归日志与摘要。
# 【线程模型与不变量】每次重跑使用新隔离环境；首进程退出并封存校验后才重开。
# 【安全修改指南】保留现有权限认证和原生路由；不得放入实际账号、原版资源或绕过启动门禁。
"""Real localhost QA transport + positive launcher auth + one isolated authored quest chain."""

import argparse
from contextlib import ExitStack, closing, contextmanager
from hashlib import file_digest
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import sqlite3
import subprocess
import sys
import time
import urllib.parse
import urllib.request
import zipfile

from zenith_jem_guide_e2e import project as project_quests


BIND = "127.0.0.1"
QUESTS = ("Jem_Guide_001", "Jem_Guide_002", "Jem_Guide_003")
ITEM = "Box_Jewel_StageReward_Lv1"
SEED = "07c75e86cd446d5a4bec749db63c6d0fc9768a023f4bd88c53969e94f0872b76"


def require(value, error):
    if not value:
        raise RuntimeError(error)


def digest(path):
    with path.open("rb") as source:
        return file_digest(source, "sha256").hexdigest()


def ports():
    with ExitStack() as resources:
        held = [resources.enter_context(socket.socket()) for _ in range(4)]
        for sock in held:
            sock.bind((BIND, 0))
        return tuple(sock.getsockname()[1] for sock in held)


class RealQa:
    def __init__(self, config, output, addresses, operator, qa):
        self.output = output
        self.db = output / "test-only.db"
        self.ports = addresses[:3]
        self.launcher = addresses[3]
        self.operator = operator
        self.password = secrets.token_urlsafe(24)
        self.account = "jem_" + secrets.token_hex(5)
        self.http = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        self.qa = qa
        with zipfile.ZipFile(config.server_jar) as stock:
            self.approved_stock_peer_inputs = (stock.read("sbox_encode.bin"), stock.read("sbox_decode.bin"))

    def http_post(self, path, form):
        request = urllib.request.Request(
            f"http://{BIND}:{self.launcher}/api/{path}", data=urllib.parse.urlencode(form).encode(),
            headers={"X-JFZR-Control": self.operator, "Content-Type": "application/x-www-form-urlencoded"}
        )
        with self.http.open(request, timeout=8) as response:
            require(response.status == 200, "launcher response refused")
            return json.load(response)

    def register(self):
        self.http_post("register", {"account": self.account, "password": self.password})

    def login(self, account):
        require(account == self.account, "selected account is not this synthetic owner")
        authorized = self.http_post("login", {"account": account, "password": self.password})
        require(authorized.get("account") == account and authorized.get("session"), "launcher denied login")
        grant = self.http_post("ticket", {"session": authorized["session"]})
        require(grant.get("ticket"), "launcher did not authorize normal local start")
        return self.qa.login_game(*self.approved_stock_peer_inputs, account, *self.ports)

    def query(self, sql, args=()):
        with closing(sqlite3.connect(self.db.as_uri() + "?mode=ro", uri=True, timeout=8)) as db:
            return db.execute(sql, args).fetchall()

    def seed_saved_level(self, cid, name):
        with closing(sqlite3.connect(self.db, timeout=8)) as db, db:
            owner = db.execute(
                "SELECT ch.id FROM game_character ch JOIN account a ON a.id=ch.account_id "
                "WHERE ch.id=? AND ch.name=? AND a.login=?", (cid, name, self.account)
            ).fetchall()
            require(owner == [(cid,)], "not the genuine new test character")
            require(db.execute("UPDATE game_character SET level=13 WHERE id=?", (cid,)).rowcount == 1,
                    "cannot set isolated saved-level fixture")
            db.execute(
                "INSERT INTO character_progress(character_id,current_village,tutorial_stage,tutorial_done) "
                "VALUES(?,'Ep02Village01','Ep01Stage01',1) ON CONFLICT(character_id) DO UPDATE SET "
                "current_village=excluded.current_village,tutorial_stage=excluded.tutorial_stage,"
                "tutorial_done=1,tutorial_end_at=CURRENT_TIMESTAMP", (cid,)
            )
            require(db.execute(
                "SELECT 1 FROM character_quest_history WHERE character_id=?", (cid,)
            ).fetchone() is None, "no fabricated quest history")


def ports_ready(process, log):
    deadline = time.monotonic() + 45
    while time.monotonic() < deadline:
        require(process.poll() is None, "test service exited before ready; see private server log")
        if "QA_LOOPBACK_READY" in log.read_text(encoding="utf-8", errors="replace"):
            return
        time.sleep(0.1)
    raise TimeoutError("test service readiness timed out")


def state(server, owner, quest):
    return server.query("SELECT state FROM character_quest WHERE character_id=? AND quest_id=?", (owner, quest))


def prove_storage(server, owner, completed, money):
    history = server.query("SELECT quest_id,state FROM character_quest_history WHERE character_id=? ORDER BY quest_id",
                           (owner,))
    require(history == [(key, "COMPLETED") for key in QUESTS[:completed]], "incorrect persisted quest history")
    actual = server.query(
        "SELECT tab,item_row_id,stack_count FROM character_inventory WHERE character_id=? AND item_id=?",
        (owner, ITEM)
    )
    require(actual == ([(1, 3988, 1)] if completed >= 2 else []), "incorrect original box, slot, or quantity")
    require(server.query("SELECT level,exp,gold FROM game_character WHERE id=?", (owner,)) == money,
            "original quest-level 1 zero XP/gold did not conserve wallet")


def arrived(server, role, qa, helpers):
    peer, listed = server.login(server.account)
    try:
        require(any(op == 0xF512 for op, _ in listed), "normal own role listing missing")
        helpers.select_role(peer, role)
        tutorial, stage = helpers.village(peer)
        require(not tutorial and stage == "Ep02Village01", "not a real selected saved-role village")
        peer.send(0xFE97, (92).to_bytes(4, "little"))
        peer.until(0x1DD9)
        peer.send(0x8D5C, bytes(16))
        _, frames = peer.until(0x305A)
        require(any(opcode == 0x6D54 and qa.wstr("Gem_Vending") in body for opcode, body in frames),
                "authored Gem_Vending actor absent in real local transport")
        return peer
    except BaseException:
        peer.close()
        raise


def chain(server, qa, helpers):
    server.register()
    role = helpers.fixture_name(9901)
    owner = helpers.new_role(server, server.account, role, class_code=28, gender=0)
    server.seed_saved_level(owner, role)
    peer = arrived(server, role, qa, helpers)
    try:
        money = server.query("SELECT level,exp,gold FROM game_character WHERE id=?", (owner,))
        for later in QUESTS[1:]:
            peer.send(0x04B2, qa.wstr(later))
            peer.until(0x0E6F)
            require(not state(server, owner, later), "out-of-order standard request advanced")
        for index, quest in enumerate(QUESTS):
            peer.send(0x04B2, qa.wstr(quest))
            frames = peer.drain()
            require(all(op != 0x0E6F for op, _ in frames), "normal authored quest acceptance failed")
            require(state(server, owner, quest) == [("COMPLETABLE",)], "normal quest not ready")
            peer.send(0x0138, qa.wstr(quest) + qa.wstr("") + bytes([0]))
            _, frames = peer.until(0x150D)
            require(all(op != 0xB55B for op, _ in frames), "normal authored turn-in refused")
            updates = [body for op, body in frames if op == 0xED8C]
            require(bool(updates) == (index == 1), "unexpected role inventory publication")
            prove_storage(server, owner, index + 1, money)
        peer.send(0x0138, qa.wstr(QUESTS[1]) + qa.wstr("") + bytes([0]))
        peer.until(0xB55B)
        prove_storage(server, owner, 3, money)
    finally:
        peer.close()
    return role, owner, money


def revisit(server, qa, helpers, receipt):
    role, owner, money = receipt
    peer = arrived(server, role, qa, helpers)
    try:
        prove_storage(server, owner, 3, money)
        peer.send(0x0138, qa.wstr(QUESTS[1]) + qa.wstr("") + bytes([0]))
        peer.until(0xB55B)
        prove_storage(server, owner, 3, money)
    finally:
        peer.close()


@contextmanager
def host(command, work, console):
    with console.open("wb") as log:
        with subprocess.Popen(command, stdin=subprocess.PIPE, stdout=log, stderr=subprocess.STDOUT,
                              cwd=work) as process:
            try:
                ports_ready(process, console)
                yield process.pid
            finally:
                process.stdin.close()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.terminate()
                    process.wait(timeout=10)
            require(process.returncode == 0, "normal test server shutdown failed")


def sealed_fixture(work, database):
    require(database.resolve() == work / "test-only.db" and not database.is_symlink(),
            "unexpected checkpoint destination")
    require(not any(Path(str(database) + ext).exists() for ext in ("-wal", "-shm", "-journal")),
            "pending SQLite journal after process exit")
    closed = digest(database)
    seal = work / "closed-test-only.sha256"
    with seal.open("x", encoding="ascii") as witness:
        witness.write(closed + "\n")
    return closed


def prepare_projection(catalog, root):
    require(catalog.is_file() and catalog == catalog.resolve(), "require direct approved static source")
    h96 = root / "derived-h96-static.db"
    target_path = root / "derived-transport-static.db"
    project_quests(catalog, h96)
    with closing(sqlite3.connect(h96.as_uri() + "?mode=ro&immutable=1", uri=True)) as subset:
        with closing(sqlite3.connect(catalog.as_uri() + "?mode=ro&immutable=1", uri=True)) as source:
            with closing(sqlite3.connect(target_path)) as target:
                subset.backup(target)
                copy_channel(source, target)
    require(digest(target_path) == SEED, "transport projection differs from known authored evidence")
    return target_path


def copy_channel(source, target):
    ddl, = source.execute("SELECT sql FROM sqlite_schema WHERE name='ChannelProperty'").fetchone()
    target.execute(ddl)
    rows = source.execute(
        "SELECT * FROM ChannelProperty WHERE Id=? AND src_file=?", ("Type1", "ChannelPropertyInfo.xml")
    ).fetchall()
    require(len(rows) == 1, "need exact original local-game ChannelProperty")
    marks = ",".join("?" for _ in rows[0])
    target.execute(f"INSERT INTO ChannelProperty VALUES({marks})", rows[0])
    target.commit()


def purge_closed_generated_copy(database, work):
    require(database.resolve() == work / "test-only.db" and not database.is_symlink(),
            "unsafe generated-copy path")
    require(not any(Path(str(database) + ext).exists() for ext in ("-wal", "-shm", "-journal")),
            "preserve a pending journal for private review")
    (work / "final-owned-db.sha256").write_text(digest(database) + "\n", encoding="ascii")
    database.unlink()


def prepare_host(config):
    root = config.output
    work = root / "owned-transport-run"
    require(not root.exists() and root.resolve() == root and root.name.startswith("owned-transport-"),
            "expected new owned proof directory")
    for source in (config.catalog, config.server_jar, config.asset_root, config.frozen):
        require(not source.resolve().is_relative_to(root), "source would overlap owned output")
    require(shutil.disk_usage(root.parent).free > 470 * 2**20, "470 MiB free floor")
    require(digest(config.server_jar) == config.server_sha256, "untrusted server artifact")
    root.mkdir(mode=0o700)
    work.mkdir(mode=0o700)
    approved = prepare_projection(config.catalog, root)
    (work / "tmp").mkdir(mode=0o700)
    (work / "classes").mkdir(mode=0o700)
    qa_tools = config.frozen / "server-source/tools"
    sys.path.insert(0, str(qa_tools))
    build = os.pathsep.join((str(config.server_jar), str(config.frozen / "app/lib/*")))
    full = os.pathsep.join((str(work / "classes"), build))
    sources = Path(__file__).resolve().parents[1] / "src/test/java/org/jfzr/data"
    javac = config.java / "bin/javac"
    java = config.java / "bin/java"
    with (work / "compile.log").open("wb") as log:
        subprocess.run([javac, "-J-Xmx512m", "--release", "21", "-encoding", "UTF-8", "-cp", build,
                        "-d", work / "classes", sources / "JemTransportHost.java", sources / "JemGuideTrial.java"],
                       stdout=log, stderr=subprocess.STDOUT, check=True)
    bound = ports()
    config_text = (config.frozen / "config.properties").read_text(encoding="utf-8")
    overrides = dict(zip(("port.worldstatus", "port.gateway", "port.game"), map(str, bound[:3])))
    overrides.update({"bind.address": BIND, "gateway.advertise.host": BIND, "frame.mode": "framed",
                      "db.path": str(work / "test-only.db"), "resource.root": str(config.asset_root)})
    private_config = work / "test-only.properties"
    private_config.write_text(config_text + "\n" + "".join(f"{key}={value}\n" for key, value in overrides.items()),
                              encoding="utf-8")
    return work, bound, private_config, full, java, approved


def run(config):
    work, bound, private_config, full, java, approved = prepare_host(config)
    import gameplay_e2e as qa
    import local_qa as helpers
    key = work / "local-launcher.key"
    operator = secrets.token_urlsafe(48)
    with os.fdopen(os.open(key, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "w") as out:
        out.write(operator)
    console = work / "server.log"
    command = [java, "-Xms256m", "-Xmx768m", "-XX:ActiveProcessorCount=2",
               "--enable-native-access=ALL-UNNAMED", f"-Djava.io.tmpdir={work / 'tmp'}",
               f"-Djfzr.log.dir={work}", f"-Djfzr.config={private_config}", "-Djfzr.launcher.enabled=true",
               "-Djfzr.diagnostics.frames=false",
               f"-Djfzr.launcher.port={bound[3]}", f"-Djfzr.launcher.key={key}", "-cp", full,
               "org.jfzr.data.JemTransportHost", approved, work, config.asset_root]
    try:
        server = RealQa(config, work, bound, operator, qa)
        with host([*command, "initialize"], work, console) as boot_pid:
            receipt = chain(server, qa, helpers)
            revisit(server, qa, helpers, receipt)
        seal = sealed_fixture(work, server.db)
        with host([*command, seal], work, work / "reopen.log") as reopen_pid:
            require(reopen_pid != boot_pid, "cold restart did not create a new process")
            revisit(server, qa, helpers, receipt)
        for path in (console, work / "reopen.log"):
            raw = path.read_bytes()
            require(operator.encode() not in raw and server.password.encode() not in raw,
                    "test secret observed in local diagnostics; do not publish raw proof")
    finally:
        key.unlink(missing_ok=True)
    purge_closed_generated_copy(server.db, work)
    print(f"PASS real_tcp=true launcher_positive=true quests=3 boxes=1 peer_relogins=2 "
          f"sqlite_process_reopen=true boot_pid={boot_pid} reopen_pid={reopen_pid} "
          "production_bootstrap=false windows=false")


def main():
    cli = argparse.ArgumentParser(description=__doc__)
    for name in ("server-jar", "frozen", "asset-root", "java", "catalog", "output"):
        cli.add_argument("--" + name, type=Path, required=True)
    cli.add_argument("--server-sha256", required=True)
    run(cli.parse_args())


if __name__ == "__main__":
    main()
