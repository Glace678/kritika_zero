"""Build a reversible AS2 root-state probe as a loose Main.swf overlay."""

import argparse
import struct
import zlib
from pathlib import Path


def action(code, payload=b""):
    return bytes([code]) + (struct.pack("<H", len(payload)) + payload if code >= 0x80 else b"")


def push(value):
    if isinstance(value, str):
        data = b"\0" + value.encode("ascii") + b"\0"
    elif isinstance(value, bool):
        data = b"\x05" + bytes([value])
    else:
        data = b"\x07" + struct.pack("<i", value)
    return action(0x96, data)


def root():
    return push("_root") + action(0x1C)


def member(name):
    return root() + push(name) + action(0x4E)


def setmember(name, value):
    return root() + push(name) + push(value) + action(0x4F)


def tag(code, data):
    return (
        struct.pack("<H", (code << 6) | min(len(data), 63))
        + (struct.pack("<I", len(data)) if len(data) >= 63 else b"")
        + data
    )


p = argparse.ArgumentParser()
p.add_argument("--force-visible", action="store_true")
a = p.parse_args()
client = Path(__file__).resolve().parents[3]
source = client.parent / "Resource/AppleMain/UI2/Main.swf"
swf = source.read_bytes()
body = zlib.decompress(swf[8:]) if swf[:3] == b"CWS" else swf[8:]
assert len(body) + 8 == struct.unpack_from("<I", swf, 4)[0]
rect_size = (5 + 4 * (body[0] >> 3) + 7) // 8
pos = rect_size + 4
while pos + 2 <= len(body):
    short = struct.unpack_from("<H", body, pos)[0]
    code, size = short >> 6, short & 63
    if code == 1:
        break
    pos += 2
    if size == 63:
        size = struct.unpack_from("<I", body, pos)[0]
        pos += 4
    pos += size
assert code == 1
callback = b""
if a.force_visible:
    callback += setmember("_visible", True) + setmember("_alpha", 100)
for field in ["_visible", "_alpha", "_x", "_y", "_xscale", "_yscale", "_width", "_height"]:
    callback += push("CODEX_ROOT " + field + "=") + member(field) + action(0x21) + action(0x26)
# DefineFunction's action length excludes its owned bytecode body.
# https://open-flash.github.io/documentation/avm1/actions/define-function/
function = action(0x9B, b"__codexProbe\0" + struct.pack("<HH", 0, len(callback))) + callback
# CallFunction pops function name, count, then arguments in reverse order.
schedule = (
    push(1000)
    + push("__codexProbe")
    + action(0x1C)
    + push(2)
    + push("setInterval")
    + action(0x3D)
    + action(0x17)
)
immediate = push(0) + push("__codexProbe") + action(0x3D) + action(0x17)
script = push("CODEX_PROBE_LOADED") + action(0x26) + function + immediate + schedule + b"\0"
body = body[:pos] + tag(12, script) + body[pos:]
result = b"CWS" + swf[3:4] + struct.pack("<I", len(body) + 8) + zlib.compress(body)
overlay = client / "playtest/ui-overlay"
overlay.mkdir(exist_ok=True, parents=True)
(overlay / "Main.swf").write_bytes(result)
print("Created independent Main.swf overlay with root probe, force=" + str(a.force_visible))
