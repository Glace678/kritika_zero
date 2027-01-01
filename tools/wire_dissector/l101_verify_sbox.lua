-- 【模块职责】L101 统一解析器独立 Lua 5.3 / LuaJIT 黄金校验、状态机自测与单核吞吐基准脚本。
-- 【上游入口与下游输出】加载同目录 l101_kritika_sbox.lua，校验 S-box 互逆、1614 条 Opcode、中段解密、重访确定性与 >=50k 帧/秒吞吐。
-- 【线程模型与不变量】单线程确定性运行，不修改仓库任何文件；支持通过参数传入 Java 生成的黄金向量文件。
-- 【安全修改指南】运行 `lua5.3 tools/wire_dissector/l101_verify_sbox.lua` 与 `luajit tools/wire_dissector/l101_verify_sbox.lua`。

local script_dir = debug.getinfo(1, "S").source:sub(2):match("^(.*)[/\\][^/\\]+$") or "."
local sbox = dofile(script_dir .. "/l101_kritika_sbox.lua")

local function hex_to_bin(hex)
  return (hex:gsub("%x%x", function(cc)
    return string.char(tonumber(cc, 16))
  end))
end

local function bin_to_hex(bin)
  local out = {}
  for i = 1, #bin do
    out[i] = string.format("%02x", string.byte(bin, i))
  end
  return table.concat(out)
end

local function assert_eq(actual, expected, label)
  if actual ~= expected then
    error(string.format("FAIL [%s]: expected=%s actual=%s",
      label, tostring(expected), tostring(actual)), 2)
  end
end

local function pack_u16_le(v)
  return string.char(v % 256, math.floor(v / 256) % 256)
end

local function pack_u32_le(v)
  local u = v % 4294967296
  return string.char(
    u % 256,
    math.floor(u / 256) % 256,
    math.floor(u / 65536) % 256,
    math.floor(u / 16777216) % 256
  )
end

local function build_frame(stream_hash, opcode, payload)
  local body = payload or ""
  local total_len = 6 + #body
  return pack_u16_le(total_len) .. pack_u16_le(stream_hash) .. pack_u16_le(opcode) .. body
end

-- 0. Verify unified pure-Lua export contract
local required_exports = {
  "resolve_sbox_path",
  "load_sbox_file",
  "new_cipher",
  "decrypt_frame",
  "parse_who_are_you",
  "inspect_container_73de",
  "load_opcode_catalog",
  "lookup_opcode",
}
for i = 1, #required_exports do
  local sym = required_exports[i]
  assert(type(sbox[sym]) == "function", "Missing required export function: " .. sym)
end

-- 1. Load sbox_decode.bin & sbox_encode.bin via auto-discovery
local dec_path = sbox.resolve_sbox_path("", script_dir)
local dec_tbl, dec_err = sbox.load_sbox_file(dec_path)
assert(dec_tbl, "Failed to load sbox_decode.bin: " .. tostring(dec_err))

local enc_path = dec_path:gsub("sbox_decode%.bin$", "sbox_encode.bin")
local enc_tbl, enc_err = sbox.load_sbox_file(enc_path)
assert(enc_tbl, "Failed to load sbox_encode.bin: " .. tostring(enc_err))

-- 2. Verify sbox_encode + sbox_decode are strict 65536/65536 inverses
--    and confirm sbox_encode is non-involutive (1024 self-inverse entries)
local inverse_ok = 0
local self_inv = 0
for row = 0, 255 do
  local base = row * 256
  for b = 0, 255 do
    local e = enc_tbl[base + b + 1]
    local d = dec_tbl[base + e + 1]
    if d == b then
      inverse_ok = inverse_ok + 1
    end
    if enc_tbl[base + e + 1] == b then
      self_inv = self_inv + 1
    end
  end
end
assert_eq(inverse_ok, 65536, "sbox_encode -> sbox_decode strict inverse")
assert_eq(self_inv, 1024, "sbox_encode non-involutive self-inverse count")

