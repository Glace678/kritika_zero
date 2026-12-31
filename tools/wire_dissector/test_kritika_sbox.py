# 【模块职责】在真实 Lua 虚拟机内挂载 Wireshark API 桩，端到端自测 kritika_sbox.lua 解析器。
# 【上游入口与下游输出】加载 tools/wire_dissector/kritika_sbox.lua 与 server-source/src/main/resources/opcodes.csv，输出覆盖率、容器渲染与吞吐报告。
# 【线程模型与不变量】单线程只读测试，不修改任何仓库源文件；全部 1,614 条目与 18 组碰撞须达到 100% 命中。
# 【安全修改指南】新增协议字段或容器规则时同步补充断言，禁止删减既有回归用例。

#!/usr/bin/env python3
"""End-to-end Lua VM test suite for tools/wire_dissector/kritika_sbox.lua."""

from __future__ import annotations

from collections import defaultdict
from pathlib import Path
import struct
import sys
import tempfile
import time

from lupa import LuaRuntime

REPO_ROOT = Path(__file__).resolve().parents[2]
LUA_SCRIPT = Path(__file__).resolve().parent / "kritika_sbox.lua"
OPCODES_CSV = REPO_ROOT / "server-source" / "src" / "main" / "resources" / "opcodes.csv"

WIRESHARK_MOCK_LUA = r"""
base = { DEC = 1, HEX = 2, OCT = 3, NONE = 0 }
DESEGMENT_ONE_MORE_SEGMENT = -1

_mock_registered_ports = {}
_mock_dissector_table = {
    add = function(self, port, proto)
        _mock_registered_ports[port] = proto
    end,
    remove = function(self, port, proto)
        _mock_registered_ports[port] = nil
    end,
}

DissectorTable = {
    get = function(name)
        if name == "tcp.port" then
            return _mock_dissector_table
        end
        return nil
    end,
}

local function make_field(ftype)
    return function(abbr, label, display_base)
        return { abbr = abbr, label = label, ftype = ftype, display_base = display_base }
    end
end

ProtoField = {
    uint16 = make_field("uint16"),
    uint32 = make_field("uint32"),
    string = make_field("string"),
    bool = make_field("bool"),
    bytes = make_field("bytes"),
}

Pref = {
    string = function(label, default_val, desc)
        return default_val
    end,
}

function Proto(name, desc)
    return {
        name = name,
        description = desc,
        fields = {},
        prefs = {},
    }
end

local TvbRangeMT = {}
TvbRangeMT.__index = TvbRangeMT

function TvbRangeMT:len()
    return self._len
end

function TvbRangeMT:uint()
    local val = 0
    for i = 0, self._len - 1 do
        val = val * 256 + string.byte(self._data, self._off + i + 1)
    end
    return val
end

function TvbRangeMT:le_uint()
    local val = 0
    local mult = 1
    for i = 0, self._len - 1 do
        val = val + string.byte(self._data, self._off + i + 1) * mult
        mult = mult * 256
    end
    return val
end

function TvbRangeMT:raw_hex()
    local hex = {}
    for i = 0, self._len - 1 do
        hex[#hex + 1] = string.format("%02x", string.byte(self._data, self._off + i + 1))
    end
    return table.concat(hex)
end

local TvbMT = {}
TvbMT.__index = TvbMT

function TvbMT:len()
    return #self._data
end

function TvbMT:__call(off, length)
    local actual_len = length or (#self._data - off)
    return setmetatable({ _data = self._data, _off = off, _len = actual_len }, TvbRangeMT)
end

function _mock_make_tvb(raw_str)
    return setmetatable({ _data = raw_str }, TvbMT)
end

local TreeMT = {}
TreeMT.__index = TreeMT

local function new_tree_node(abbr, value, text, raw_hex)
    return setmetatable({
        abbr = abbr,
        value = value,
        text = text or "",
        raw_hex = raw_hex,
        children = {},
    }, TreeMT)
end

function TreeMT:append_text(extra)
    self.text = self.text .. tostring(extra)
    return self
end

function TreeMT:add(field_or_proto, tvbrange, value)
    local abbr = field_or_proto.abbr or field_or_proto.name
    local actual_val = value
    local raw = nil
    if tvbrange and type(tvbrange) == "table" and tvbrange.raw_hex then
        raw = tvbrange:raw_hex()
        if actual_val == nil then
            if field_or_proto.ftype == "uint16" or field_or_proto.ftype == "uint32" then
                actual_val = tvbrange:uint()
            else
                actual_val = raw
            end
        end
    end
    local node = new_tree_node(abbr, actual_val, tostring(actual_val or ""), raw)
    self.children[#self.children + 1] = node
    return node
end

function TreeMT:add_le(field, tvbrange, value)
    local actual_val = value
    local raw = nil
    if tvbrange and type(tvbrange) == "table" and tvbrange.le_uint then
        raw = tvbrange:raw_hex()
        if actual_val == nil then
            actual_val = tvbrange:le_uint()
        end
    end
    local node = new_tree_node(field.abbr, actual_val, tostring(actual_val or ""), raw)
    self.children[#self.children + 1] = node
    return node
end

function _mock_make_tree()
    return new_tree_node("root", nil, "root", nil)
end

function _mock_make_pinfo(src, src_port, dst, dst_port)
    return {
        src = src,
        src_port = src_port,
        dst = dst,
        dst_port = dst_port,
        cols = { protocol = "", info = "" },
        desegment_len = 0,
        desegment_offset = 0,
    }
end
"""


