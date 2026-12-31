"""Local-only QA harness. Clones the supplied DB; never opens a game host off loopback."""

from __future__ import annotations
from contextlib import ExitStack, closing
from http.client import HTTPConnection
from pathlib import Path
from urllib.parse import urlencode
import json
import secrets
import os, socket, sqlite3, struct, subprocess, time, uuid, zipfile
from gameplay_e2e import (
    ROOT,
    SER,
    backup_sqlite,
    build_create_player,
    find_java,
    login_game,
    read_wstr,
    resolve_resource_root,
    send_control,
    wstr,
)


class LocalServer:
    def __init__(self, jar, db, resource_root, work, *, clone=True, credentials=(), register_fixtures=False):
        self.jar, self.seed, self.root, self.work = (
            Path(jar).resolve(),
            Path(db).resolve(),
            resolve_resource_root(resource_root),
            Path(work).resolve(),
        )
        self.register_fixtures = register_fixtures
        self.credentials = dict(credentials)
        self.clone = clone
        self.db = self.work / "test-only.db"
        if self.seed == self.db:
            raise ValueError("test DB must not be the source file")
        self.ctrl = self.work / "run" / "control.json"

    def __enter__(self):
        self.prepare_workspace()
        config_path = self.configure_loopback()
        with ExitStack() as startup:
            launcher_options = self.prepare_launcher(startup) if self.register_fixtures else []
            output = startup.enter_context((self.logs / "console.log").open("wb"))
            self.start_jvm(config_path, launcher_options, output)
            startup.callback(self.stop_jvm)
            self.await_ready()
            self.cleanup = startup.pop_all()
        return self

    def prepare_workspace(self):
        if not self.jar.is_file() or not self.seed.is_file():
            raise ValueError("missing input")
        self.work.mkdir(parents=True, exist_ok=True)
        if self.clone and self.db.exists():
            raise FileExistsError("pass a new private work directory")
        if self.ctrl.exists():
            raise FileExistsError("refusing to start over existing control file")
        if self.clone:
            backup_sqlite(self.seed, self.db)
        if not self.db.is_file():
            raise ValueError("missing private QA database")
        self.logs = self.work / ("log-" + uuid.uuid4().hex[:8])
        self.logs.mkdir()
        self.ctrl.parent.mkdir(exist_ok=True)

    def configure_loopback(self):
        with ExitStack() as ports:
            socks = [ports.enter_context(socket.socket()) for _ in range(4 if self.register_fixtures else 3)]
            for listener in socks:
                listener.bind(("127.0.0.1", 0))
            self.ports = tuple(listener.getsockname()[1] for listener in socks[:3])
            if self.register_fixtures:
                self.launcher_port = socks[3].getsockname()[1]
        cfg = (SER / "config.properties").read_text(encoding="utf-8")
        overrides = dict(zip(("port.worldstatus", "port.gateway", "port.game"), map(str, self.ports)))
        overrides.update(
            {
                "bind.address": "127.0.0.1",
                "gateway.advertise.host": "127.0.0.1",
                "db.path": self.db.as_posix(),
                "resource.root": self.root.as_posix(),
            }
        )
        cfg_path = self.work / "test-only.properties"
        cfg_path.write_text(
            cfg + "\n" + "\n".join(k + "=" + v for k, v in overrides.items()) + "\n", encoding="utf-8"
        )
        return cfg_path

    def prepare_launcher(self, startup):
        key_path = self.logs / "private-fixture-launcher.key"
        self.launcher_key = secrets.token_hex(32)
        with key_path.open("x", encoding="ascii") as key:
            startup.callback(key_path.unlink)
            key.write(self.launcher_key)
        return [
            "-Djfzr.launcher.enabled=true",
            "-Djfzr.launcher.port=" + str(self.launcher_port),
            "-Djfzr.launcher.key=" + str(key_path),
        ]

    def start_jvm(self, cfg_path, launcher_options, output):
        with zipfile.ZipFile(self.jar) as z:
            self.ciphers = (z.read("sbox_encode.bin"), z.read("sbox_decode.bin"))
        cp = os.pathsep.join(map(str, [self.jar, *sorted((SER / "app/lib").glob("*.jar"))]))
        self.t0 = time.perf_counter()
        self.proc = subprocess.Popen(
            [
                find_java(),
                "-Xms256m",
                "-Xmx1024m",
                "-Dfile.encoding=UTF-8",
                "--enable-native-access=ALL-UNNAMED",
                "-Djfzr.config=" + str(cfg_path),
                "-Djfzr.log.dir=" + str(self.logs),
                "-Djfzr.control.file=" + str(self.ctrl),
                *launcher_options,
                "-cp",
                cp,
                "org.jfzr.Bootstrap",
            ],
            cwd=self.work,
            stdout=output,
            stderr=subprocess.STDOUT,
        )

    def await_ready(self):
        while not send_control(self.ctrl, "PING"):
            if self.proc.poll() is not None:
                raise RuntimeError("local JVM stopped before readiness")
            if time.perf_counter() - self.t0 > 120:
                raise TimeoutError("local JVM readiness timed out")
            time.sleep(0.08)
        self.ready_ms = (time.perf_counter() - self.t0) * 1000

    def launcher_post(self, action, **fields):
        headers = {"X-JFZR-Control": self.launcher_key, "Content-Type": "application/x-www-form-urlencoded"}
        with closing(HTTPConnection("127.0.0.1", self.launcher_port, timeout=10)) as connection:
            connection.request("POST", "/api/" + action, urlencode(fields), headers)
            response = connection.getresponse()
            if response.status != 200:
                raise RuntimeError(f"local fixture launcher {action}: HTTP {response.status}")
            return json.loads(response.read())

    def register_new_fixture(self, account):
        if not self.register_fixtures or account in self.credentials:
            return
        prefix, _, ordinal = account.rpartition("_")
        if prefix != "qa_session" or not ordinal.isdecimal():
            raise ValueError("expected a synthetic journey account")
        password = secrets.token_hex(16)
        self.launcher_post("register", account=account, password=password)
        self.credentials[account] = password

    def login(self, account):
        credential = self.credentials.get(account, "")
        if self.register_fixtures:
            session = self.launcher_post("login", account=account, password=self.credentials[account])["session"]
            credential = self.launcher_post("ticket", session=session)["ticket"]
        return login_game(*self.ciphers, account, *self.ports, credential=credential)

    def stop_jvm(self):
        if self.proc.poll() is not None:
            return
        send_control(self.ctrl, "STOP")
        try:
            self.proc.wait(timeout=15)
        except subprocess.TimeoutExpired:
            self.proc.terminate()
            self.proc.wait(timeout=10)

    def __exit__(self, typ, value, tb):
        self.cleanup.close()
        if typ is None and self.proc.returncode != 0:
            raise RuntimeError("unclean JVM shutdown")

    def verify_log(self):
        alltext = (self.logs / "console.log").read_text(errors="replace")
        if (self.logs / "server.log").is_file():
            alltext += "\n" + (self.logs / "server.log").read_text(errors="replace")
        if any(s in alltext for s in (" ERROR ", "SQLITE_BUSY", "database is locked")):
            raise AssertionError("server errors/SQLite lock failures; inspect private QA log")

    def query(self, sql, args=()):
        with sqlite3.connect(self.db.as_uri() + "?mode=ro", uri=True, timeout=8) as c:
            return c.execute(sql, args).fetchall()


