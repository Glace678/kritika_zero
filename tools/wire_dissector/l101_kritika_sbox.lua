-- 【模块职责】L101 统一权威 Wireshark/tshark Lua 解析器：融合 S-box 实时解密、全量 opcodes.csv 分桶映射、双向状态机与重访缓存。
-- 【上游入口与下游输出】挂载于 TCP 端口表（23331/23332/23333）并支持独立 Lua 5.2/5.3/LuaJIT 加载，输出协议树、明文虚拟 TVB 与测试契约。
-- 【线程模型与不变量】按 tcp.stream 隔离 C2S/S2C 32 位计数器；仅首遍（not pinfo.visited）推进状态并缓存；23333 端口固定明文豁免。
-- 【安全修改指南】修改后运行 lua5.3/luajit tools/wire_dissector/l101_verify_sbox.lua 与 tshark -2 回放 fixtures/l101_synthetic_golden.pcap 验证。

local sbyte = string.byte
local schar = string.char
local ssub = string.sub
local sformat = string.format
local tconcat = table.concat
local mfloor = math.floor

-- ---------------------------------------------------------------------------
-- 1. Constants & pure-Lua 32-bit unsigned arithmetic (Lua 5.2/5.3/5.4/LuaJIT)
-- ---------------------------------------------------------------------------
local U32_MOD = 4294967296
local MULT = 73
local DEFAULT_KEY = 0xF8F2F2F8
local DEFAULT_GAME_PORT = 23331
local DEFAULT_GATEWAY_PORT = 23332
local DEFAULT_WORLDSTATUS_PORT = 23333

local TABLE_SIZE = 65536
local MIN_FRAME_LEN = 6
local CRYPT_OFFSET = 4
local MAX_FRAME_BYTES = 1048576

local HASH_NETSTREAM = 0x55E0
local HASH_COMPRESSED = 0x73DE
local HASH_ADDITIONAL = 0xFCAA

local OP_WHO_ARE_YOU = 0x945D
local OP_HEARTBEAT = 0x0237
local WHO_ARE_YOU_LEN = 30
local LZMA_MAX_PROPS_BYTE = 224
local LZMA_MAX_DICT_SIZE = 67108864

local STREAM_NAMES = {
  [HASH_NETSTREAM] = "NetStream",
  [HASH_COMPRESSED] = "CompressedNetStream",
  [HASH_ADDITIONAL] = "AdditionalHeaderNetStream",
}

local function bxor_int(a, b)
  local res, bitval = 0, 1
  while a > 0 or b > 0 do
    local aa = a % 2
    local bb = b % 2
    if aa ~= bb then
      res = res + bitval
    end
    a = mfloor(a / 2)
    b = mfloor(b / 2)
    bitval = bitval * 2
  end
  return res
end

local ROW_TERM = {}
for b = 0, 255 do
  ROW_TERM[b] = bxor_int(MULT * b, 21) % 256
end

local BYTE_CHAR = {}
for i = 0, 255 do
  BYTE_CHAR[i] = schar(i)
end

local function to_u32(v)
  return mfloor(v) % U32_MOD
end

local function row_of(k)
  local u = mfloor(k) % U32_MOD
  local b1 = mfloor(u / 256) % 256
  local b2 = mfloor(u / 65536) % 256
  local b3 = mfloor(u / 16777216) % 256
  return ((u % 256) + 4 + ROW_TERM[b1] + ROW_TERM[b2] + ROW_TERM[b3]) % 256
end

local function trim(text)
  if not text then
    return ""
  end
  return (tostring(text):gsub("^%s+", ""):gsub("%s+$", ""))
end

local function get_script_dir()
  if type(debug) ~= "table" or type(debug.getinfo) ~= "function" then
    return "."
  end
  local info = debug.getinfo(1, "S")
  if not info or type(info.source) ~= "string" then
    return "."
  end
  local src = info.source
  if ssub(src, 1, 1) == "@" then
    src = ssub(src, 2)
  end
  local normalized = src:gsub("\\", "/")
  return normalized:match("^(.*)/[^/]+$") or "."
end

local function file_exists(path)
  local fh = io.open(path, "rb")
  if fh then
    fh:close()
    return true
  end
  return false
end

local function resolve_resource_path(preferred_path, filename, script_dir)
  local pref = trim(preferred_path)
  if pref ~= "" then
    return pref
  end
  local base = script_dir or get_script_dir()
  local candidates = {
    base .. "/../../server-source/src/main/resources/" .. filename,
    base .. "/../../src/main/resources/" .. filename,
    "server-source/src/main/resources/" .. filename,
    "src/main/resources/" .. filename,
  }
  for i = 1, #candidates do
    if file_exists(candidates[i]) then
      return candidates[i]
    end
  end
  return candidates[1]
end

-- ---------------------------------------------------------------------------
-- 2. S-box loader & pure-Lua stream cipher (bit-exact with SboxCryptor.java)
-- ---------------------------------------------------------------------------
local function resolve_sbox_path(preferred_path, script_dir)
  return resolve_resource_path(preferred_path, "sbox_decode.bin", script_dir)
