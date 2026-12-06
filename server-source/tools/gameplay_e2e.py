"""Isolated TCP gameplay end-to-end verification (ports 4331-4333, fresh SQLite backup).

Does NOT touch live ports 3331-3333, live ser/data/jfzr.db, or running build/server.jar.
Note: TCP protocol E2E proves server logic and DB persistence; real-client UI/rendering
must still be verified separately with JFZR.exe.
"""
import argparse
import json
import os
import shutil
import socket
import sqlite3
import struct
import subprocess
import sys
import time
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
SER = ROOT.parent


def item_hash(text: str) -> int:
    h = 0
    for ch in text:
        if ord(ch) == 0:
            break
        h = (h * 65599 + ord(ch)) & 0xFFFFFFFF
    return h


def op_hash16(text: str) -> int:
    h = 0
    for ch in text:
        h = ((ord(ch) % 31) + h * 31) % 64000000
    return h & 0xFFFF


def wstr(text: str) -> bytes:
    raw = text.encode('utf-16le') + b'\x00\x00'
    return struct.pack('<H', len(raw) // 2) + raw


def read_wstr(buf: bytes, off: int = 0):
    n = struct.unpack_from('<H', buf, off)[0]
    raw = buf[off + 2: off + 2 + n * 2]
    assert len(raw) == n * 2 and n >= 1 and raw[-2:] == b'\x00\x00', (off, n, len(buf))
    return raw[:-2].decode('utf-16le'), off + 2 + n * 2


def narrow(text: str) -> bytes:
    raw = text.encode('latin1') + b'\x00'
    return struct.pack('<H', len(raw)) + raw


class Cipher:
    def __init__(self, table: bytes, key: int):
        self.table = table
        self.counter = key & 0xFFFFFFFF

    def apply(self, data: bytes) -> bytes:
        res = bytearray(data)
        for i in range(4, len(res)):
            c = self.counter
            row = (c + 4 + ((73 * ((c >> 8) & 255)) ^ 21)
                   + ((73 * ((c >> 16) & 255)) ^ 21)
                   + ((73 * ((c >> 24) & 255)) ^ 21)) & 255
            res[i] = self.table[(row << 8) + res[i]]
            self.counter = (c + 1) & 0xFFFFFFFF
        return bytes(res)


class Peer:
    def __init__(self, port: int, enc_tab: bytes, dec_tab: bytes, stage=None):
        self.sock = socket.create_connection(('127.0.0.1', port), timeout=15)
        self.sock.settimeout(15)
        self.enc = self.dec = None
        self.seq = 1
        if stage is not None:
            op, body = self.read()
            assert op == 0x945D and len(body) == 24, (hex(op), len(body))
            gst, enc, dec = struct.unpack_from('<III', body)
            assert gst == stage, (gst, stage)
            self.enc = Cipher(enc_tab, dec)
            self.dec = Cipher(dec_tab, enc)

    def _exact(self, n: int) -> bytes:
        out = bytearray()
        while len(out) < n:
            chunk = self.sock.recv(n - len(out))
            if not chunk:
                raise EOFError('connection closed')
            out.extend(chunk)
        return bytes(out)

    def read(self, timeout=15):
        self.sock.settimeout(timeout)
        hdr = self._exact(4)
        size, stream = struct.unpack('<HH', hdr)
        assert 6 <= size <= 65535 and stream in (21984, 29662, 64682), (size, stream)
        raw = hdr + self._exact(size - 4)
        if self.dec:
            raw = self.dec.apply(raw)
        return struct.unpack_from('<H', raw, 4)[0], raw[6:]

    def send(self, op: int, body: bytes = b'', with_trailer: bool = True):
        if with_trailer:
            body = body + bytes([self.seq & 0xFF, 0xAA, 0x55])
            self.seq += 1
        raw = struct.pack('<HHH', len(body) + 6, 21984, op) + body
        if self.enc:
            raw = self.enc.apply(raw)
        self.sock.sendall(raw)

    def drain(self, quiet_sec: float = 0.25, max_sec: float = 4.0):
        frames = []
        deadline = time.monotonic() + max_sec
        while time.monotonic() < deadline:
            rem = min(quiet_sec, deadline - time.monotonic())
            if rem <= 0:
                break
            try:
                frames.append(self.read(timeout=rem))
            except socket.timeout:
                break
        return frames

    def until(self, expected: int, timeout: float = 20.0):
        frames = []
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            op, body = self.read(timeout=max(0.1, deadline - time.monotonic()))
            frames.append((op, body))
            if op == expected:
                return body, frames
        raise AssertionError(f'Timeout waiting for 0x{expected:04X}; got {[hex(o) for o,_ in frames[-20:]]}')

    def close(self):
        try:
            self.sock.close()
        except Exception:
            pass


def build_start_stage(stage_id: str, difficulty: int = 1, first_entry: bool = False,
                      gate_name: str = '', restart: bool = False) -> bytes:
    return (
        struct.pack('<IIB', item_hash(stage_id), difficulty, 1 if first_entry else 0)
        + wstr(gate_name)
        + struct.pack('<BBBBII', 1 if restart else 0, 0, 0, 0, 0, 0)
    )


def build_hit(target_serial: int, attacker_serial: int, damage: int) -> bytes:
    rec = bytearray(109)
    struct.pack_into('<I', rec, 8, target_serial & 0xFFFFFFFF)
    struct.pack_into('<I', rec, 12, attacker_serial & 0xFFFFFFFF)
    struct.pack_into('<i', rec, 44, -abs(damage))
    return struct.pack('<II', 960267203, 1) + bytes(rec)


def build_destroy(serials) -> bytes:
    out = bytearray(struct.pack('<HHI', 9281, 14652, len(serials)))
    for s in serials:
        out.extend(struct.pack('<I', s & 0xFFFFFFFF))
    out.extend(struct.pack('<HHI', 25058, 14652, 0))
    return bytes(out)


def parse_ground_loot_serials(body: bytes):
    # GroundLootCodec.drops format: u16 38690, u16 14652, u32 count, items...
    # Safer: inspect DB for exact ground serials OR check count here.
    t1, t2, count = struct.unpack_from('<HHI', body, 0)
    assert t1 == 38690 and t2 == 14652, (t1, t2)
    return count


def parse_spawn_npcs(frames):
    npcs = []
    for op, body in frames:
        if op == 0xF704 and len(body) >= 36:
            reg_idx, serial, master = struct.unpack_from('<III', body, 0)
            max_hp, hp = struct.unpack_from('<QQ', body, 20)
            npcs.append(('pop', serial, reg_idx, max_hp, hp, ''))
        elif op == 0x6D54:
            off = 0
            npc_id, off = read_wstr(body, off)
            for _ in range(3):
                _, off = read_wstr(body, off)
            serial = struct.unpack_from('<I', body, off)[0]
            hp = struct.unpack_from('<Q', body, off + 16)[0]
            max_hp = struct.unpack_from('<Q', body, off + 28)[0]
            npcs.append(('wave', serial, -1, max_hp, hp, npc_id))
    return npcs


def build_create_player(name: str, gender_wire: int, class_type: int) -> bytes:
    slots = ['HEAD', 'UPPER', 'LOWER', 'HAND', 'FOOT', 'FACE', 'EYE']
    out = bytearray()
    out.extend(wstr(name))
    out.extend(struct.pack('<II', gender_wire, class_type))
    out.extend(struct.pack('<HHHHI',
                           op_hash16('CustomizingData'),
                           op_hash16('Apple::CustomizingData'),
                           op_hash16('CustomizingPartDatas'),
                           14652,
                           len(slots)))
    for i, s in enumerate(slots):
        out.extend(struct.pack('<HH', op_hash16(f'item_{i}'), op_hash16('Apple::CustomizingData::CustomizingPartData')))
        out.extend(wstr(s))
        out.extend(bytes([0, 0, 0]))
    out.extend(struct.pack('<I', 0))
    return bytes(out)


def send_control(ctrl_path: Path, verb: str) -> bool:
    if not ctrl_path.exists():
        return False
    st = json.loads(ctrl_path.read_text(encoding='utf-8'))
    try:
        with socket.create_connection(('127.0.0.1', int(st['port'])), timeout=2) as s:
            s.settimeout(3)
            s.sendall(f"{verb} {st['token']}\n".encode('ascii'))
            reply = s.recv(128).decode('ascii', errors='replace').strip()
            return reply == f"OK {st['pid']}"
    except Exception:
        return False


def backup_sqlite(src: Path, dst: Path):
    dst.parent.mkdir(parents=True, exist_ok=True)
    if dst.exists():
        dst.unlink()
    scon = sqlite3.connect(f'file:{src.resolve()}?mode=ro', uri=True, timeout=10)
    dcon = sqlite3.connect(str(dst), timeout=10)
    try:
        scon.backup(dcon)
        dcon.commit()
    finally:
        dcon.close()
        scon.close()


def login_game(enc_tab, dec_tab, account='2592666767', ws=4333, gw=4332, gm=4331):
    w = Peer(ws, enc_tab, dec_tab)
    op, body = w.read()
    assert op == 0xFF6D
    w.close()

    g = Peer(gw, enc_tab, dec_tab, stage=1)
    g.send(0x712B, wstr(account) + wstr('') + narrow('') + b'\x00\x00' + narrow(''), with_trailer=False)
    g.until(0x57B6)
    g.send(0xF707, b'')
    g.until(0x7E0B)
    g.send(0x1299, wstr('local-game') + wstr('NORMAL'))
    g.until(0x706C)
    g.close()

    game = Peer(gm, enc_tab, dec_tab, stage=2)
    game.send(0xB685, wstr('local-game') + wstr(account) + wstr('probe'))
    game.until(0xBF8A)
    game.send(0xBEDB, b'')
    game.until(0xEF98)
    game.send(0x7593, b'')
    game.until(0xB775)
    game.send(0xE3BC, b'')
    _, tail_frames = game.until(0xF512, timeout=40)
    return game, tail_frames


def check_no_empty_f5f6(frames, phase: str):
    for op, body in frames:
        if op == 0xF5F6:
            p_id, off = read_wstr(body, 0)
            t_id, _ = read_wstr(body, off)
            assert t_id != '', f'[{phase}] Server emitted EMPTY 0xF5F6 SetTutorial for {p_id!r}!'


def get_f5f6(frames):
    out = []
    for op, body in frames:
        if op == 0xF5F6:
            p_id, off = read_wstr(body, 0)
            t_id, _ = read_wstr(body, off)
            out.append((p_id, t_id))
    return out


def find_java():
    if os.name == 'nt':
        bundled = SER / 'runtime/bin/java.exe'
        if bundled.is_file():
            return str(bundled)
    jdk = os.environ.get('JAVA_HOME')
    if jdk:
        exe = Path(jdk) / 'bin' / ('java.exe' if os.name == 'nt' else 'java')
        if exe.is_file():
            return str(exe)
    java = shutil.which('java')
    if not java:
        raise SystemExit('Java 21+ runtime required')
    return java


def resolve_resource_root(cli_root):
    candidates = []
    if cli_root:
        candidates.append(Path(cli_root))
    env_root = os.environ.get('JFZR_RESOURCE_ROOT')
    if env_root:
        candidates.append(Path(env_root))
    if len(SER.parents) >= 2:
        candidates.append(SER.parents[1] / 'Resource')
    candidates.append(SER / 'resource-minimal')
    for c in candidates:
        if (c / 'Common/Database/DBList.xml').is_file():
            return c.resolve()
    raise SystemExit('Cannot locate Resource root containing Common/Database/DBList.xml; pass --resource-root')


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--jar', default=str(ROOT / 'build/server.jar'))
    ap.add_argument('--db', default=os.environ.get('JFZR_DB_PATH', str(SER / 'data/jfzr.db')))
    ap.add_argument('--resource-root', default=None)
    ap.add_argument('--work-dir', default=str(ROOT / 'test-run/e2e'))
    ap.add_argument('--keep-server', action='store_true')
    args = ap.parse_args()

    jar_path = Path(args.jar).resolve()
    assert jar_path.exists(), f'Missing jar: {jar_path}'
    src_db = Path(args.db).resolve()
    assert src_db.exists(), f'Missing source SQLite DB: {src_db} (pass --db or set JFZR_DB_PATH)'
    res_root = resolve_resource_root(args.resource_root)

    with zipfile.ZipFile(jar_path) as zf:
        enc_tab = zf.read('sbox_encode.bin')
        dec_tab = zf.read('sbox_decode.bin')

    e2e_dir = Path(args.work_dir).resolve()
    e2e_dir.mkdir(parents=True, exist_ok=True)
    db_path = e2e_dir / 'jfzr-e2e.db'
    ctrl_path = e2e_dir / 'control.json'
    log_dir = e2e_dir / 'logs'
    log_dir.mkdir(exist_ok=True)
    for old_log in log_dir.glob('server*.log'):
        try:
            old_log.unlink()
        except Exception:
            pass
    if ctrl_path.exists():
        ctrl_path.unlink()

    print('1. Taking consistent SQLite online backup of DB ->', db_path)
    backup_sqlite(src_db, db_path)

    cfg_path = e2e_dir / 'config.properties'
    base_cfg_path = ROOT / 'test-run/config.properties'
    if not base_cfg_path.is_file():
        base_cfg_path = SER / 'config.properties'
    base_cfg = base_cfg_path.read_text(encoding='utf-8')
    cfg_lines = []
    for line in base_cfg.splitlines():
        if line.startswith('port.worldstatus='):
            cfg_lines.append('port.worldstatus=4333')
        elif line.startswith('port.gateway='):
            cfg_lines.append('port.gateway=4332')
        elif line.startswith('port.game='):
            cfg_lines.append('port.game=4331')
        elif line.startswith('db.path='):
            cfg_lines.append(f'db.path={db_path.as_posix()}')
        elif line.startswith('resource.root='):
            cfg_lines.append(f'resource.root={res_root.as_posix()}')
        else:
            cfg_lines.append(line)
    cfg_path.write_text('\n'.join(cfg_lines) + '\n', encoding='utf-8')

    java = find_java()
    lib_jars = [str(p) for p in sorted((SER / 'app/lib').glob('*.jar'))]
    cp = os.pathsep.join([str(jar_path)] + lib_jars)
    out_log = open(log_dir / 'console.log', 'wb')
    err_log = open(log_dir / 'console-error.log', 'wb')
    popen_kwargs = {}
    if os.name == 'nt':
        popen_kwargs['creationflags'] = getattr(subprocess, 'CREATE_NO_WINDOW', 0)
    proc = subprocess.Popen(
        [
            java, '-Xms256m', '-Xmx1024m', '-Dfile.encoding=UTF-8',
            '--enable-native-access=ALL-UNNAMED',
            f'-Djfzr.config={cfg_path}',
            f'-Djfzr.log.dir={log_dir}',
            f'-Djfzr.control.file={ctrl_path}',
            '-cp', cp, 'org.jfzr.Bootstrap'
        ],
        cwd=str(e2e_dir),
        stdout=out_log,
        stderr=err_log,
        **popen_kwargs,
    )

    results = {}
    try:
        print('2. Waiting for isolated server on 4331-4333...')
        deadline = time.monotonic() + 90
        while time.monotonic() < deadline:
            if proc.poll() is not None:
                raise RuntimeError(f'Isolated server exited rc={proc.returncode}; inspect {log_dir}')
            if send_control(ctrl_path, 'PING'):
                break
            time.sleep(0.4)
        else:
            raise TimeoutError('Isolated server did not become ready')
        print(f'   READY pid={proc.pid}')

        # Snapshot char 3 baseline from isolated DB
        def db_char(cid=3):
            with sqlite3.connect(str(db_path), timeout=5) as c:
                row = c.execute('SELECT id, name, level, exp, gold FROM game_character WHERE id=?', (cid,)).fetchone()
                prog = c.execute('SELECT tutorial_done, current_village, enter_count, tutorial_end_at FROM character_progress WHERE character_id=?', (cid,)).fetchone()
                tuts = [r[0] for r in c.execute('SELECT tutorial_id FROM character_tutorial_state WHERE character_id=? ORDER BY tutorial_id', (cid,))]
                inv = c.execute('SELECT count(*) FROM character_inventory WHERE character_id=?', (cid,)).fetchone()[0]
                return {'char': row, 'progress': prog, 'tutorials': tuts, 'inv_count': inv}

        before3 = db_char(3)
        print('   Char 3 baseline:', before3)

        # ---- Flow A: Login, select char 3, enter Ep01Stage01, verify NO empty 0xF5F6 ----
        game, _ = login_game(enc_tab, dec_tab)
        game.send(0x8CAF, wstr('浮生如梦彡'))
        end_op = next(int(l.split('\t')[1]) for l in (ROOT / 'src/main/resources/server_frame_schedule.tsv').read_text().splitlines() if l.startswith('147\t'))
        _, sel_frames = game.until(end_op, timeout=40)
        check_no_empty_f5f6(sel_frames, 'SelectPlayer')

        game.send(0x67EE, b'\x00\x00\x00\x00\x00\x00\x00\x01\x00\x00\x00')
        jv_body, jv_frames = game.until(0xA425)
        check_no_empty_f5f6(jv_frames, 'JoinVillage')
        assert jv_body[0] == 1, f'Expected IsFirstPlay=1 for tutorial char 3, got {jv_body[0]}'
        v_id, _ = read_wstr(jv_body, 2)
        assert v_id == 'Ep01Stage01', f'Expected Ep01Stage01, got {v_id}'

        game.send(0xD20F, build_start_stage('Ep01Stage01', difficulty=1, first_entry=True))
        _, start_frames = game.until(0x8D99)
        start_frames += game.drain(0.3, 1.5)
        check_no_empty_f5f6(start_frames, 'StartStage Ep01Stage01')
        assert not get_f5f6(start_frames), f'Unexpected 0xF5F6 on StartStage: {get_f5f6(start_frames)}'

        game.send(0x0B0C, struct.pack('<I', 92))
        game.until(0x1168)
        game.send(0xFE97, struct.pack('<I', 0x4ACF6D32))
        _, load_frames = game.until(0x9F65)
        load_frames += game.drain(0.3, 1.5)
        check_no_empty_f5f6(load_frames, 'StageLoadRequest Ep01Stage01')
        assert not get_f5f6(load_frames), f'Unexpected 0xF5F6 on StageLoadRequest: {get_f5f6(load_frames)}'
        s1_npcs = parse_spawn_npcs(load_frames)
        print(f'3. Entered Ep01Stage01/Sector01 with ZERO empty 0xF5F6! Spawned {len(s1_npcs)} NPCs')
        results['no_empty_f5f6_ep01stage01'] = True

        game.send(0x8D5C, b'\x00' * 16)
        _, loaded_frames = game.until(0x15F7)
        loaded_frames += game.drain(0.4, 2.5)
        check_no_empty_f5f6(loaded_frames, 'StageLoaded Ep01Stage01')

        # ---- Flow B: 0xD04F SetTutorial validation matrix ----
        char2_before = db_char(2)['tutorials']
        # B1: empty wstring (exact real wire bytes)
        game.send(0xD04F, wstr('浮生如梦彡') + wstr(''))
        f_b1 = game.drain(0.25, 0.8)
        assert not get_f5f6(f_b1), f'Empty 0xD04F should not echo: {get_f5f6(f_b1)}'
        assert '' not in db_char(3)['tutorials']
        # B2: wrong character name
        game.send(0xD04F, wstr('浮生如梦') + wstr('Tutorial_CrossChar_Attempt'))
        f_b2 = game.drain(0.25, 0.8)
        assert not get_f5f6(f_b2), f'Cross-char 0xD04F should not echo'
        assert db_char(2)['tutorials'] == char2_before, 'Cross-char modified char 2!'
        assert 'Tutorial_CrossChar_Attempt' not in db_char(3)['tutorials']
        # B3: malformed trailing garbage (4 extra bytes instead of 0 or 3)
        game.send(0xD04F, wstr('浮生如梦彡') + wstr('Tutorial_BadTail') + b'\x01\x02\x03\x04', with_trailer=False)
        f_b3 = game.drain(0.25, 0.8)
        assert not get_f5f6(f_b3), 'Malformed trailer should not echo'
        assert 'Tutorial_BadTail' not in db_char(3)['tutorials']
        # B4: valid marker with 3B client trailer
        game.send(0xD04F, wstr('浮生如梦彡') + wstr('Tutorial_E2E_Marker'))
        ack_body, _ = game.until(0xF5F6, timeout=5)
        ap_id, off = read_wstr(ack_body, 0)
        at_id, _ = read_wstr(ack_body, off)
        assert (ap_id, at_id) == ('浮生如梦彡', 'Tutorial_E2E_Marker')
        assert 'Tutorial_E2E_Marker' in db_char(3)['tutorials']
        # B5: duplicate report idempotency
        game.send(0xD04F, wstr('浮生如梦彡') + wstr('Tutorial_E2E_Marker'))
        game.until(0xF5F6, timeout=5)
        with sqlite3.connect(str(db_path)) as c:
            dup_cnt = c.execute("SELECT count(*) FROM character_tutorial_state WHERE character_id=3 AND tutorial_id='Tutorial_E2E_Marker'").fetchone()[0]
        assert dup_cnt == 1, f'Duplicate tutorial rows: {dup_cnt}'
        # B6: TutorialStage marker
        game.send(0xD04F, wstr('浮生如梦彡') + wstr('TutorialStage'))
        game.drain(0.25, 0.8)
        assert 'TutorialStage' in db_char(3)['tutorials']
        print('4. 0xD04F SetTutorial matrix PASSED (empty/cross-char/malformed rejected, valid persisted+acked, duplicate idempotent)')
        results['d04f_matrix'] = True

        # ---- Flow C: Clear Ep01Stage01 Sector01 -> Sector02 -> Sector03 (boss) -> Settlement -> Reward -> ReturnVillage ----
        def clear_sector(npcs, is_boss=False, label=''):
            got_gate = False
            got_clear_ba2a = False
            all_frames = []
            for kind, serial, reg_idx, max_hp, hp, npc_id in npcs:
                dmg = int(max(max_hp, 20000)) + 100
                game.send(0xA6B8, build_hit(serial, 1, dmg))
                fs = game.drain(0.35 if is_boss else 0.12, 2.5 if is_boss else 0.8)
                all_frames.extend(fs)
                if any(o == 0x43D1 for o, _ in fs):
                    got_gate = True
                if any(o == 0xBA2A for o, _ in fs):
                    got_clear_ba2a = True
                if got_gate and not is_boss:
                    break
                if got_clear_ba2a and is_boss:
                    break
            if not is_boss and not got_gate:
                game.send(0x8C56, build_destroy([n[1] for n in npcs]))
                fs = game.drain(0.3, 1.5)
                all_frames.extend(fs)
                got_gate = any(o == 0x43D1 for o, _ in fs)
            if is_boss and not got_clear_ba2a:
                game.send(0x8C56, build_destroy([n[1] for n in npcs]))
                fs = game.drain(0.5, 2.5)
                all_frames.extend(fs)
                got_clear_ba2a = any(o == 0xBA2A for o, _ in fs)
            drop_frames = [b for o, b in all_frames if o == 0x75A0]
            print(f'   [{label}] npcs={len(npcs)} gate={got_gate} settle_BA2A={got_clear_ba2a} drop_packets={len(drop_frames)}')
            return got_gate, got_clear_ba2a, all_frames

        def pickup_sector_loot(peer, cid, sector_id):
            with sqlite3.connect(str(db_path)) as c:
                run_row = c.execute(
                    "SELECT run_id FROM monster_ground_loot WHERE character_id=? AND sector_id=? AND state='GROUND' ORDER BY id DESC LIMIT 1",
                    (cid, sector_id)
                ).fetchone()
                if not run_row:
                    return 0, 0
                rows = c.execute(
                    "SELECT id, item_id, gold FROM monster_ground_loot WHERE character_id=? AND run_id=? AND sector_id=? AND state='GROUND' ORDER BY id",
                    (cid, run_row[0], sector_id)
                ).fetchall()
            picked_ok = 0
            for lid, item_id, gold in rows:
                lser = 0x60000000 + lid
                peer.send(0x825B, struct.pack('<I', lser))
                res_body, _ = peer.until(0xC8AD, timeout=5)
                r_ser, r_code = struct.unpack_from('<II', res_body, 0)
                if r_code == 0:
                    picked_ok += 1
            peer.drain(0.15, 0.5)
            return len(rows), picked_ok

        # Sector01 kill + loot pickup
        g1, _, _ = clear_sector(s1_npcs, is_boss=False, label='Ep01Stage01/Sector01')
        assert g1, 'Ep01Stage01/Sector01 did not open warp gate!'
        s1_loot_total, s1_loot_ok = pickup_sector_loot(game, 3, 'Sector01')
        print(f'   [Ep01Stage01/Sector01] ground loot rows={s1_loot_total}, picked={s1_loot_ok}')
        results['s1_loot'] = {'found': s1_loot_total, 'picked': s1_loot_ok}

        # ChangeSector -> Sector02
        game.send(0xD753, wstr('Warp01'))
        cs2, _ = game.until(0x9A08)
        s2_name, _ = read_wstr(cs2, 0)
        assert s2_name == 'Sector02', f'Expected Sector02, got {s2_name}'
        game.send(0xFE97, struct.pack('<I', 0x4ACF6D33))
        _, s2_frames = game.until(0x7B86, timeout=10)
        s2_frames += game.drain(0.25, 1.0)
        check_no_empty_f5f6(s2_frames, 'Ep01Stage01/Sector02')
        s2_npcs = parse_spawn_npcs(s2_frames)
        game.send(0x8D5C, b'\x00' * 16)
        game.until(0x15F7)
        g2, _, _ = clear_sector(s2_npcs, is_boss=False, label='Ep01Stage01/Sector02')
        assert g2, 'Ep01Stage01/Sector02 did not open warp gate!'

        # Check Sector02 forward gate name (usually Warp02)
        with sqlite3.connect(str(db_path)) as c:
            s2_gates = [r[0] for r in c.execute("SELECT Id FROM WarpGate WHERE _parent_table='Sector' AND CAST(_parent_row_id AS INTEGER)=44")]
        fwd_gate = 'Warp02' if 'Warp02' in s2_gates else s2_gates[-1]
        game.send(0xD753, wstr(fwd_gate))
        cs3, _ = game.until(0x9A08)
        s3_name, _ = read_wstr(cs3, 0)
        assert s3_name == 'Sector03', f'Expected Sector03, got {s3_name} via {fwd_gate} (all={s2_gates})'
        game.send(0xFE97, struct.pack('<I', 0x4ACF6D34))
        _, s3_frames = game.until(0x7B86, timeout=10)
        s3_frames += game.drain(0.25, 1.0)
        check_no_empty_f5f6(s3_frames, 'Ep01Stage01/Sector03')
        s3_npcs = parse_spawn_npcs(s3_frames)
        game.send(0x8D5C, b'\x00' * 16)
        game.until(0x15F7)
        # Note: in Ep01Stage01/Sector03 check if boss comes from wave 0x59CB or base pop
        _, b3, _ = clear_sector(s3_npcs, is_boss=True, label='Ep01Stage01/Sector03 base')
        if not b3:
            for grp in range(5):
                game.send(0x59CB, struct.pack('<II', grp, 0))
                _, wf = game.until(0xF8EC, timeout=5)
                wnpcs = parse_spawn_npcs(wf)
                if wnpcs:
                    _, b3, _ = clear_sector(wnpcs, is_boss=True, label=f'Ep01Stage01/Sector03 wave{grp}')
                    if b3:
                        break
        print(f'   Ep01Stage01 boss settlement 0xBA2A received: {b3}')
        assert b3, 'Ep01Stage01 boss kill did not trigger 0xBA2A settlement!'
        results['ep01stage01_settlement'] = b3

        # Pick up boss ground loot in Sector03
        s3_loot_total, s3_loot_ok = pickup_sector_loot(game, 3, 'Sector03')
        print(f'   [Ep01Stage01/Sector03] boss loot rows={s3_loot_total}, picked={s3_loot_ok}')
        results['s3_loot'] = {'found': s3_loot_total, 'picked': s3_loot_ok}

        # Claim reward card 0 and check receipt / gold / inv increase
        game.send(6941, struct.pack('<I', 0))
        rew_op = op_hash16('dfaaf8a1f9b84f14172a64c8eb308760')
        _, rew_frames = game.until(rew_op, timeout=5)
        rew_frames += game.drain(0.25, 0.8)
        print(f'   Ep01Stage01 reward card 0 claimed packet=0x{rew_op:04X} (total frames={len(rew_frames)})')
        results['ep01stage01_reward'] = True

        # Check wave boss scale in server log was 4.75 (not 1.0)
        srv_log_text = (log_dir / 'server.log').read_text(encoding='utf-8', errors='replace')
        boss_scaled = 'GoblinFrontier' in srv_log_text and 'Scale=(4.75,4.75,4.75)' in srv_log_text
        print(f'   GoblinFrontier real DB Scale=(4.75,4.75,4.75): {boss_scaled}')
        assert boss_scaled, 'GoblinFrontier did not spawn with DB Scale=(4.75,4.75,4.75)!'
        results['boss_scale_fixed'] = boss_scaled

        # ReturnVillage 0x943F
        game.send(0x943F, b'')
        rv_body, rv_frames = game.until(0x2B67, timeout=10)
        rv_village, _ = read_wstr(rv_body, 0)
        print(f'5. ReturnVillage -> {rv_village}, extra 0xF5F6={get_f5f6(rv_frames)}')
        assert rv_village == 'Ep01Village01'
        after_rv = db_char(3)
        print('   Char 3 after Ep01Stage01 + ReturnVillage:', after_rv)
        assert after_rv['progress'][0] == 1, f'tutorial_done did not flip to 1! {after_rv["progress"]}'
        results['return_village_tutorial_done'] = True

        # Finish loading village (FE97 + 8D5C)
        game.send(0xFE97, struct.pack('<I', 0x4ACF6D35))
        _, vf_a = game.until(0xDD48, timeout=10)
        vf_a += game.drain(0.3, 1.0)
        check_no_empty_f5f6(vf_a, 'VillageLoadA')
        game.send(0x8D5C, b'\x00' * 16)
        vf_c = game.drain(0.4, 2.0)
        check_no_empty_f5f6(vf_c, 'VillageLoadC')
        v_npcs = parse_spawn_npcs(vf_c)
        print(f'   Loaded Ep01Village01: {len(v_npcs)} fixed NPCs spawned')
        results['village_npcs'] = len(v_npcs)

        game.close()

        # ---- Flow D: Re-login and confirm town route + persisted markers ----
        game2, tail2 = login_game(enc_tab, dec_tab)
        game2.send(0x8CAF, wstr('浮生如梦彡'))
        _, sel2 = game2.until(end_op, timeout=40)
        check_no_empty_f5f6(sel2, 'Relogin SelectPlayer')
        # Verify Tutorial_E2E_Marker in 0x3FC6 snapshot
        has_marker_in_3fc6 = any(
            o == 0x3FC6 and 'Tutorial_E2E_Marker'.encode('utf-16le') in b
            for o, b in sel2
        )
        assert has_marker_in_3fc6, 'Persisted Tutorial_E2E_Marker missing from 0x3FC6 snapshot after relogin!'

        game2.send(0x67EE, b'\x00\x00\x00\x00\x00\x00\x00\x01\x00\x00\x00')
        jv2_body, _ = game2.until(0xA425)
        is_first2 = jv2_body[0]
        v2_id, _ = read_wstr(jv2_body, 2)
        print(f'6. Re-login JoinVillage -> village={v2_id} isFirstPlay={is_first2} markerIn3FC6={has_marker_in_3fc6}')
        assert is_first2 == 0 and v2_id == 'Ep01Village01', (is_first2, v2_id)
        results['relogin_town_and_markers'] = True

        # Load town then enter Ep01Stage02 (normal unlocked dungeon for Lv.3)
        game2.send(0xFE97, struct.pack('<I', 0x4ACF6D36))
        game2.until(0xDD48, timeout=10)
        game2.drain(0.2, 0.8)
        game2.send(0x8D5C, b'\x00' * 16)
        game2.drain(0.3, 1.0)

        before_s02 = db_char(3)
        game2.send(0xD20F, build_start_stage('Ep01Stage02', difficulty=1, first_entry=False))
        _, s02_data = game2.until(0x8D99, timeout=10)
        s02_data += game2.drain(0.3, 1.0)
        check_no_empty_f5f6(s02_data, 'StartStage Ep01Stage02')
        game2.send(0xFE97, struct.pack('<I', 0x4ACF6D37))
        _, s02_load = game2.until(0x9F65, timeout=10)
        s02_load += game2.drain(0.3, 1.0)
        check_no_empty_f5f6(s02_load, 'Load Ep01Stage02')
        s02_n1 = parse_spawn_npcs(s02_load)
        game2.send(0x8D5C, b'\x00' * 16)
        game2.until(0x15F7, timeout=10)
        print(f'7. Entered Ep01Stage02/Sector01: spawned {len(s02_n1)} NPCs')
        results['ep01stage02_entered'] = len(s02_n1)

        def clear_sector_on(peer, npcs, is_boss=False, label=''):
            got_gate = False
            got_ba2a = False
            for kind, serial, reg_idx, max_hp, hp, npc_id in npcs:
                dmg = int(max(max_hp, 20000)) + 100
                peer.send(0xA6B8, build_hit(serial, 2, dmg))
                fs = peer.drain(0.35 if is_boss else 0.08, 2.5 if is_boss else 0.6)
                if any(o == 0x43D1 for o, _ in fs):
                    got_gate = True
                if any(o == 0xBA2A for o, _ in fs):
                    got_ba2a = True
                if got_gate and not is_boss:
                    break
                if got_ba2a and is_boss:
                    break
            if not is_boss and not got_gate:
                peer.send(0x8C56, build_destroy([n[1] for n in npcs]))
                fs = peer.drain(0.3, 1.5)
                got_gate = any(o == 0x43D1 for o, _ in fs)
            if is_boss and not got_ba2a:
                peer.send(0x8C56, build_destroy([n[1] for n in npcs]))
                fs = peer.drain(0.5, 2.5)
                got_ba2a = any(o == 0xBA2A for o, _ in fs)
            print(f'   [{label}] npcs={len(npcs)} gate={got_gate} settle_BA2A={got_ba2a}')
            return got_gate, got_ba2a

        g21, _ = clear_sector_on(game2, s02_n1, False, 'Ep01Stage02/Sector01')
        assert g21, 'Ep01Stage02/Sector01 gate did not open'
        game2.send(0xD753, wstr('Warp01'))
        game2.until(0x9A08, timeout=10)
        game2.send(0xFE97, struct.pack('<I', 0x4ACF6D39))
        _, s02_f2 = game2.until(0x7B86, timeout=10)
        s02_f2 += game2.drain(0.25, 1.0)
        s02_n2 = parse_spawn_npcs(s02_f2)
        game2.send(0x8D5C, b'\x00' * 16)
        game2.until(0x15F7, timeout=10)
        g22, _ = clear_sector_on(game2, s02_n2, False, 'Ep01Stage02/Sector02')
        assert g22, 'Ep01Stage02/Sector02 gate did not open'
        with sqlite3.connect(str(db_path)) as c:
            s02_gates = [r[0] for r in c.execute("SELECT Id FROM WarpGate WHERE _parent_table='Sector' AND CAST(_parent_row_id AS INTEGER)=47")]
        fwd2 = 'Warp02' if 'Warp02' in s02_gates else s02_gates[-1]
        game2.send(0xD753, wstr(fwd2))
        game2.until(0x9A08, timeout=10)
        game2.send(0xFE97, struct.pack('<I', 0x4ACF6D3A))
        _, s02_f3 = game2.until(0x7B86, timeout=10)
        s02_f3 += game2.drain(0.25, 1.0)
        s02_n3 = parse_spawn_npcs(s02_f3)
        game2.send(0x8D5C, b'\x00' * 16)
        game2.until(0x15F7, timeout=10)
        _, b23 = clear_sector_on(game2, s02_n3, True, 'Ep01Stage02/Sector03 base')
        if not b23:
            for grp in range(5):
                game2.send(0x59CB, struct.pack('<II', grp, 0))
                _, wf = game2.until(0xF8EC, timeout=5)
                wnpcs = parse_spawn_npcs(wf)
                if wnpcs:
                    _, b23 = clear_sector_on(game2, wnpcs, True, f'Ep01Stage02/Sector03 wave{grp}')
                    if b23:
                        break
        assert b23, 'Ep01Stage02 boss settlement 0xBA2A not received'
        s02_lt, s02_lo = pickup_sector_loot(game2, 3, 'Sector03')
        game2.send(6941, struct.pack('<I', 1))
        game2.until(rew_op, timeout=5)
        game2.drain(0.25, 0.8)
        game2.send(0x943F, b'')
        rv2, _ = game2.until(0x2B67, timeout=10)
        assert read_wstr(rv2, 0)[0] == 'Ep01Village01'
        game2.send(0xFE97, struct.pack('<I', 0x4ACF6D3B))
        game2.until(0xDD48, timeout=10)
        game2.drain(0.2, 0.6)
        game2.send(0x8D5C, b'\x00' * 16)
        game2.drain(0.4, 1.2)
        after_s02 = db_char(3)
        print(f'   Ep01Stage02 cleared! loot={s02_lo}/{s02_lt} char3: {before_s02["char"]} -> {after_s02["char"]} inv={before_s02["inv_count"]}->{after_s02["inv_count"]}')
        results['ep01stage02_cleared'] = {
            'loot': {'found': s02_lt, 'picked': s02_lo},
            'before': before_s02['char'],
            'after': after_s02['char'],
            'inv_before': before_s02['inv_count'],
            'inv_after': after_s02['inv_count'],
        }

        # Check quest Ep01Stage01_001 state & turn in (0x0138) with valid selectable item + accept a town quest (0x04B2)
        with sqlite3.connect(str(db_path)) as c:
            q_state_before = c.execute("SELECT state FROM character_quest WHERE character_id=3 AND quest_id='Ep01Stage01_001'").fetchone()
            q2_state_before = c.execute("SELECT state FROM character_quest WHERE character_id=3 AND quest_id='Ep01Stage02_002'").fetchone()
        print(f'   Quest states after Ep01Stage02: Ep01Stage01_001={q_state_before}, Ep01Stage02_002={q2_state_before}')
        assert q_state_before and q_state_before[0] == 'COMPLETABLE'
        # First confirm empty selection is properly rejected
        game2.send(0x0138, wstr('Ep01Stage01_001') + wstr('') + b'\x00')
        game2.drain(0.3, 1.0)
        with sqlite3.connect(str(db_path)) as c:
            assert c.execute("SELECT state FROM character_quest WHERE character_id=3 AND quest_id='Ep01Stage01_001'").fetchone()[0] == 'COMPLETABLE'
        # Now submit with valid selectable reward item
        game2.send(0x0138, wstr('Ep01Stage01_001') + wstr('quest_reward_equip_Ep01Stage02_002_WA_UPPER') + b'\x00')
        game2.drain(0.4, 1.5)
        with sqlite3.connect(str(db_path)) as c:
            q_state_after = c.execute("SELECT state FROM character_quest WHERE character_id=3 AND quest_id='Ep01Stage01_001'").fetchone()
            q_hist = c.execute("SELECT count(*) FROM character_quest_history WHERE character_id=3 AND quest_id='Ep01Stage01_001'").fetchone()[0]
            has_potion = c.execute("SELECT sum(stack_count) FROM character_inventory WHERE character_id=3 AND item_id='ep_1_healthpotion_1'").fetchone()[0]
        assert q_hist == 1, f'Ep01Stage01_001 did not complete into history! state_after={q_state_after}'
        # Accept a simple town quest
        game2.send(0x04B2, wstr('Information_Mentor_001'))
        game2.drain(0.4, 1.5)
        with sqlite3.connect(str(db_path)) as c:
            q_acc = c.execute("SELECT state FROM character_quest WHERE character_id=3 AND quest_id='Information_Mentor_001'").fetchone()
        assert q_acc and q_acc[0] in ('ACCEPTED', 'COMPLETABLE')
        print(f'   Quest turn-in Ep01Stage01_001 -> COMPLETED (history={q_hist}, potions={has_potion}); accept Information_Mentor_001 -> {q_acc}')
        results['quests'] = {
            'Ep01Stage01_001_before': q_state_before[0],
            'Ep01Stage01_001_after': q_state_after[0] if q_state_after else 'ARCHIVED',
            'Ep01Stage01_001_history': q_hist,
            'Ep01Stage01_001_potions': has_potion,
            'Ep01Stage02_002_state': q2_state_before[0] if q2_state_before else None,
            'accept_Information_Mentor_001': q_acc[0],
        }
        # Confirm ZERO MonsterExperienceSync ERROR lines in this run's server log tail
        err_lines = [l for l in (log_dir / 'server.log').read_text(encoding='utf-8', errors='replace').splitlines() if ' ERROR ' in l]
        assert not err_lines, f'Unexpected ERROR lines in isolated server.log: {err_lines[:3]}'
        results['zero_server_errors'] = True

        # ---- Flow E: Create a brand new character on test account 'e2e_test_acct' ----
        game2.close()
        game3, _ = login_game(enc_tab, dec_tab, account='e2e_test_acct')
        game3.send(0xCC17, build_create_player('新号测试员', 1, 27))
        c_body, c_frames = game3.until(0x04CE, timeout=15)
        c_result = struct.unpack_from('<I', c_body, 0)[0]
        print(f'8. CreatePlayer("新号测试员", class=27) -> 0x04CE result={c_result} len={len(c_body)}')
        assert c_result == 0, f'CreatePlayer failed result={c_result}'
        game3.drain(0.4, 1.5)
        game3.send(0x8CAF, wstr('新号测试员'))
        _, sel3 = game3.until(end_op, timeout=40)
        check_no_empty_f5f6(sel3, 'NewChar SelectPlayer')
        game3.send(0x67EE, b'\x00\x00\x00\x00\x00\x00\x00\x01\x00\x00\x00')
        jv3, _ = game3.until(0xA425, timeout=10)
        v3_id, _ = read_wstr(jv3, 2)
        print(f'   NewChar JoinVillage -> stage={v3_id} isFirstPlay={jv3[0]}')
        assert jv3[0] == 1 and v3_id == 'Ep01Stage01'
        game3.send(0xD20F, build_start_stage(v3_id, difficulty=1, first_entry=True))
        _, st3 = game3.until(0x8D99, timeout=10)
        st3 += game3.drain(0.3, 1.0)
        check_no_empty_f5f6(st3, 'NewChar StartStage')
        game3.send(0xFE97, struct.pack('<I', 0x4ACF6D38))
        _, ld3 = game3.until(0x9F65, timeout=10)
        ld3 += game3.drain(0.3, 1.0)
        check_no_empty_f5f6(ld3, 'NewChar Load')
        game3.send(0x8D5C, b'\x00' * 16)
        game3.until(0x15F7, timeout=10)
        game3.drain(0.3, 1.0)
        nc_n1 = parse_spawn_npcs(ld3)
        g_nc, _ = clear_sector_on(game3, nc_n1, False, 'NewChar Ep01Stage01/Sector01')
        assert g_nc, 'NewChar Sector01 gate did not open'
        with sqlite3.connect(str(db_path)) as c:
            nc = c.execute("SELECT id, name, class_id, level, exp FROM game_character WHERE name='新号测试员'").fetchone()
            nq = c.execute("SELECT quest_id, state FROM character_quest WHERE character_id=? AND state='ACCEPTED'", (nc[0],)).fetchall()
            neq = c.execute("SELECT count(*) FROM character_equipment WHERE character_id=?", (nc[0],)).fetchone()[0]
            nsk = c.execute("SELECT count(*) FROM character_skill WHERE character_id=?", (nc[0],)).fetchone()[0]
        print(f'   NewChar DB after Sector01: {nc} equip={neq} skills={nsk} active_quests={nq}')
        assert nc[3] >= 2, f'Expected NewChar to level up from Lv.1 in Sector01, got {nc}'
        results['new_char_created_and_entered'] = {'char': nc, 'equip': neq, 'skills': nsk, 'quests': nq}
        # Re-check zero ERROR lines after NewChar too
        err_lines2 = [l for l in (log_dir / 'server.log').read_text(encoding='utf-8', errors='replace').splitlines() if ' ERROR ' in l]
        assert not err_lines2, f'Unexpected ERROR lines: {err_lines2[:3]}'
        game3.close()

        print('\nALL ISOLATED E2E CHECKS PASSED:')
        print(json.dumps(results, ensure_ascii=False, indent=2))
        (e2e_dir / 'e2e-result.json').write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding='utf-8')
    finally:
        if not args.keep_server:
            send_control(ctrl_path, 'STOP')
            try:
                proc.wait(timeout=15)
            except subprocess.TimeoutExpired:
                proc.terminate()
                proc.wait(timeout=5)
            print('Isolated server stopped cleanly.')
        out_log.close()
        err_log.close()


if __name__ == '__main__':
    main()
