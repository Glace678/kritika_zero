"""Read-only compatibility evidence for the owner's pinned offline x86 build.
No packet generator, client patching, runtime hooks or network access. Writes only CSV/JSON.
Usage: python native_receivers.py --client /path/JFZR.exe --schedule scheduled-frames.tsv --catalog opcodes.csv --out /path/report.json
Requires local capstone and pefile. An unresolved pointer is reported, not guessed.
"""

import argparse, collections, csv, hashlib, json, pathlib, re, struct
import pefile
from capstone import Cs, CS_ARCH_X86, CS_MODE_32


def _make_callback_arg(origin, body, md, valid):
    def callback_arg(site):
        # Standard compiler registration sequence: push <text callback>; push <this>;
        # mov ecx,<system>; call <exact binder>. No fallback to a nearby arbitrary constant.
        k = site - origin
        for delta in range(7, 68):
            start = k - delta
            if body[start : start + 1] != b"\x68":
                continue
            ops = list(md.disasm(body[start : k + 5], origin + start))
            if not ops or ops[-1].address != site or ops[-1].mnemonic != "call":
                continue
            imm = struct.unpack_from("<I", body, start + 1)[0]
            if not valid(imm) or len(ops) < 3:
                continue
            rest = ops[1:-1]
            # Optimized builds schedule harmless moves and XORs around the session operand.
            pushes = [o for o in rest if o.mnemonic == "push"]
            if (
                len(pushes) == 1
                and pushes[0].op_str in ("eax", "ebx", "ecx", "edx", "esi", "edi", "ebp")
                and all(
                    o.mnemonic == "push"
                    or (
                        o.mnemonic in ("mov", "lea", "xor", "test")
                        and o.op_str.split(",")[0] not in ("esp", "sp")
                    )
                    for o in rest
                )
            ):
                return imm
        # MSVC member pointers may be registered as [adjustment=0, method, instance].
        # Follow the same register value into the exact argument, without scanning
        # backwards for an arbitrary function-shaped immediate.
        for delta in range(9, 20):
            start = k - delta
            if not (0xB8 <= body[start] <= 0xBF):
                continue
            ops = list(md.disasm(body[start : k + 5], origin + start))
            if (
                len(ops) != 5
                or ops[-1].address != site
                or [x.mnemonic for x in ops] != ["mov", "push", "push", "mov", "call"]
            ):
                continue
            reg = ops[0].op_str.split(",")[0]
            session = ops[2].op_str
            imm = struct.unpack_from("<I", body, start + 1)[0]
            if (
                valid(imm)
                and ops[1].op_str == reg
                and session in ("eax", "ecx", "edx", "ebx", "esi", "edi", "ebp")
                and ops[3].op_str == "ecx, " + session
            ):
                return imm
        return None

    return callback_arg


def _format_wire_row(value, digest, origin, i, j, op_fn):
    hx = lambda x: f"0x{x:08X}"
    return dict(
        native_opcode=f"0x{value & 0xFFFF:04X}",
        digest=digest,
        digest_initializer=hx(origin + i),
        opcode_initializer=hx(origin + j),
        opcode_accessor=hx(op_fn),
    )