end

local function load_sbox_file(path)
  if not path or path == "" then
    return nil, "sbox_decode.bin path is empty"
  end
  local fh, err = io.open(path, "rb")
  if not fh then
    return nil, "failed to open " .. path .. ": " .. tostring(err)
  end
  local raw = fh:read("*a")
  fh:close()
  if not raw or #raw ~= TABLE_SIZE then
    return nil, sformat(
      "invalid sbox_decode.bin size at %s: expected %d, got %d",
      path, TABLE_SIZE, raw and #raw or 0
    )
  end
  local tbl = {}
  for i = 1, TABLE_SIZE do
    tbl[i] = sbyte(raw, i)
  end
  return tbl, nil
end

local function new_cipher(sbox_table, key_init)
  local init = to_u32(key_init == nil and DEFAULT_KEY or key_init)
  return {
    table = sbox_table,
    key_init = init,
    counter = init,
  }
end

local scratch_out = {}

local function decrypt_bytes(cipher, raw, start_pos, end_pos)
  local s_pos = start_pos or 1
  local e_pos = end_pos or #raw
  if e_pos < s_pos then
    return ""
  end
  local tbl = cipher.table
  local bchar = BYTE_CHAR
  local out = scratch_out
  local k = cipher.counter
  local i = s_pos
  local n = 0
  while i <= e_pos do
    local span = e_pos - i + 1
    local page_rem = 256 - (k % 256)
    if span > page_rem then
      span = page_rem
    end
    local row = row_of(k)
    local stop_i = i + span - 1
    while i <= stop_i do
      n = n + 1
      out[n] = bchar[tbl[row * 256 + sbyte(raw, i) + 1]]
      row = row + 1
      if row == 256 then
        row = 0
      end
      i = i + 1
    end
    k = (k + span) % U32_MOD
  end
  cipher.counter = k
  return tconcat(out, "", 1, n)
end

local function decrypt_frame(cipher, frame_bytes)
  local len = #frame_bytes
  if len <= CRYPT_OFFSET then
    return frame_bytes
  end
  return ssub(frame_bytes, 1, CRYPT_OFFSET) .. decrypt_bytes(cipher, frame_bytes, CRYPT_OFFSET + 1, len)
end

-- ---------------------------------------------------------------------------
-- 3. Wire binary helpers, WhoAreYou parser & 0x73DE container inspector
-- ---------------------------------------------------------------------------
local function read_u16_le(buf, zero_off)
  local b0, b1 = sbyte(buf, zero_off + 1, zero_off + 2)
  return b0 + b1 * 256
end

local function read_u32_le(buf, zero_off)
  local b0, b1, b2, b3 = sbyte(buf, zero_off + 1, zero_off + 4)
  return b0 + b1 * 256 + b2 * 65536 + b3 * 16777216
end

local function parse_hex_u32(text, fallback)
  local trimmed = trim(text)
  if trimmed == "" then
    return to_u32(fallback)
  end
  local val = tonumber(trimmed)
  if not val then
    return to_u32(fallback)
  end
  return to_u32(val)
end

local function parse_who_are_you(frame_bytes)
  if #frame_bytes ~= WHO_ARE_YOU_LEN then
    return nil
  end
  local total_len = read_u16_le(frame_bytes, 0)
  local stream_hash = read_u16_le(frame_bytes, 2)
  local opcode = read_u16_le(frame_bytes, 4)
  if total_len ~= WHO_ARE_YOU_LEN or stream_hash ~= HASH_NETSTREAM or opcode ~= OP_WHO_ARE_YOU then
    return nil
  end
  return {
    gst = read_u32_le(frame_bytes, 6),
    enc_key = read_u32_le(frame_bytes, 10),
    dec_key = read_u32_le(frame_bytes, 14),
    time_tag = read_u16_le(frame_bytes, 18),
    server_time_bytes = ssub(frame_bytes, 21, 28),
    tail = read_u16_le(frame_bytes, 28),
  }
end

local function detect_lzma_header(plain_frame)
  if #plain_frame < MIN_FRAME_LEN + 5 then
    return nil
  end
  local props_byte = sbyte(plain_frame, MIN_FRAME_LEN + 1)
  if props_byte > LZMA_MAX_PROPS_BYTE then
    return nil
  end
  local lc = props_byte % 9
  local lp = mfloor(props_byte / 9) % 5
  local pb = mfloor(props_byte / 45)
  if lc + lp > 4 or pb > 4 then
    return nil
  end
  local dict_size = read_u32_le(plain_frame, MIN_FRAME_LEN + 1)
  if dict_size == 0 or dict_size > LZMA_MAX_DICT_SIZE then
    return nil
  end
  return {
    props_byte = props_byte,
    lc = lc,
    lp = lp,
    pb = pb,
    dict_size = dict_size,
  }
end