def build_frame(stream_hash: int, opcode: int, payload: bytes = b"") -> bytes:
    total_len = 6 + len(payload)
    return struct.pack("<HHH", total_len, stream_hash, opcode) + payload


def flatten_tree(node) -> list[dict]:
    items = []
    children = node["children"]
    for idx in range(1, len(children) + 1):
        child = children[idx]
        raw_hex = child["raw_hex"]
        items.append({
            "abbr": child["abbr"],
            "value": child["value"],
            "text": child["text"],
            "raw_bytes": bytes.fromhex(raw_hex) if raw_hex else None,
            "node": child,
        })
        items.extend(flatten_tree(child))
    return items


def find_fields(flat_items: list[dict], abbr: str) -> list[dict]:
    return [item for item in flat_items if item["abbr"] == abbr]


def load_reference_csv() -> tuple[list[tuple[int, str, str]], dict, dict]:
    rows = []
    by_dir_op: dict[tuple[str, int], list[str]] = defaultdict(list)
    by_op: dict[int, list[tuple[str, str]]] = defaultdict(list)
    with OPCODES_CSV.open("r", encoding="utf-8") as handle:
        for raw_line in handle:
            line = raw_line.strip()
            if not line or line.startswith("#"):
                continue
            parts = [part.strip() for part in line.split(",", 4)]
            opcode = int(parts[0], 0)
            name = parts[1]
            direction = parts[2].upper()
            rows.append((opcode, direction, name))
            by_dir_op[(direction, opcode)].append(name)
            by_op[opcode].append((direction, name))
    return rows, by_dir_op, by_op


def dissect_packet(lua: LuaRuntime, exports, payload: bytes, src_port: int, dst_port: int,
                   src_ip: str = "10.0.0.2", dst_ip: str = "10.0.0.1"):
    tvb = lua.globals()._mock_make_tvb(payload)
    pinfo = lua.globals()._mock_make_pinfo(src_ip, src_port, dst_ip, dst_port)
    tree = lua.globals()._mock_make_tree()
    consumed = exports["proto"]["dissector"](tvb, pinfo, tree)
    return consumed, pinfo, tree, flatten_tree(tree)