def _make_wire_identity(valid, pe, base, refs, body, origin):
    def wire_identity(vtable):
        # Link the class's two virtual accessors to their own CRT initializers. A
        # class-name MD5 in the CSV can be a different build's value.
        u32 = lambda va: struct.unpack_from("<I", pe.get_data(va - base, 4))[0]
        name_fn, op_fn = u32(vtable + 12), u32(vtable + 16)
        if not valid(name_fn) or not valid(op_fn):
            return None
        n = pe.get_data(name_fn - base, 6)
        h = pe.get_data(op_fn - base, 7)
        if n[0:1] != b"\xa1" or n[-1:] != b"\xc3" or h[:2] != b"\x66\xa1" or h[-1:] != b"\xc3":
            return None
        ng = struct.unpack_from("<I", n, 1)[0]
        og = struct.unpack_from("<I", h, 2)[0]
        for nw in refs(body, ng):
            i = nw - 18
            if i < 0:
                continue
            code = body[i : i + 24]
            if not (
                code[0] == 0x68
                and code[5] == 0xE8
                and code[10:12] == b"\x8b\xc8"
                and code[12] == 0xE8
                and code[17] == 0xA3
                and code[22] == 0xC3
            ):
                continue
            hptr = struct.unpack_from("<I", code, 1)[0]
            raw = pe.get_data(hptr - base, 66)
            try:
                digest = raw[:64].decode("utf-16le")
            except UnicodeDecodeError:
                continue
            if not re.fullmatch("[0-9a-f]{32}", digest) or raw[64:] != b"\0\0":
                continue
            for ow in refs(body, og):
                j = ow - 20
                if j < 0:
                    continue
                seq = body[j : j + 25]
                if not (
                    seq[0] == 0xA1
                    and struct.unpack_from("<I", seq, 1)[0] == ng
                    and seq[5:7] == b"\x50\xe8"
                    and seq[11:13] == b"\x8b\xc8"
                    and seq[13] == 0xE8
                    and seq[18:20] == b"\x66\xa3"
                    and seq[24] == 0xC3
                ):
                    continue
                value = 0
                for ch in digest:
                    value = (value * 31 + ord(ch) % 31) % 64000000
                return _format_wire_row(value, digest, origin, i, j, op_fn)
        return None

    return wire_identity


def _make_packet(image, vtables, callers, refs, body, func, origin, incoming, callback_arg):
    def add_outer_rows(outer, bindings):
        if outer:
            for regsite in incoming[outer]:
                cb = callback_arg(regsite)
                if cb:
                    bindings.add((cb, regsite))

    def collect_rows(inner):
        bindings = set()
        if inner:
            for site in incoming[inner]:
                cb = callback_arg(site)
                if cb:
                    bindings.add((cb, site))
                else:
                    outer = func(site)
                    add_outer_rows(outer, bindings)
        return bindings

    def packet(name):
        token = b"@".join(x.encode() for x in reversed(name.split("::"))) + b"@@"
        td = image.find(b".?AU" + token + b"\0")
        data = list(vtables(td)) if td >= 0 else []
        vt = {(v, fs[0], fs[1]) for v, fs in data}
        bound = []
        missing = 0
        for at, t in callers:
            if not t.startswith(b".?AV?$Caller@U" + token):
                continue
            for v, methods in vtables(at):
                for k in refs(body, v):
                    if k < 2 or body[k - 2] != 0xC7 or body[k - 1] > 7:
                        continue
                    inner = func(origin + k - 2)
                    bindings = collect_rows(inner)
                    if bindings:
                        bound.extend(bindings)
                    else:
                        missing += 1
        return sorted(vt), sorted(set(bound)), missing

    return packet