local function inspect_container_73de(plain_frame)
  local len = #plain_frame
  if len < MIN_FRAME_LEN or read_u16_le(plain_frame, 2) ~= HASH_COMPRESSED then
    return nil
  end
  local opcode = read_u16_le(plain_frame, 4)
  if opcode == OP_HEARTBEAT then
    return { kind = "heartbeat", container_type = "COMPRESSED_HEARTBEAT" }
  end
  if len >= 12 then
    local max_off = len - 4
    for off = 6, max_off do
      local b0, b1 = sbyte(plain_frame, off + 1, off + 2)
      if b0 == 0xE0 and b1 == 0x55 then
        return {
          kind = "inner_netstream",
          container_type = "COMPRESSED_EMBEDDED_NETSTREAM",
          inner_offset = off,
          inner_opcode = read_u16_le(plain_frame, off + 2),
          payload_offset = off + 4,
          payload_len = len - off - 4,
        }
      end
    end
  end
  local lzma = detect_lzma_header(plain_frame)
  if lzma then
    return {
      kind = "lzma_marker",
      container_type = "COMPRESSED_LZMA",
      lzma_offset = MIN_FRAME_LEN,
      lzma = lzma,
    }
  end
  if len >= 11 then
    local max_lzma = len - 5
    for off = 6, max_lzma do
      if sbyte(plain_frame, off + 1) == 0x5D then
        return {
          kind = "lzma_marker",
          container_type = "COMPRESSED_LZMA",
          lzma_offset = off,
        }
      end
    end
  end
  return { kind = "compressed_raw", container_type = "COMPRESSED_RAW" }
end

-- ---------------------------------------------------------------------------
-- 4. Dynamic opcodes.csv catalog (C2S / S2C / ANY bucketing + collision meta)
-- ---------------------------------------------------------------------------
local catalog = { C2S = {}, S2C = {}, ANY = {} }
local builtin_tags = {}
local catalog_meta = {
  path = nil,
  total_rows = 0,
  s2c_rows = 0,
  c2s_rows = 0,
  unique_opcodes = 0,
  same_dir_collisions = 0,
  cross_dir_collisions = 0,
}

local function resolve_opcodes_path(preferred_path, script_dir)
  return resolve_resource_path(preferred_path, "opcodes.csv", script_dir)
end