def select_role(game, name):
    game.send(0x8CAF, wstr(name))
    end = next(
        int(l.split("\t")[1])
        for l in (ROOT / "src/main/resources/server_frame_schedule.tsv").read_text().splitlines()
        if l.startswith("147\t")
    )
    return game.until(end, timeout=40)[1]


def new_role(server, account, name, class_code=27, gender=1):
    peer, _ = server.login(account)
    try:
        peer.send(0xCC17, build_create_player(name, gender, class_code))
        result, _ = peer.until(0x04CE, timeout=20)
        if len(result) < 4:
            raise AssertionError("CreatePlayer returned a truncated result")
        (status,) = struct.unpack_from("<I", result)
        if status != 0:
            raise AssertionError(f"CreatePlayer rejected the requested role: result={status}")
        rows = server.query(
            "SELECT ch.id FROM game_character ch JOIN account a ON a.id=ch.account_id WHERE a.login=? AND ch.name=?",
            (account, name),
        )
        if len(rows) != 1:
            raise AssertionError("native CreatePlayer did not persist a unique owner")
        return rows[0][0]
    finally:
        peer.close()


def village(peer):
    peer.send(0x67EE, bytes.fromhex("0000000000000001000000"))
    body, _ = peer.until(0xA425)
    return bool(body[0]), read_wstr(body, 2)[0]


def fixture_name(i):
    return "本地试验" + "".join("甲乙丙丁戊己庚辛壬癸"[int(v)] for v in str(i))


def rss_kib(pid):
    p = Path("/proc") / str(pid) / "status"
    if p.is_file():
        for l in p.read_text().splitlines():
            if l.startswith("VmRSS:"):
                return int(l.split()[1])
    return None