def index(image):
    pe = pefile.PE(data=image, fast_load=True)
    base = pe.OPTIONAL_HEADER.ImageBase
    if pe.FILE_HEADER.Machine != 0x14C:
        raise ValueError("Expected an x86 PE")
    code = next(s for s in pe.sections if s.Name.rstrip(b"\0") == b".text")
    origin = base + code.VirtualAddress
    body = code.get_data()
    end = origin + len(body)
    md = Cs(CS_ARCH_X86, CS_MODE_32)
    valid = lambda a: origin <= a < end
    va = lambda p: base + pe.get_rva_from_offset(p)

    def refs(data, pointer):
        needle = struct.pack("<I", pointer)
        i = 0
        while (i := data.find(needle, i)) >= 0:
            yield i
            i += 1

    def vtables(offset):
        td = va(offset - 8)
        for ptr in refs(image, td):
            if ptr < 12 or image[ptr - 12 : ptr] != bytes(12):
                continue
            for col in refs(image, va(ptr - 12)):
                if col % 4 != 0:
                    continue
                fn = struct.unpack_from("<III", image, col + 4)
                if all(map(valid, fn)):
                    yield va(col + 4), fn

    incoming = collections.defaultdict(list)
    for hit in re.finditer(b"\xe8", body):
        k = hit.start()
        if k + 5 > len(body):
            continue
        target = origin + k + 5 + struct.unpack_from("<i", body, k + 1)[0]
        if valid(target):
            incoming[target].append(origin + k)

    def func(site):
        # Only accept a frame start that is also the target of an actual direct call.
        i = site - origin
        j = body.rfind(b"\x55\x8b\xec", max(0, i - 16000), i + 1)
        return origin + j if j >= 0 and origin + j in incoming else None

    callback_arg = _make_callback_arg(origin, body, md, valid)
    wire_identity = _make_wire_identity(valid, pe, base, refs, body, origin)

    callers = [
        (x.start(), x.group().split(b"\0")[0])
        for x in re.finditer(rb"\.\?AV\?\$Caller@U[ -~]{6,360}\x00", image)
    ]

    packet = _make_packet(image, vtables, callers, refs, body, func, origin, incoming, callback_arg)

    return packet, wire_identity


def _write_verified_rows(out, a, raw):
    for row in out:
        if not any(
            v["wire_identity"] and v["wire_identity"]["native_opcode"] == row["opcode"]
            for v in row["vtable_io"]
        ):
            raise ValueError("Pinned client wire identity differs for " + row["native_class"])
    a.out.write_text(
        json.dumps(
            {
                "sha256": hashlib.sha256(raw).hexdigest(),
                "scope": "Offline RTTI and call-site anchors; not live per-field semantics.",
                "packets": out,
            },
            indent=2,
        )
        + "\n"
    )


def main():
    p = argparse.ArgumentParser()
    for key in ("client", "schedule", "catalog", "out"):
        p.add_argument("--" + key, required=True, type=pathlib.Path)
    a = p.parse_args()
    raw = a.client.read_bytes()
    scan, wire = index(raw)
    names = collections.defaultdict(list)
    for row in csv.DictReader(a.schedule.open(encoding="utf8"), delimiter="\t"):
        if "values require business review" in row["catalog_route"] or "Track 4" in row["catalog_route"]:
            names[row["opcode"], row["declared_class"]].append(int(row["reference"]))
    if sum(map(len, names.values())) != 99:
        raise SystemExit("Expected the 99 original schedule positions")
    with a.catalog.open(encoding="utf-8-sig") as f:
        for row in csv.reader(f):
            if len(row) < 2 or row[0] not in {
                "0x3BB9",
                "0xF8F0",
                "0xF395",
                "0xFE35",
                "0xBBC1",
                "0xFEDA",
                "0x0138",
                "0x2465",
                "0x1AA5",
                "0x04B2",
                "0x419F",
                "0xE9FA",
                "0x187B",
                "0x3725",
            }:
                continue
            names.setdefault((row[0], row[1]), [])
    names.setdefault(("0x6D54", "Apple::Protocol::FromServer::StageSystem::CreateNpc"), [])
    names.setdefault(("0x1DD9", "Apple::Protocol::FromServer::StageSystem::CreatePlayer"), [])
    out = []
    hx = lambda a: f"0x{a:08X}"
    for (op, n), refs in sorted(names.items()):
        v, cb, un = scan(n)
        out.append(
            dict(
                opcode=op,
                native_class=n,
                schedule_positions=refs,
                vtable_io=[
                    dict(vtable=hx(t), writer=hx(w), reader=hx(r), wire_identity=wire(t))
                    for t, w, r in v
                ],
                callback_registrations=[dict(handler=hx(c), registration=hx(p)) for c, p in cb],
                unresolved_registrations=un,
            )
        )
    _write_verified_rows(out, a, raw)


if __name__ == "__main__":
    main()