local function append_unique(bucket, opcode, name)
  local list = bucket[opcode]
  if not list then
    bucket[opcode] = { name }
    return true
  end
  for i = 1, #list do
    if list[i] == name then
      return false
    end
  end
  list[#list + 1] = name
  return true
end

local function parse_csv_line(line)
  local cleaned = trim(line)
  if cleaned == "" or ssub(cleaned, 1, 1) == "#" then
    return nil
  end
  local cols = {}
  for field in (cleaned .. ","):gmatch("([^,]*),") do
    cols[#cols + 1] = trim(field)
    if #cols >= 5 then
      break
    end
  end
  if #cols < 3 then
    return nil
  end
  local opcode = tonumber(cols[1])
  if not opcode or opcode < 0 or opcode > 65535 or opcode ~= mfloor(opcode) then
    return nil
  end
  local c2_upper = cols[2]:upper()
  local c3_upper = cols[3]:upper()
  if c2_upper == "C2S" or c2_upper == "S2C" then
    return opcode, c2_upper, cols[3]
  end
  if c3_upper == "C2S" or c3_upper == "S2C" then
    return opcode, c3_upper, cols[2]
  end
  return nil
end

local function compute_catalog_stats(unique_map)
  local unique_count = 0
  local cross_collisions = 0
  for op in pairs(unique_map) do
    unique_count = unique_count + 1
    if catalog.C2S[op] and catalog.S2C[op] then
      cross_collisions = cross_collisions + 1
    end
  end
  local same_collisions = 0
  for _, dir in ipairs({ "C2S", "S2C" }) do
    for _, names in pairs(catalog[dir]) do
      if #names > 1 then
        same_collisions = same_collisions + 1
      end
    end
  end
  catalog_meta.unique_opcodes = unique_count
  catalog_meta.cross_dir_collisions = cross_collisions
  catalog_meta.same_dir_collisions = same_collisions
end

local function inject_builtin_heartbeat()
  append_unique(catalog.C2S, OP_HEARTBEAT, "Heartbeat")
  append_unique(catalog.S2C, OP_HEARTBEAT, "Heartbeat")
  append_unique(catalog.ANY, OP_HEARTBEAT, "Heartbeat")
  builtin_tags[OP_HEARTBEAT] = "builtin_heartbeat"
end

local function load_opcode_catalog(explicit_path, script_dir)
  catalog = { C2S = {}, S2C = {}, ANY = {} }
  builtin_tags = {}
  catalog_meta = {
    path = nil,
    total_rows = 0,
    s2c_rows = 0,
    c2s_rows = 0,
    unique_opcodes = 0,
    same_dir_collisions = 0,
    cross_dir_collisions = 0,
  }
  local resolved = resolve_opcodes_path(explicit_path, script_dir)
  local handle = io.open(resolved, "rb")
  if not handle then
    inject_builtin_heartbeat()
    return false, "failed to open opcodes.csv at " .. tostring(resolved)
  end
  local content = handle:read("*a")
  handle:close()
  if ssub(content, 1, 3) == "\239\187\191" then
    content = ssub(content, 4)
  end
  local unique_map = {}
  for line in (content .. "\n"):gmatch("([^\r\n]*)\r?\n") do
    local opcode, direction, name = parse_csv_line(line)
    if opcode and name and name ~= "" then
      append_unique(catalog[direction], opcode, name)
      append_unique(catalog.ANY, opcode, name)
      unique_map[opcode] = true
      catalog_meta.total_rows = catalog_meta.total_rows + 1
      if direction == "S2C" then
        catalog_meta.s2c_rows = catalog_meta.s2c_rows + 1
      else
        catalog_meta.c2s_rows = catalog_meta.c2s_rows + 1
      end
    end
  end
  catalog_meta.path = resolved
  compute_catalog_stats(unique_map)
  inject_builtin_heartbeat()
  return true, nil
end

local function lookup_opcode(direction, opcode)
  local bucket = catalog[direction] or catalog.ANY
  local names = bucket[opcode]
  if not names and direction == "UNKNOWN" then
    names = catalog.ANY[opcode]
  end
  if not names or #names == 0 then
    return {
      names = {},
      primary = "Unknown",
      display = "Unknown",
      aliases = nil,
      collision = false,
      builtin = builtin_tags[opcode],
    }
  end
  local joined = tconcat(names, " | ")
  return {
    names = names,
    primary = names[1],
    display = joined,
    aliases = joined,
    collision = (#names > 1),
    builtin = builtin_tags[opcode],
  }
end

local M = {
  MULT = MULT,
  U32_MOD = U32_MOD,
  DEFAULT_KEY = DEFAULT_KEY,
  DEFAULT_GAME_PORT = DEFAULT_GAME_PORT,
  DEFAULT_GATEWAY_PORT = DEFAULT_GATEWAY_PORT,
  DEFAULT_WORLDSTATUS_PORT = DEFAULT_WORLDSTATUS_PORT,
  HASH_NETSTREAM = HASH_NETSTREAM,
  HASH_COMPRESSED = HASH_COMPRESSED,
  HASH_ADDITIONAL = HASH_ADDITIONAL,
  OP_WHO_ARE_YOU = OP_WHO_ARE_YOU,
  OP_HEARTBEAT = OP_HEARTBEAT,
  to_u32 = to_u32,
  row_of = row_of,
  resolve_sbox_path = resolve_sbox_path,
  load_sbox_file = load_sbox_file,
  new_cipher = new_cipher,
  decrypt_bytes = decrypt_bytes,
  decrypt_frame = decrypt_frame,
  read_u16_le = read_u16_le,
  read_u32_le = read_u32_le,
  parse_hex_u32 = parse_hex_u32,
  parse_who_are_you = parse_who_are_you,
  detect_lzma_header = detect_lzma_header,
  inspect_container_73de = inspect_container_73de,
  resolve_opcodes_path = resolve_opcodes_path,
  load_opcode_catalog = load_opcode_catalog,
  lookup_opcode = lookup_opcode,
  get_catalog = function() return catalog end,
  get_catalog_meta = function() return catalog_meta end,
  get_builtin_tags = function() return builtin_tags end,
}

-- ---------------------------------------------------------------------------
-- 5. Wireshark Dissector (guarded so standalone Lua 5.2/5.3/LuaJIT can load M)
-- ---------------------------------------------------------------------------
if Proto then
  local kritika_proto = Proto("kritika_sbox", "Kritika S-box Wire Protocol (L101)")

  local pf_length = ProtoField.uint16("kritika_sbox.length", "Frame Length", base.DEC)
  local pf_stream = ProtoField.uint16("kritika_sbox.stream_hash", "Stream Hash", base.HEX, STREAM_NAMES)
  local pf_stream_type = ProtoField.string("kritika_sbox.stream_type", "Stream Type")
  local pf_container_type = ProtoField.string("kritika_sbox.container_type", "Container Type")
  local pf_role = ProtoField.string("kritika_sbox.role", "Service Role")
  local pf_direction = ProtoField.string("kritika_sbox.direction", "Direction")
  local pf_encrypted = ProtoField.bool("kritika_sbox.encrypted", "Stream Encrypted")
  local pf_key_init = ProtoField.uint32("kritika_sbox.key_init", "Key Init", base.HEX)
  local pf_key_source = ProtoField.string("kritika_sbox.key_source", "Key Source")
  local pf_cnt_before = ProtoField.uint32("kritika_sbox.counter_before", "Counter Before", base.HEX)
  local pf_cnt_after = ProtoField.uint32("kritika_sbox.counter_after", "Counter After", base.HEX)
  local pf_opcode = ProtoField.uint16("kritika_sbox.opcode", "Opcode", base.HEX)
  local pf_opcode_name = ProtoField.string("kritika_sbox.opcode_name", "Opcode Name")
  local pf_opcode_aliases = ProtoField.string("kritika_sbox.opcode_aliases", "Opcode Aliases")
  local pf_opcode_collision = ProtoField.bool("kritika_sbox.opcode_collision", "Opcode Collision")
  local pf_is_heartbeat = ProtoField.bool("kritika_sbox.is_heartbeat", "Is Heartbeat")
  local pf_is_lzma = ProtoField.bool("kritika_sbox.is_lzma", "Is LZMA Compressed")
  local pf_lzma_props = ProtoField.string("kritika_sbox.lzma_props", "LZMA Properties")
  local pf_inner_opcode = ProtoField.uint16("kritika_sbox.inner_opcode", "Inner Opcode", base.HEX)
  local pf_inner_opcode_name = ProtoField.string("kritika_sbox.inner_opcode_name", "Inner Opcode Name")
  local pf_who_gst = ProtoField.uint32("kritika_sbox.who.gst", "WhoAreYou GameServiceType", base.DEC)
  local pf_who_enc = ProtoField.uint32("kritika_sbox.who.enc_key", "WhoAreYou EncKey (C2S)", base.HEX)
  local pf_who_dec = ProtoField.uint32("kritika_sbox.who.dec_key", "WhoAreYou DecKey (S2C)", base.HEX)
  local pf_who_tag = ProtoField.uint16("kritika_sbox.who.time_tag", "WhoAreYou ServerTime Tag", base.HEX)
  local pf_who_tail = ProtoField.uint16("kritika_sbox.who.tail", "WhoAreYou Tail", base.HEX)
  local pf_plain_frame = ProtoField.bytes("kritika_sbox.decrypted_frame", "Decrypted Frame")
  local pf_payload = ProtoField.bytes("kritika_sbox.payload", "Decrypted Payload")
  local pf_diag = ProtoField.string("kritika_sbox.diagnostic", "Diagnostic")

  kritika_proto.fields = {
    pf_length, pf_stream, pf_stream_type, pf_container_type,
    pf_role, pf_direction, pf_encrypted,
    pf_key_init, pf_key_source, pf_cnt_before, pf_cnt_after,
    pf_opcode, pf_opcode_name, pf_opcode_aliases, pf_opcode_collision,
    pf_is_heartbeat, pf_is_lzma, pf_lzma_props,
    pf_inner_opcode, pf_inner_opcode_name,
    pf_who_gst, pf_who_enc, pf_who_dec, pf_who_tag, pf_who_tail,
    pf_plain_frame, pf_payload, pf_diag,
  }

  kritika_proto.prefs.game_port = Pref.uint("Game Port", DEFAULT_GAME_PORT, "Game server TCP port")
  kritika_proto.prefs.gateway_port = Pref.uint("Gateway Port", DEFAULT_GATEWAY_PORT, "Gateway server TCP port")
  kritika_proto.prefs.worldstatus_port = Pref.uint(
    "WorldStatus Port", DEFAULT_WORLDSTATUS_PORT, "Plaintext WorldStatus TCP port (always exempt from S-box decryption)"
  )
  kritika_proto.prefs.extra_server_ports = Pref.string(
    "Extra Server Ports", "", "Optional comma-separated extra Kritika server TCP ports"
  )
  kritika_proto.prefs.sbox_decode_path = Pref.string(
    "sbox_decode.bin Path", "", "Optional explicit path to 65536-byte sbox_decode.bin"
  )
  kritika_proto.prefs.opcodes_csv_path = Pref.string(
    "opcodes.csv Path", "", "Optional explicit path to opcodes.csv"
  )
  kritika_proto.prefs.default_key_init = Pref.string(
    "Default KeyInit", "0xF8F2F2F8", "Fallback unsigned 32-bit keyInit (hex or decimal) used when midstream decryption is enabled"
  )
  kritika_proto.prefs.midstream_assume_encrypted = Pref.bool(
    "Midstream Assume Encrypted", false,
    "Assume TCP stream is already encrypted from frame #1 using Default KeyInit (enable for mid-stream captures missing WhoAreYou)"
  )
  kritika_proto.prefs.force_key_override = Pref.bool(
    "Force Key Override", false, "Ignore WhoAreYou keys and force configured Override C2S/S2C keys"
  )
  kritika_proto.prefs.override_c2s_key = Pref.string(
    "Override C2S Key", "0xF8F2F2F8", "Hex or decimal u32 key for C2S uplink when Force Key Override is enabled"
  )
  kritika_proto.prefs.override_s2c_key = Pref.string(
    "Override S2C Key", "0xF8F2F2F8", "Hex or decimal u32 key for S2C downlink when Force Key Override is enabled"
  )

  local f_tcp_stream = (type(Field) == "table" or type(Field) == "userdata") and Field.new and Field.new("tcp.stream") or nil
  local script_dir = get_script_dir()
  local sbox_table = nil
  local sbox_error = nil
  local registered_ports = {}
  local extra_port_set = {}
  local sessions = {}
  local frame_cache = {}

  local function reload_resources()
    local sbox_path = resolve_sbox_path(kritika_proto.prefs.sbox_decode_path, script_dir)
    sbox_table, sbox_error = load_sbox_file(sbox_path)
    load_opcode_catalog(kritika_proto.prefs.opcodes_csv_path, script_dir)
  end

  local function register_ports()
    local tcp_table = DissectorTable and DissectorTable.get("tcp.port") or nil
    if tcp_table and tcp_table.remove then
      for port in pairs(registered_ports) do
        tcp_table:remove(port, kritika_proto)
      end
    end
    registered_ports = {}
    extra_port_set = {}
    local core_ports = {
      kritika_proto.prefs.game_port,
      kritika_proto.prefs.gateway_port,
      kritika_proto.prefs.worldstatus_port,
    }
    for i = 1, #core_ports do
      local p = tonumber(core_ports[i])
      if p and p >= 1 and p <= 65535 and p == mfloor(p) and not registered_ports[p] then
        if tcp_table then
          tcp_table:add(p, kritika_proto)
        end
        registered_ports[p] = true
      end
    end
    local extra_raw = trim(kritika_proto.prefs.extra_server_ports)
    for token in extra_raw:gmatch("[^,%s]+") do
      local p = tonumber(token)
      if p and p >= 1 and p <= 65535 and p == mfloor(p) then
        extra_port_set[p] = true
        if not registered_ports[p] then
          if tcp_table then
            tcp_table:add(p, kritika_proto)
          end
          registered_ports[p] = true
        end
      end
    end
  end

  local function get_stream_id(pinfo)
    if f_tcp_stream then
      local ok, sf = pcall(f_tcp_stream)
      if ok and sf then
        return "tcp:" .. tostring(sf.value)
      end
    end
    local a = tostring(pinfo.src) .. ":" .. tostring(pinfo.src_port)
    local b = tostring(pinfo.dst) .. ":" .. tostring(pinfo.dst_port)
    if a <= b then
      return a .. "<->" .. b
    end
    return b .. "<->" .. a
  end

  local function get_or_create_session(stream_id)
    local sess = sessions[stream_id]
    if not sess then
      sess = {
        handshake_seen = false,
        encrypted = false,
        c2s_cipher = nil,
        s2c_cipher = nil,
        c2s_key_init = DEFAULT_KEY,
        s2c_key_init = DEFAULT_KEY,
        key_source = "awaiting_handshake",
        inferred_server_ep = nil,
      }
      sessions[stream_id] = sess
    end
    return sess
  end

  local function resolve_role_and_direction(pinfo, sess)
    local src_p = pinfo.src_port
    local dst_p = pinfo.dst_port
    local gw = kritika_proto.prefs.gateway_port
    local gm = kritika_proto.prefs.game_port
    local ws = kritika_proto.prefs.worldstatus_port
    if src_p == gw and dst_p ~= gw then return "Gateway", "S2C", false end
    if dst_p == gw and src_p ~= gw then return "Gateway", "C2S", false end
    if src_p == gm and dst_p ~= gm then return "Game", "S2C", false end
    if dst_p == gm and src_p ~= gm then return "Game", "C2S", false end
    if src_p == ws and dst_p ~= ws then return "WorldStatus", "S2C", true end
    if dst_p == ws and src_p ~= ws then return "WorldStatus", "C2S", true end
    if extra_port_set[src_p] and not extra_port_set[dst_p] then return "Custom", "S2C", false end
    if extra_port_set[dst_p] and not extra_port_set[src_p] then return "Custom", "C2S", false end
    local src_ep = tostring(pinfo.src) .. ":" .. tostring(src_p)
    local dst_ep = tostring(pinfo.dst) .. ":" .. tostring(dst_p)
    if sess.inferred_server_ep == src_ep then return "Custom", "S2C", false end
    if sess.inferred_server_ep == dst_ep then return "Custom", "C2S", false end
    return "Unknown", "UNKNOWN", false
  end

  local function init_session_ciphers(sess, c2s_key, s2c_key, source_label)
    sess.c2s_key_init = to_u32(c2s_key)
    sess.s2c_key_init = to_u32(s2c_key)
    sess.key_source = source_label
    sess.encrypted = true
    if sbox_table then
      sess.c2s_cipher = new_cipher(sbox_table, sess.c2s_key_init)
      sess.s2c_cipher = new_cipher(sbox_table, sess.s2c_key_init)
    end
  end

  local function configured_override_keys()
    local c2s = parse_hex_u32(kritika_proto.prefs.override_c2s_key, DEFAULT_KEY)
    local s2c = parse_hex_u32(kritika_proto.prefs.override_s2c_key, DEFAULT_KEY)
    return c2s, s2c
  end

  local function process_first_pass(sess, raw_frame, role, direction, is_plaintext_port, pinfo)
    local rec = {
      role = role,
      direction = direction,
      encrypted = false,
      plain_bytes = raw_frame,
      key_init = nil,
      key_source = is_plaintext_port and "plaintext_port" or "awaiting_handshake",
      counter_before = nil,
      counter_after = nil,
      who = nil,
      sbox_error = nil,
    }
    if is_plaintext_port then
      return rec
    end

    local assume_midstream = kritika_proto.prefs.midstream_assume_encrypted == true
    local force_override = kritika_proto.prefs.force_key_override == true

    if not sess.encrypted and not assume_midstream then
      local who = (direction == "S2C" or direction == "UNKNOWN") and parse_who_are_you(raw_frame) or nil
      if who then
        sess.handshake_seen = true
        rec.who = who
        if direction == "UNKNOWN" then
          sess.inferred_server_ep = tostring(pinfo.src) .. ":" .. tostring(pinfo.src_port)
          rec.direction = "S2C"
        end
        if force_override then
          local c2s_k, s2c_k = configured_override_keys()
          init_session_ciphers(sess, c2s_k, s2c_k, "override")
        else
          init_session_ciphers(sess, who.enc_key, who.dec_key, "WhoAreYou")
        end
        rec.key_init = sess.s2c_key_init
        rec.key_source = sess.key_source
        return rec
      end
      if not force_override then
        return rec
      end
    end

    if not sbox_table then
      rec.sbox_error = sbox_error or "sbox_decode.bin not loaded"
      return rec
    end

    if not sess.c2s_cipher then
      if force_override then
        local c2s_k, s2c_k = configured_override_keys()
        init_session_ciphers(sess, c2s_k, s2c_k, "override")
      else
        local def_k = parse_hex_u32(kritika_proto.prefs.default_key_init, DEFAULT_KEY)
        init_session_ciphers(sess, def_k, def_k, "default_midstream")
      end
    end

    local cipher = (rec.direction == "C2S") and sess.c2s_cipher or sess.s2c_cipher
    rec.encrypted = true
    rec.key_init = cipher.key_init
    rec.key_source = sess.key_source
    rec.counter_before = cipher.counter
    rec.plain_bytes = decrypt_frame(cipher, raw_frame)
    rec.counter_after = cipher.counter
    return rec
  end

  local function resolve_container_type(stream_hash, cinfo)
    if stream_hash == HASH_NETSTREAM then
      return "NETSTREAM"
    end
    if stream_hash == HASH_ADDITIONAL then
      return "ADDITIONAL"
    end
    if stream_hash == HASH_COMPRESSED then
      return cinfo and cinfo.container_type or "COMPRESSED_RAW"
    end
    return "UNKNOWN"
  end

  local function render_opcode_fields(sub, op_tvb, entry)
    local name_item = sub:add(pf_opcode_name, op_tvb, entry.display)
    if entry.collision and name_item and name_item.append_text then
      name_item:append_text(" [collision=true]")
    end
    if entry.builtin and name_item and name_item.append_text then
      name_item:append_text(" [" .. entry.builtin .. "]")
    end
    if entry.aliases then
      local alias_item = sub:add(pf_opcode_aliases, op_tvb, entry.aliases)
      if entry.collision and alias_item and alias_item.append_text then
        alias_item:append_text(" (collision=true)")
      end
    end
    sub:add(pf_opcode_collision, op_tvb, entry.collision)
  end

  local function render_compressed_details(sub, dec_tvb, total_len, direction, cinfo)
    if not cinfo then
      return
    end
    if cinfo.lzma then
      local lz = cinfo.lzma
      local desc = sformat(
        "LZMA Compressed (lc=%d, lp=%d, pb=%d, dictSize=%u)",
        lz.lc, lz.lp, lz.pb, lz.dict_size
      )
      sub:add(pf_lzma_props, dec_tvb(MIN_FRAME_LEN, 5), desc)
    elseif cinfo.lzma_offset then
      sub:add(pf_lzma_props, dec_tvb(cinfo.lzma_offset, 5), sformat("LZMA Marker at offset %d", cinfo.lzma_offset))
    end
    if cinfo.inner_opcode then
      local inner_entry = lookup_opcode(direction, cinfo.inner_opcode)
      local inner_op_tvb = dec_tvb(cinfo.inner_offset + 2, 2)
      sub:add_le(pf_inner_opcode, inner_op_tvb)
      local inner_item = sub:add(pf_inner_opcode_name, inner_op_tvb, inner_entry.display)
      if inner_entry.collision and inner_item and inner_item.append_text then
        inner_item:append_text(" [collision=true]")
      end
      if cinfo.payload_len and cinfo.payload_len > 0 then
        sub:add(pf_payload, dec_tvb(cinfo.payload_offset, cinfo.payload_len))
      end
      return
    end
    if total_len > MIN_FRAME_LEN then
      sub:add(pf_payload, dec_tvb(MIN_FRAME_LEN, total_len - MIN_FRAME_LEN))
    end
  end

  local function populate_frame_tree(tree, frame_tvb, rec)
    local plain = rec.plain_bytes
    local total_len = read_u16_le(plain, 0)
    local stream_hash = read_u16_le(plain, 2)
    local opcode = read_u16_le(plain, 4)
    local stream_type = STREAM_NAMES[stream_hash] or "UnknownStream"
    local is_heartbeat = (stream_hash == HASH_COMPRESSED and opcode == OP_HEARTBEAT)
    local cinfo = (stream_hash == HASH_COMPRESSED) and inspect_container_73de(plain) or nil
    local container_type = resolve_container_type(stream_hash, cinfo)
    local entry = lookup_opcode(rec.direction, opcode)

    local tag = rec.who and "WhoAreYou" or (rec.encrypted and "DEC" or "PLAIN")
    local summary = sformat(
      "[%s %s] %s (0x%04X, %dB, %s, %s)",
      rec.role, rec.direction, entry.display, opcode, total_len, container_type, tag
    )
    local sub = tree:add(kritika_proto, frame_tvb, "Kritika Frame: " .. summary)
    sub:add(pf_role, rec.role)
    sub:add(pf_direction, rec.direction)
    sub:add(pf_encrypted, rec.encrypted)
    sub:add_le(pf_length, frame_tvb(0, 2))
    sub:add_le(pf_stream, frame_tvb(2, 2))
    sub:add(pf_stream_type, frame_tvb(2, 2), stream_type)
    sub:add(pf_container_type, frame_tvb(2, 2), container_type)

    if rec.sbox_error then
      sub:add(pf_diag, rec.sbox_error)
      return summary
    end

    local dec_ba = ByteArray.new(plain, true)
    local dec_tvb = dec_ba:tvb("Kritika Decrypted")
    local op_tvb = dec_tvb(4, 2)
    sub:add_le(pf_opcode, op_tvb)
    render_opcode_fields(sub, op_tvb, entry)
    sub:add(pf_is_heartbeat, op_tvb, is_heartbeat)
    sub:add(pf_is_lzma, frame_tvb(2, 2), (cinfo ~= nil and (cinfo.lzma ~= nil or cinfo.lzma_offset ~= nil)))

    if rec.key_init then
      sub:add(pf_key_init, rec.key_init)
    end
    if rec.key_source then
      sub:add(pf_key_source, rec.key_source)
    end
    if rec.counter_before then
      sub:add(pf_cnt_before, rec.counter_before)
      sub:add(pf_cnt_after, rec.counter_after)
    end
    if rec.who then
      sub:add_le(pf_who_gst, dec_tvb(6, 4))
      sub:add_le(pf_who_enc, dec_tvb(10, 4))
      sub:add_le(pf_who_dec, dec_tvb(14, 4))
      sub:add_le(pf_who_tag, dec_tvb(18, 2))
      sub:add_le(pf_who_tail, dec_tvb(28, 2))
    end
    sub:add(pf_plain_frame, dec_tvb(0, total_len))
    if stream_hash == HASH_COMPRESSED then
      render_compressed_details(sub, dec_tvb, total_len, rec.direction, cinfo)
    elseif total_len > MIN_FRAME_LEN then
      sub:add(pf_payload, dec_tvb(MIN_FRAME_LEN, total_len - MIN_FRAME_LEN))
    end
    return summary
  end

  function kritika_proto.init()
    sessions = {}
    frame_cache = {}
  end

  function kritika_proto.prefs_changed()
    reload_resources()
    register_ports()
  end

  function kritika_proto.dissector(tvb, pinfo, tree)
    local tvb_len = tvb:len()
    if tvb_len == 0 then
      return 0
    end
    pinfo.cols.protocol = "KRITIKA"

    local stream_id = get_stream_id(pinfo)
    local sess = get_or_create_session(stream_id)
    local role, direction, is_plaintext_port = resolve_role_and_direction(pinfo, sess)
    local fnum = pinfo.number or 0

    local stream_cache = frame_cache[stream_id]
    if not stream_cache then
      stream_cache = {}
      frame_cache[stream_id] = stream_cache
    end
    local pkt_cache = stream_cache[fnum]
    if not pkt_cache then
      pkt_cache = {}
      stream_cache[fnum] = pkt_cache
    end

    local offset = 0
    local sub_idx = 0
    local info_parts = {}

    while offset < tvb_len do
      local rem = tvb_len - offset
      if rem < 2 then
        pinfo.desegment_offset = offset
        pinfo.desegment_len = DESEGMENT_ONE_MORE_SEGMENT or -1
        return tvb_len
      end
      local total_len = tvb(offset, 2):le_uint()
      if total_len < MIN_FRAME_LEN or total_len > MAX_FRAME_BYTES then
        local msg = sformat("Malformed frame length: %d", total_len)
        local bad = tree:add(kritika_proto, tvb(offset, rem), "Kritika " .. msg)
        bad:add(pf_diag, msg)
        info_parts[#info_parts + 1] = sformat("[%s %s] %s", role, direction, msg)
        break
      end
      if rem < total_len then
        pinfo.desegment_offset = offset
        pinfo.desegment_len = total_len - rem
        return tvb_len
      end

      sub_idx = sub_idx + 1
      local frame_tvb = tvb(offset, total_len)
      local rec = pkt_cache[sub_idx]
      if not pinfo.visited or not rec then
        local raw_frame = frame_tvb:raw()
        rec = process_first_pass(sess, raw_frame, role, direction, is_plaintext_port, pinfo)
        pkt_cache[sub_idx] = rec
      end
      info_parts[#info_parts + 1] = populate_frame_tree(tree, frame_tvb, rec)
      offset = offset + total_len
    end

    if #info_parts > 0 then
      pinfo.cols.info = tconcat(info_parts, " ; ")
    end
    return offset
  end

  reload_resources()
  register_ports()

  M.proto = kritika_proto
  M.register_ports = register_ports
  M.reload_resources = reload_resources
end

return M