def test_catalog_and_collisions(exports, rows, by_dir_op, by_op):
    meta = exports["get_catalog_meta"]()
    assert meta["total_rows"] == 1614, f"Expected 1614 rows, got {meta['total_rows']}"
    assert meta["s2c_rows"] == 911, f"Expected 911 S2C rows, got {meta['s2c_rows']}"
    assert meta["c2s_rows"] == 703, f"Expected 703 C2S rows, got {meta['c2s_rows']}"
    assert meta["unique_opcodes"] == 1596, f"Expected 1596 unique opcodes, got {meta['unique_opcodes']}"
    assert meta["cross_dir_collisions"] == 8, f"Expected 8 cross-dir collisions, got {meta['cross_dir_collisions']}"
    assert meta["same_dir_collisions"] == 10, f"Expected 10 same-dir collisions, got {meta['same_dir_collisions']}"

    lookup = exports["lookup_opcode"]
    hits = 0
    for opcode, direction, name in rows:
        entry = lookup(direction, opcode)
        lua_names = [entry["names"][i] for i in range(1, len(entry["names"]) + 1)]
        assert name in lua_names, f"Missing {name} for ({direction}, 0x{opcode:04X})"
        hits += 1
    assert hits == 1614

    cross_ops = [op for op, items in by_op.items() if len({d for d, _ in items}) > 1]
    assert len(cross_ops) == 8
    for op in cross_ops:
        s2c_entry = lookup("S2C", op)
        c2s_entry = lookup("C2S", op)
        assert not s2c_entry["collision"], f"Cross-dir S2C 0x{op:04X} should not collide"
        assert not c2s_entry["collision"], f"Cross-dir C2S 0x{op:04X} should not collide"
        assert s2c_entry["primary"] != c2s_entry["primary"]

    same_ops = [(d, op, names) for (d, op), names in by_dir_op.items() if len(names) > 1]
    assert len(same_ops) == 10
    for direction, op, expected_names in same_ops:
        entry = lookup(direction, op)
        assert entry["collision"] is True, f"Same-dir {direction}:0x{op:04X} must flag collision"
        for expected in expected_names:
            assert expected in entry["display"]
            assert expected in entry["aliases"]

    for direction in ("C2S", "S2C"):
        hb = lookup(direction, 0x0237)
        assert hb["primary"] == "Heartbeat"
        assert hb["builtin"] == "builtin_heartbeat"


