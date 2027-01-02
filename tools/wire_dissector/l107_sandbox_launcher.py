# 【模块职责】基于既有 JVM -Djfzr.* 参数零源码修改启动隔离沙箱服务端并管理 SQLite 与随机端口生命周期。
# 【上游入口与下游输出】对齐 ServerConfig(L93-L120) 与 InboundRateLimiter(L17-L51)，提供命令拼装、数据库隔离拷贝与进程启停。
# 【线程模型与不变量】每个 SandboxServer 独占临时工作目录与独立 SQLite 副本，严禁覆盖源库或修改 src/main/。
# 【安全修改指南（供人类与轻量 AI 阅读）】调整 JVM 参数名须先核对 ServerConfig.java 与 InboundRateLimiter.java，改后跑 l107_test_suite.py。
"""Zero-source-modification sandbox JVM launcher using -Djfzr.* system properties."""

from __future__ import annotations

from contextlib import ExitStack, closing
from dataclasses import dataclass
import os
from pathlib import Path
import shutil
import socket
import sqlite3
import subprocess
import time

DEFAULT_MAX_PPS = 10_000
DEFAULT_MAX_BURST_100MS = 10_000
DEFAULT_MAX_BPS = 64 * 1024 * 1024
DEFAULT_MAX_BPS_UNAUTH = DEFAULT_MAX_BPS
DEFAULT_MAX_FRAMES_PER_READ = 4096
DEFAULT_MAX_ACC_BYTES = 2 * 1024 * 1024


@dataclass(frozen=True)
class SandboxConfig:
    """Configuration for an isolated deterministic sandbox server instance."""

    jar_path: Path
    seed_db_path: Path
    work_dir: Path
    config_path: Path | None = None
    resource_root: Path | None = None
    lib_dir: Path | None = None
    java_bin: str | None = None
    bind_address: str = "127.0.0.1"
    advertise_host: str = "127.0.0.1"
    keepalive_enabled: bool = False
    gateway_auto_advance: bool = False
    max_pps_worldstatus: int = DEFAULT_MAX_PPS
    max_pps_gateway: int = DEFAULT_MAX_PPS
    max_pps_game: int = DEFAULT_MAX_PPS
    max_burst_worldstatus: int = DEFAULT_MAX_BURST_100MS
    max_burst_gateway: int = DEFAULT_MAX_BURST_100MS
    max_burst_game: int = DEFAULT_MAX_BURST_100MS
    max_bps: int = DEFAULT_MAX_BPS
    max_bps_unauth: int = DEFAULT_MAX_BPS_UNAUTH
    max_frames_per_read: int = DEFAULT_MAX_FRAMES_PER_READ
    max_acc_bytes: int = DEFAULT_MAX_ACC_BYTES
    heap_xms: str = "256m"
    heap_xmx: str = "1024m"
    main_class: str = "org.jfzr.Bootstrap"
    ready_timeout_sec: float = 90.0


def find_java_executable(explicit: str | None = None) -> str:
    """Locate JDK 21+ java binary without modifying environment."""
    if explicit:
        return explicit
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidate = Path(java_home) / "bin" / ("java.exe" if os.name == "nt" else "java")
        if candidate.is_file():
            return str(candidate)
    found = shutil.which("java")
    if not found:
        raise FileNotFoundError("java executable not found in JAVA_HOME or PATH")
    return found


def allocate_free_ports(count: int = 3, host: str = "127.0.0.1") -> tuple[int, ...]:
    """Allocate distinct ephemeral TCP ports on loopback."""
    if count < 1:
        raise ValueError("count must be >= 1")
    with ExitStack() as stack:
        sockets: list[socket.socket] = []
        for _ in range(count):
            sock = stack.enter_context(socket.socket(socket.AF_INET, socket.SOCK_STREAM))
            sock.bind((host, 0))
            sockets.append(sock)
        ports = tuple(sock.getsockname()[1] for sock in sockets)
    if len(set(ports)) != count:
        raise RuntimeError(f"Duplicate ephemeral ports allocated: {ports}")
    return ports


def clone_sqlite_db(src: Path, dst: Path) -> Path:
    """Safely clone a SQLite database into sandbox workspace via backup API."""
    src_resolved = src.resolve(strict=True)
    dst_resolved = dst.resolve(strict=False)
    if src_resolved == dst_resolved:
        raise ValueError("Sandbox DB path must not equal seed DB path")
    if dst_resolved.exists():
        raise FileExistsError(f"Refusing to overwrite existing sandbox DB: {dst_resolved}")
    dst_resolved.parent.mkdir(parents=True, exist_ok=True)
    with closing(sqlite3.connect(src_resolved.as_uri() + "?mode=ro", uri=True)) as src_conn:
        with closing(sqlite3.connect(dst_resolved)) as dst_conn:
            src_conn.backup(dst_conn)
    return dst_resolved