-- 3. Verify WhoAreYou 30-byte plaintext parsing
local who_gw = hex_to_bin("1e00e0555d9401000000f8f2f2f8f8f2f2f8f2f8d97698983fbf36444600")
local parsed = sbox.parse_who_are_you(who_gw)
assert(parsed, "parse_who_are_you must succeed for 30B Gateway handshake")
assert_eq(parsed.gst, 1, "WhoAreYou GST")
assert_eq(parsed.enc_key, 0xF8F2F2F8, "WhoAreYou EncKey")
assert_eq(parsed.dec_key, 0xF8F2F2F8, "WhoAreYou DecKey")
assert_eq(parsed.time_tag, 0xF8F2, "WhoAreYou ServerTime tag")
assert_eq(parsed.tail, 0x0046, "WhoAreYou tail")

-- 4. Verify 32-bit wraparound & roundtrip across 1,000 frames
local function verify_stream_roundtrip(key_init, frame_count, label)
  local enc_c = sbox.new_cipher(enc_tbl, key_init)
  local dec_c = sbox.new_cipher(dec_tbl, key_init)
  for f = 1, frame_count do
    local payload_len = 2 + (f % 120)
    local total_len = 4 + payload_len
    local bytes = {
      pack_u16_le(total_len),
      string.char(0xE0, 0x55),
    }
    for j = 1, payload_len do
      bytes[#bytes + 1] = string.char((f * 31 + j * 17) % 256)
    end
    local plain = table.concat(bytes)
    local wire = sbox.decrypt_frame(enc_c, plain)
    local recovered = sbox.decrypt_frame(dec_c, wire)
    assert_eq(recovered, plain, label .. " frame #" .. f)
  end
  assert_eq(dec_c.counter, enc_c.counter, label .. " final counter")
end

verify_stream_roundtrip(0xF8F2F2F8, 1000, "default-key-1000")
verify_stream_roundtrip(0xFFFFFFF0, 1000, "wraparound-u32-1000")
verify_stream_roundtrip(0x00000000, 200, "zero-key-200")

-- 5. Verify 0x73DE container inspection (heartbeat, inner 0x55E0, LZMA, raw)
local hb_frame = hex_to_bin("0600de733702")
assert_eq(sbox.inspect_container_73de(hb_frame).kind, "heartbeat", "0x73DE heartbeat")
local inner_frame = hex_to_bin("0e00de7301000000e0557856aabb")
local inner_info = sbox.inspect_container_73de(inner_frame)
assert_eq(inner_info.kind, "inner_netstream", "0x73DE inner_netstream")
assert_eq(inner_info.inner_opcode, 0x5678, "0x73DE inner opcode")
local lzma_frame = hex_to_bin("0d00de7301005d000004000000")
local lzma_info = sbox.inspect_container_73de(lzma_frame)
assert_eq(lzma_info.kind, "lzma_marker", "0x73DE lzma_marker")
assert_eq(lzma_info.lzma_offset, 6, "0x73DE lzma_offset")
assert(lzma_info.lzma and lzma_info.lzma.lc == 3 and lzma_info.lzma.pb == 2, "0x73DE LZMA props parsed")

-- 6. Verify opcodes.csv full catalog (1,614 rows + 18 collision groups + Heartbeat)
local ok_csv, csv_err = sbox.load_opcode_catalog("", script_dir)
assert(ok_csv, "Failed to load opcodes.csv: " .. tostring(csv_err))
local meta = sbox.get_catalog_meta()
assert_eq(meta.total_rows, 1614, "opcodes.csv total_rows")
assert_eq(meta.s2c_rows, 911, "opcodes.csv s2c_rows")
assert_eq(meta.c2s_rows, 703, "opcodes.csv c2s_rows")
assert_eq(meta.unique_opcodes, 1596, "opcodes.csv unique_opcodes")
assert_eq(meta.same_dir_collisions, 10, "opcodes.csv same_dir_collisions")
assert_eq(meta.cross_dir_collisions, 8, "opcodes.csv cross_dir_collisions")

local csv_fh = assert(io.open(meta.path, "rb"))
local csv_content = csv_fh:read("*a")
csv_fh:close()
local checked_rows = 0
local dir_op_names = { C2S = {}, S2C = {} }
local op_dirs = {}
for line in (csv_content .. "\n"):gmatch("([^\r\n]*)\r?\n") do
  local cleaned = line:gsub("^%s+", ""):gsub("%s+$", "")
  if cleaned ~= "" and cleaned:sub(1, 1) ~= "#" then
    local c1, c2, c3 = cleaned:match("^([^,]+),([^,]+),([^,]*)")
    local op = tonumber(c1)
    local name = c2:gsub("^%s+", ""):gsub("%s+$", "")
    local dir = c3:gsub("^%s+", ""):gsub("%s+$", ""):upper()
    local entry = sbox.lookup_opcode(dir, op)
    local found = false
    for i = 1, #entry.names do
      if entry.names[i] == name then
        found = true
        break
      end
    end
    assert(found, string.format("Missing opcode mapping (%s, 0x%04X, %s)", dir, op, name))
    dir_op_names[dir][op] = dir_op_names[dir][op] or {}
    dir_op_names[dir][op][#dir_op_names[dir][op] + 1] = name
    op_dirs[op] = op_dirs[op] or {}
    op_dirs[op][dir] = true
    checked_rows = checked_rows + 1
  end
end
assert_eq(checked_rows, 1614, "opcodes.csv 100% hit rate")

local same_dir_verified = 0
for _, dir in ipairs({ "C2S", "S2C" }) do
  for op, names in pairs(dir_op_names[dir]) do
    if #names > 1 then
      local entry = sbox.lookup_opcode(dir, op)
      assert_eq(entry.collision, true, string.format("same-dir collision flag %s:0x%04X", dir, op))
      for i = 1, #names do
        assert(entry.aliases:find(names[i], 1, true), "missing alias " .. names[i])
      end
      same_dir_verified = same_dir_verified + 1
    end
  end
end
assert_eq(same_dir_verified, 10, "verified 10 same-dir collisions")

local cross_dir_verified = 0
for op, dirs in pairs(op_dirs) do
  if dirs.C2S and dirs.S2C then
    local c2s_e = sbox.lookup_opcode("C2S", op)
    local s2c_e = sbox.lookup_opcode("S2C", op)
    local any_e = sbox.lookup_opcode("ANY", op)
    assert_eq(c2s_e.collision, false, string.format("cross-dir C2S 0x%04X disambiguated", op))
    assert_eq(s2c_e.collision, false, string.format("cross-dir S2C 0x%04X disambiguated", op))
    assert_eq(any_e.collision, true, string.format("cross-dir ANY 0x%04X flagged", op))
    cross_dir_verified = cross_dir_verified + 1
  end
end
assert_eq(cross_dir_verified, 8, "verified 8 cross-dir collisions")

local hb_c2s = sbox.lookup_opcode("C2S", 0x0237)
local hb_s2c = sbox.lookup_opcode("S2C", 0x0237)
assert_eq(hb_c2s.primary, "Heartbeat", "builtin Heartbeat C2S")
assert_eq(hb_s2c.primary, "Heartbeat", "builtin Heartbeat S2C")
assert_eq(hb_c2s.builtin, "builtin_heartbeat", "builtin Heartbeat tag")

-- 7. Embedded Wireshark API mock tests:
--    (a) WhoAreYou + sticky + 1-byte frag + pinfo.visited revisit determinism
--    (b) Port 23333 WorldStatus plaintext exemption
--    (c) Midstream capture: midstream_assume_encrypted false vs true
local function run_wireshark_mock_tests()
  local current_stream = 1
  local last_tvb_name = nil
  local mock_ports = {}

  local TvbRangeMT = {}
  TvbRangeMT.__index = TvbRangeMT
  function TvbRangeMT:len() return self._len end
  function TvbRangeMT:raw() return self._data:sub(self._off + 1, self._off + self._len) end
  function TvbRangeMT:__call(off, len)
    off = off or 0
    len = len or (self._len - off)
    return setmetatable({ _data = self._data, _off = self._off + off, _len = len }, TvbRangeMT)
  end
  function TvbRangeMT:le_uint()
    local s = self:raw()
    local v, m = 0, 1
    for i = 1, #s do
      v = v + string.byte(s, i) * m
      m = m * 256
    end
    return v
  end

  local TvbMT = {}
  TvbMT.__index = TvbMT
  function TvbMT:len() return #self._data end
  function TvbMT:__call(off, len)
    off = off or 0
    len = len or (#self._data - off)
    return setmetatable({ _data = self._data, _off = off, _len = len }, TvbRangeMT)
  end

  local function new_tvb(data) return setmetatable({ _data = data }, TvbMT) end

  local function make_tree(records)
    local node = { _records = records, _cur = nil }
    function node:append_text(_) return self end
    function node:add(field_or_proto, a, b)
      if type(field_or_proto) == "table" and field_or_proto.abbr then
        local key = field_or_proto.abbr:match("%.([^.]+)$") or field_or_proto.abbr
        local val = b
        if val == nil then
          if type(a) == "table" and a.raw then
            val = a:raw()
          else
            val = a
          end
        end
        if self._cur then
          self._cur[key] = val
        end
        return self
      end
      local rec = {}
      records[#records + 1] = rec
      local child = make_tree(records)
      child._cur = rec
      return child
    end
    function node:add_le(field, range)
      local key = field.abbr:match("%.([^.]+)$") or field.abbr
      if self._cur then
        self._cur[key] = range:le_uint()
      end
      return self
    end
    return node
  end

  DESEGMENT_ONE_MORE_SEGMENT = -1
  base = { DEC = 1, HEX = 2 }
  ProtoField = {
    uint16 = function(abbr, name) return { abbr = abbr, name = name } end,
    uint32 = function(abbr, name) return { abbr = abbr, name = name } end,
    string = function(abbr, name) return { abbr = abbr, name = name } end,
    bool = function(abbr, name) return { abbr = abbr, name = name } end,
    bytes = function(abbr, name) return { abbr = abbr, name = name } end,
  }
  Pref = {
    uint = function(_, v) return v end,
    string = function(_, v) return v end,
    bool = function(_, v) return v end,
  }
  DissectorTable = {
    get = function()
      return {
        add = function(_, p, pr) mock_ports[p] = pr end,
        remove = function(_, p) mock_ports[p] = nil end,
      }
    end,
  }
  Field = {
    new = function(_)
      return function()
        return { value = current_stream }
      end
    end,
  }
  ByteArray = {
    new = function(raw, _)
      return {
        tvb = function(_, name)
          last_tvb_name = name
          return new_tvb(raw)
        end,
      }
    end,
  }
  Proto = function(name, desc)
    return { name = name, desc = desc, fields = {}, prefs = {} }
  end

  local mod = dofile(script_dir .. "/l101_kritika_sbox.lua")
  local dissector = mod.proto.dissector
  assert(mock_ports[23331] and mock_ports[23332] and mock_ports[23333], "ports 23331/23332/23333 registered")

  local function call_pkt(pkt_num, visited, src_p, dst_p, data)
    local pinfo = {
      number = pkt_num,
      visited = visited,
      src = "10.0.0.1",
      dst = "10.0.0.2",
      src_port = src_p,
      dst_port = dst_p,
      cols = {},
      desegment_len = 0,
      desegment_offset = 0,
    }
    local recs = {}
    local consumed = dissector(new_tvb(data), pinfo, make_tree(recs))
    return consumed, pinfo, recs
  end

  -- (a) Full WhoAreYou + sticky + 1-byte frag + revisit determinism
  mod.proto.init()
  current_stream = 101
  local enc_c2s = mod.new_cipher(enc_tbl, 0xF8F2F2F8)
  local enc_s2c = mod.new_cipher(enc_tbl, 0xF8F2F2F8)
  local p_c1 = build_frame(0x55E0, 0x021F, "C2S-ONE")
  local p_c2 = build_frame(0x73DE, 0x0237, "")
  local p_s1 = build_frame(0x55E0, 0x021F, "S2C-ONE")
  local w_c1 = mod.decrypt_frame(enc_c2s, p_c1)
  local w_c2 = mod.decrypt_frame(enc_c2s, p_c2)
  local w_s1 = mod.decrypt_frame(enc_s2c, p_s1)

  -- Frame 1: WhoAreYou (S2C)
  local _, _, r1 = call_pkt(1, false, 23332, 50001, who_gw)
  assert_eq(r1[1].encrypted, false, "WhoAreYou plaintext")
  assert_eq(r1[1].opcode, 0x945D, "WhoAreYou opcode")
  assert_eq(last_tvb_name, "Kritika Decrypted", "virtual plaintext TVB tab name")

  -- Frame 2: Sticky C2S (2 frames in 1 TCP segment)
  local _, _, r2 = call_pkt(2, false, 50001, 23332, w_c1 .. w_c2)
  assert_eq(#r2, 2, "sticky 2 frames dissected")
  assert_eq(r2[1].decrypted_frame, p_c1, "sticky frame 1 decrypted")
  assert(r2[1].opcode_name:find("ReceiveSiegeReward", 1, true), "C2S 0x021F name: " .. tostring(r2[1].opcode_name))
  assert_eq(r2[1].opcode_name, mod.lookup_opcode("C2S", 0x021F).display, "C2S 0x021F exact catalog match")
  assert_eq(r2[2].decrypted_frame, p_c2, "sticky frame 2 decrypted")
  assert_eq(r2[2].is_heartbeat, true, "heartbeat flag")

  -- Frame 3: 1-byte fragment -> requests desegment
  local _, pinfo_frag, r_frag = call_pkt(3, false, 23332, 50001, w_s1:sub(1, 1))
  assert_eq(#r_frag, 0, "1-byte fragment emits 0 frames")
  assert(pinfo_frag.desegment_len ~= 0, "1-byte fragment sets desegment_len")

  -- Frame 4: Reassembled S2C frame
  local _, _, r4 = call_pkt(4, false, 23332, 50001, w_s1)
  assert_eq(r4[1].decrypted_frame, p_s1, "reassembled S2C decrypted")
  assert(r4[1].opcode_name:find("LicenseSet", 1, true), "S2C 0x021F name: " .. tostring(r4[1].opcode_name))
  assert_eq(r4[1].opcode_name, mod.lookup_opcode("S2C", 0x021F).display, "S2C 0x021F exact catalog match")

  -- Revisit Frame 2 & Frame 4 in reverse order (pinfo.visited = true) -> 0-byte drift!
  local _, _, r4_rev = call_pkt(4, true, 23332, 50001, w_s1)
  local _, _, r2_rev = call_pkt(2, true, 50001, 23332, w_c1 .. w_c2)
  assert_eq(r4_rev[1].decrypted_frame, p_s1, "revisit frame 4 0-byte drift")
  assert_eq(r2_rev[1].decrypted_frame, p_c1, "revisit frame 2[1] 0-byte drift")
  assert_eq(r2_rev[2].decrypted_frame, p_c2, "revisit frame 2[2] 0-byte drift")

  -- (b) Midstream capture: midstream_assume_encrypted = false vs true
  local mid_key = 0x12345678
  local mid_enc = mod.new_cipher(enc_tbl, mid_key)
  local mid_plain = build_frame(0x55E0, 0x06D8, "MIDSTREAM-BODY")
  local mid_wire = mod.decrypt_frame(mid_enc, mid_plain)

  mod.proto.prefs.default_key_init = "0x12345678"
  mod.proto.prefs.midstream_assume_encrypted = false
  current_stream = 201
  local _, _, r_mid_off = call_pkt(10, false, 50002, 23331, mid_wire)
  assert_eq(r_mid_off[1].encrypted, false, "midstream_assume_encrypted=false keeps plaintext")
  assert_eq(r_mid_off[1].decrypted_frame, mid_wire, "midstream_assume_encrypted=false does not decrypt")

  mod.proto.prefs.midstream_assume_encrypted = true
  current_stream = 202
  local _, _, r_mid_on = call_pkt(11, false, 50003, 23331, mid_wire)
  assert_eq(r_mid_on[1].encrypted, true, "midstream_assume_encrypted=true decrypts from frame #1")
  assert_eq(r_mid_on[1].key_source, "default_midstream", "midstream key_source")
  assert_eq(r_mid_on[1].decrypted_frame, mid_plain, "midstream decrypted bytes match")
  assert_eq(r_mid_on[1].opcode_collision, true, "midstream C2S 0x06D8 collision=true")

  -- (c) Port 23333 WorldStatus fixed plaintext exemption even when midstream_assume_encrypted=true
  current_stream = 203
  local ws_plain = build_frame(0x55E0, 0x0002, "WORLDSTATUS-PLAIN")
  local _, _, r_ws = call_pkt(12, false, 23333, 50004, ws_plain)
  assert_eq(r_ws[1].encrypted, false, "port 23333 always plaintext")
  assert_eq(r_ws[1].role, "WorldStatus", "port 23333 role")
  assert_eq(r_ws[1].decrypted_frame, ws_plain, "port 23333 bytes untouched")

  -- Clean up mock globals
  Proto, ProtoField, Pref, DissectorTable, Field, ByteArray, base, DESEGMENT_ONE_MORE_SEGMENT =
    nil, nil, nil, nil, nil, nil, nil, nil
end

run_wireshark_mock_tests()

-- 8. Optional external Java golden vectors file (format: stream|key_hex|plain_hex|wire_hex)
local golden_file = arg and arg[1]
local golden_checked = 0
if golden_file then
  local fh = assert(io.open(golden_file, "r"))
  local ciphers = {}
  for line in fh:lines() do
    if line ~= "" and line:sub(1, 1) ~= "#" then
      local stream_tag, key_hex, plain_hex, wire_hex =
        line:match("^([^|]+)|([^|]+)|([^|]+)|([^|]+)$")
      assert(stream_tag, "Malformed golden line: " .. line)
      local c = ciphers[stream_tag]
      if not c then
        c = sbox.new_cipher(dec_tbl, tonumber(key_hex, 16))
        ciphers[stream_tag] = c
      end
      local wire = hex_to_bin(wire_hex)
      local actual_plain = sbox.decrypt_frame(c, wire)
      assert_eq(bin_to_hex(actual_plain), plain_hex,
        "Java golden " .. stream_tag .. " #" .. (golden_checked + 1))
      golden_checked = golden_checked + 1
    end
  end
  fh:close()
end

-- 9. Single-core throughput benchmark (64-byte typical frame, >= 50,000 frames/sec)
local bench_frames = 100000
local sample_plain = string.char(64, 0, 0xE0, 0x55) .. string.rep("A", 60)
local bench_enc = sbox.new_cipher(enc_tbl, 0xF8F2F2F8)
local sample_wire = sbox.decrypt_frame(bench_enc, sample_plain)
local bench_dec = sbox.new_cipher(dec_tbl, 0xF8F2F2F8)

local t0 = os.clock()
for _ = 1, bench_frames do
  sbox.decrypt_frame(bench_dec, sample_wire)
end
local elapsed = os.clock() - t0
local fps = bench_frames / math.max(elapsed, 1e-6)

print(string.format(
  "PASS [%s]: inverse=65536/65536 self_inv=1024/65536 opcodes=1614/1614 collisions=10+8 golden=%d throughput=%.0f frames/sec (%.3fs for %d x 64B frames)",
  _VERSION .. (jit and (" / " .. jit.version) or ""),
  golden_checked,
  fps,
  elapsed,
  bench_frames
))
assert(fps >= 50000, string.format("Throughput %.0f frames/sec below 50,000 target", fps))