def test_frame_rendering(lua: LuaRuntime, exports):
    # 1. Cross-direction 0x021F on 0x55E0 NetStream
    net_frame = build_frame(0x55E0, 0x021F, b"\xDE\xAD\xBE\xEF")
    _, pinfo_c2s, _, flat_c2s = dissect_packet(lua, exports, net_frame, 51234, 23331)
    assert pinfo_c2s["cols"]["protocol"] == "KRITIKA"
    assert "[C2S]" in pinfo_c2s["cols"]["info"]
    assert "ReceiveSiegeReward" in pinfo_c2s["cols"]["info"]
    assert "(0x021F, 10B, NetStream)" in pinfo_c2s["cols"]["info"]
    assert find_fields(flat_c2s, "kritika.opcode_collision")[0]["value"] is False
    assert find_fields(flat_c2s, "kritika.payload")[0]["raw_bytes"] == b"\xDE\xAD\xBE\xEF"

    _, pinfo_s2c, _, _ = dissect_packet(lua, exports, net_frame, 23331, 51234)
    assert "[S2C]" in pinfo_s2c["cols"]["info"]
    assert "LicenseSet" in pinfo_s2c["cols"]["info"]

    # 2. Same-direction collisions C2S:0x06D8 and S2C:0x3DD6
    c2s_col_frame = build_frame(0x55E0, 0x06D8, b"\x01\x02")
    _, pinfo_col, _, flat_col = dissect_packet(lua, exports, c2s_col_frame, 51234, 23332)
    assert "RequestPlayingAttendRoulette | " in pinfo_col["cols"]["info"]
    assert "BestFriendRequestCancel" in pinfo_col["cols"]["info"]
    assert find_fields(flat_col, "kritika.opcode_collision")[0]["value"] is True
    assert "[collision=true]" in find_fields(flat_col, "kritika.opcode_name")[0]["text"]
    assert "(collision=true)" in find_fields(flat_col, "kritika.opcode_aliases")[0]["text"]

    s2c_col_frame = build_frame(0x55E0, 0x3DD6, b"\x03\x04")
    _, pinfo_scol, _, flat_scol = dissect_packet(lua, exports, s2c_col_frame, 23333, 51234)
    assert "BreakMentorAgreeRequest | " in pinfo_scol["cols"]["info"]
    assert "SetLeader" in pinfo_scol["cols"]["info"]
    assert find_fields(flat_scol, "kritika.opcode_collision")[0]["value"] is True

    # 3. Heartbeat 0x73DE + 0x0237
    hb_frame = build_frame(0x73DE, 0x0237)
    _, pinfo_hb, _, flat_hb = dissect_packet(lua, exports, hb_frame, 51234, 23331)
    assert pinfo_hb["cols"]["info"] == "[C2S] Heartbeat (0x0237, 6B, CompressedNetStream)"
    assert find_fields(flat_hb, "kritika.is_heartbeat")[0]["value"] is True
    assert "[builtin_heartbeat]" in find_fields(flat_hb, "kritika.opcode_name")[0]["text"]

    # 4. 0x73DE embedded 0xE0 0x55 container unwrap
    embedded = b"\x00\x00" + b"\xE0\x55" + struct.pack("<H", 0x021F) + b"\xAA\xBB\xCC"
    cont_frame = build_frame(0x73DE, 0x0001, embedded)
    _, _, _, flat_cont = dissect_packet(lua, exports, cont_frame, 23331, 51234)
    assert find_fields(flat_cont, "kritika.is_heartbeat")[0]["value"] is False
    assert find_fields(flat_cont, "kritika.inner_opcode")[0]["value"] == 0x021F
    assert "LicenseSet" in find_fields(flat_cont, "kritika.inner_opcode_name")[0]["value"]
    assert find_fields(flat_cont, "kritika.payload")[0]["raw_bytes"] == b"\xAA\xBB\xCC"

    # 5. 0x73DE LZMA 5-byte properties header (0x5D -> lc=3, lp=0, pb=2, dictSize=65536)
    lzma_payload = struct.pack("<BI", 0x5D, 65536) + b"\x00\x11\x22\x33"
    lzma_frame = build_frame(0x73DE, 0x0002, lzma_payload)
    _, _, _, flat_lzma = dissect_packet(lua, exports, lzma_frame, 23331, 51234)
    assert find_fields(flat_lzma, "kritika.is_lzma")[0]["value"] is True
    lzma_desc = find_fields(flat_lzma, "kritika.lzma_props")[0]["value"]
    assert "LZMA Compressed (lc=3, lp=0, pb=2, dictSize=65536)" == lzma_desc

    # Invalid LZMA header (propsByte=225) must not set is_lzma
    non_lzma = build_frame(0x73DE, 0x0002, struct.pack("<BI", 225, 65536) + b"\x01")
    _, _, _, flat_non_lzma = dissect_packet(lua, exports, non_lzma, 23331, 51234)
    assert find_fields(flat_non_lzma, "kritika.is_lzma")[0]["value"] is False

    # 6. 0xFCAA AdditionalHeaderNetStream
    add_frame = build_frame(0xFCAA, 0x0462, b"\x10\x20\x30\x40\x50")
    _, pinfo_add, _, flat_add = dissect_packet(lua, exports, add_frame, 23331, 51234)
    assert "AdditionalHeaderNetStream" in pinfo_add["cols"]["info"]
    assert find_fields(flat_add, "kritika.stream_type")[0]["value"] == "AdditionalHeaderNetStream"
    assert find_fields(flat_add, "kritika.payload")[0]["raw_bytes"] == b"\x10\x20\x30\x40\x50"