def build_jvm_properties(
    cfg: SandboxConfig,
    *,
    db_path: Path,
    ports: tuple[int, int, int],
    log_dir: Path,
    control_file: Path,
) -> list[str]:
    """Assemble -Djfzr.* system properties supported by ServerConfig & InboundRateLimiter."""
    ws_port, gw_port, game_port = ports
    props = [
        f"-Djfzr.bind.address={cfg.bind_address}",
        f"-Djfzr.gateway.advertise.host={cfg.advertise_host}",
        f"-Djfzr.port.worldstatus={ws_port}",
        f"-Djfzr.port.gateway={gw_port}",
        f"-Djfzr.port.game={game_port}",
        f"-Djfzr.db.path={db_path.as_posix()}",
        f"-Djfzr.keepalive.enabled={str(cfg.keepalive_enabled).lower()}",
        f"-Djfzr.gateway.auto.advance={str(cfg.gateway_auto_advance).lower()}",
        f"-Djfzr.net.maxPps.worldstatus={cfg.max_pps_worldstatus}",
        f"-Djfzr.net.maxPps.gateway={cfg.max_pps_gateway}",
        f"-Djfzr.net.maxPps.game={cfg.max_pps_game}",
        f"-Djfzr.net.maxBurst100ms.worldstatus={cfg.max_burst_worldstatus}",
        f"-Djfzr.net.maxBurst100ms.gateway={cfg.max_burst_gateway}",
        f"-Djfzr.net.maxBurst100ms.game={cfg.max_burst_game}",
        f"-Djfzr.net.maxBps={cfg.max_bps}",
        f"-Djfzr.net.maxBps.unauth={cfg.max_bps_unauth}",
        f"-Djfzr.net.maxFramesPerRead={cfg.max_frames_per_read}",
        f"-Djfzr.net.maxAccBytes={cfg.max_acc_bytes}",
        f"-Djfzr.log.dir={log_dir.as_posix()}",
        f"-Djfzr.control.file={control_file.as_posix()}",
    ]
    if cfg.config_path is not None:
        props.append(f"-Djfzr.config={cfg.config_path.resolve().as_posix()}")
    if cfg.resource_root is not None:
        props.append(f"-Djfzr.resource.root={cfg.resource_root.resolve().as_posix()}")
    return props


def build_jvm_command(
    cfg: SandboxConfig,
    *,
    db_path: Path,
    ports: tuple[int, int, int],
    log_dir: Path,
    control_file: Path,
) -> list[str]:
    """Build complete sandbox JVM subprocess command line."""
    java_exe = find_java_executable(cfg.java_bin)
    cp_entries = [str(cfg.jar_path.resolve())]
    if cfg.lib_dir is not None and cfg.lib_dir.is_dir():
        cp_entries.extend(str(p.resolve()) for p in sorted(cfg.lib_dir.glob("*.jar")))
    classpath = os.pathsep.join(cp_entries)
    props = build_jvm_properties(
        cfg,
        db_path=db_path,
        ports=ports,
        log_dir=log_dir,
        control_file=control_file,
    )
    return [
        java_exe,
        f"-Xms{cfg.heap_xms}",
        f"-Xmx{cfg.heap_xmx}",
        "-Dfile.encoding=UTF-8",
        "--enable-native-access=ALL-UNNAMED",
        *props,
        "-cp",
        classpath,
        cfg.main_class,
    ]


def _tcp_listening(host: str, port: int, timeout: float = 0.2) -> bool:
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


class SandboxServer:
    """Context-managed isolated JVM server process with deterministic -Djfzr.* flags."""

    def __init__(self, cfg: SandboxConfig) -> None:
        self.cfg = cfg
        self.work_dir = cfg.work_dir.resolve()
        self.db_path = self.work_dir / "sandbox.db"
        self.log_dir = self.work_dir / "logs"
        self.control_file = self.work_dir / "run" / "control.json"
        self.ports: tuple[int, int, int] = (0, 0, 0)
        self.command: list[str] = []
        self.proc: subprocess.Popen[bytes] | None = None
        self._console_fp = None

    def prepare(self) -> list[str]:
        """Clone SQLite DB, allocate 3 free ports, and build JVM command without spawning."""
        self.work_dir.mkdir(parents=True, exist_ok=True)
        self.log_dir.mkdir(parents=True, exist_ok=True)
        self.control_file.parent.mkdir(parents=True, exist_ok=True)
        clone_sqlite_db(self.cfg.seed_db_path, self.db_path)
        self.ports = allocate_free_ports(3, self.cfg.bind_address)
        self.command = build_jvm_command(
            self.cfg,
            db_path=self.db_path,
            ports=self.ports,
            log_dir=self.log_dir,
            control_file=self.control_file,
        )
        return list(self.command)

    def start(self) -> SandboxServer:
        """Prepare sandbox workspace, spawn JVM process, and wait until all 3 ports listen."""
        cmd = self.prepare()
        try:
            self._console_fp = (self.log_dir / "console.log").open("wb")
            self.proc = subprocess.Popen(
                cmd,
                cwd=self.work_dir,
                stdout=self._console_fp,
                stderr=subprocess.STDOUT,
            )
            self._await_ready()
        except BaseException:
            self.stop()
            raise
        return self

    def _await_ready(self) -> None:
        deadline = time.monotonic() + self.cfg.ready_timeout_sec
        while time.monotonic() < deadline:
            if self.proc is not None and self.proc.poll() is not None:
                raise RuntimeError(f"Sandbox JVM exited early with code {self.proc.returncode}")
            if all(_tcp_listening(self.cfg.bind_address, port) for port in self.ports):
                return
            time.sleep(0.1)
        self.stop()
        raise TimeoutError(f"Sandbox JVM did not listen on {self.ports} within timeout")

    def stop(self) -> None:
        """Terminate sandbox JVM cleanly and close console log handle."""
        if self.proc is not None and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=10.0)
            except subprocess.TimeoutExpired:
                self.proc.kill()
                self.proc.wait(timeout=5.0)
        if self._console_fp is not None:
            self._console_fp.close()
            self._console_fp = None

    def __enter__(self) -> SandboxServer:
        return self.start()

    def __exit__(self, exc_type, exc_val, exc_tb) -> None:
        self.stop()