def test_sticky_desegment_and_custom_port(lua: LuaRuntime, exports):
    sticky = (
        build_frame(0x55E0, 0x0462, b"\x01")
        + build_frame(0x73DE, 0x0237)
        + build_frame(0xFCAA, 0x021F, b"\x09\x08")
    )
    consumed, pinfo_sticky, _, _ = dissect_packet(lua, exports, sticky, 23331, 51234)
    assert consumed == len(sticky)
    assert pinfo_sticky["cols"]["info"].count(" ; ") == 2

    truncated = build_frame(0x55E0, 0x0462, b"\x01\x02\x03\x04")[:-2]
    _, pinfo_trunc, _, _ = dissect_packet(lua, exports, truncated, 23331, 51234)
    assert pinfo_trunc["desegment_len"] == 2
    assert pinfo_trunc["desegment_offset"] == 0

    # Custom port fallback via WhoAreYou (0x945D)
    exports["proto"]["init"]()
    who_frame = build_frame(0x55E0, 0x945D, b"\x01\x00")
    _, pinfo_who, _, _ = dissect_packet(lua, exports, who_frame, 39999, 55555, "10.9.0.1", "10.9.0.2")
    assert "[S2C]" in pinfo_who["cols"]["info"]
    assert "WhoAreYou" in pinfo_who["cols"]["info"]

    followup = build_frame(0x55E0, 0x021F, b"\xAA")
    _, pinfo_fu, _, _ = dissect_packet(lua, exports, followup, 55555, 39999, "10.9.0.2", "10.9.0.1")
    assert "[C2S]" in pinfo_fu["cols"]["info"]
    assert "ReceiveSiegeReward" in pinfo_fu["cols"]["info"]


def test_alt_csv_and_throughput(lua: LuaRuntime, exports):
    with tempfile.NamedTemporaryFile("w", suffix=".csv", delete=False, encoding="utf-8") as tmp:
        tmp.write("# alt format\n")
        tmp.write("543,C2S,Alt::C2S::Msg\n")
        tmp.write("543,S2C,Alt::S2C::Msg\n")
        tmp_path = Path(tmp.name)
    try:
        exports["proto"]["prefs"]["opcodes_csv_path"] = str(tmp_path)
        exports["proto"]["prefs_changed"]()
        assert exports["lookup_opcode"]("C2S", 543)["primary"] == "Alt::C2S::Msg"
        assert exports["lookup_opcode"]("S2C", 543)["primary"] == "Alt::S2C::Msg"
        assert exports["lookup_opcode"]("C2S", 0x0237)["primary"] == "Heartbeat"
    finally:
        tmp_path.unlink(missing_ok=True)
        exports["proto"]["prefs"]["opcodes_csv_path"] = ""
        exports["proto"]["prefs_changed"]()

    bench_fn = lua.eval("""
        function(lookup)
            local ops = { 0x0002, 0x021F, 0x06D8, 0x3DD6, 0x0237, 0x945D }
            local dirs = { "S2C", "C2S", "C2S", "S2C", "C2S", "S2C" }
            local count = 0
            for i = 1, 100000 do
                local idx = (i % 6) + 1
                local e = lookup(dirs[idx], ops[idx])
                if e.primary then count = count + 1 end
            end
            return count
        end
    """)
    t0 = time.perf_counter()
    count = bench_fn(exports["lookup_opcode"])
    elapsed = time.perf_counter() - t0
    rate = count / elapsed
    assert count == 100000
    assert rate >= 50000, f"Throughput {rate:.0f} lookups/sec below 50,000 target"
    return rate


def main() -> int:
    rows, by_dir_op, by_op = load_reference_csv()
    lua = LuaRuntime(unpack_returned_tuples=True)
    lua.execute(WIRESHARK_MOCK_LUA)
    exports = lua.globals().dofile(str(LUA_SCRIPT))

    test_catalog_and_collisions(exports, rows, by_dir_op, by_op)
    test_frame_rendering(lua, exports)
    test_sticky_desegment_and_custom_port(lua, exports)
    rate = test_alt_csv_and_throughput(lua, exports)

    print(
        f"PASS: 1614/1614 opcodes (100.0%), 8 cross-dir + 10 same-dir collisions, "
        f"heartbeat 0x0237, 0x55E0/0x73DE(container+LZMA)/0xFCAA, sticky/custom-port, "
        f"O(1) lookup rate={rate:,.0f}/s"
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
