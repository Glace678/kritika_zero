-- 【模块职责】原生 Wireshark Lua S-box 实时解密解析器与纯 Lua 双向流密码核心。
-- 【上游入口与下游输出】Wireshark/tshark 按 TCP 端口分派帧流；独立 Lua 桩直接加载导出核心做黄金回归与吞吐测试。
-- 【线程模型与不变量】按 tcp.stream 隔离 C2S/S2C 计数器，仅在首遍扫描推进状态并缓存，双方向统一查 sbox_decode.bin。
-- 【安全修改指南（供人类与轻量 AI 阅读）】修改后跑 verify_sbox.lua（Lua 5.3/LuaJIT）与 tshark 双遍合成 PCAP 回放。

local sbyte = string.byte
local schar = string.char
local ssub = string.sub
local sformat = string.format
local tconcat = table.concat

-- ---------------------------------------------------------------------------
-- 1. Cross-version 32-bit bitwise layer (Lua 5.2 bit32 / LuaJIT bit / Lua 5.3+)
-- ---------------------------------------------------------------------------
local band, bxor, rshift, to_u32

if bit32 then
  local b32_band = bit32.band
  local b32_bxor = bit32.bxor
  local b32_rshift = bit32.rshift
  band = b32_band
  bxor = b32_bxor
  rshift = b32_rshift
  to_u32 = function(v)
    return b32_band(v, 0xFFFFFFFF)
  end
elseif bit then
  local lj_band = bit.band
  local lj_bxor = bit.bxor
  local lj_rshift = bit.rshift
  band = lj_band
  bxor = lj_bxor
  rshift = lj_rshift
  to_u32 = function(v)
    local u = lj_band(v, 0xFFFFFFFF)
    if u < 0 then
      return u + 4294967296
    end
    return u
  end
else
  local loader = load or loadstring
  band = assert(loader("return function(a, b) return a & b end"))()
  bxor = assert(loader("return function(a, b) return a ~ b end"))()
  rshift = assert(loader("return function(a, n) return (a & 0xFFFFFFFF) >> n end"))()
  to_u32 = assert(loader("return function(v) return v & 0xFFFFFFFF end"))()
end

-- ---------------------------------------------------------------------------
-- 2. Protocol constants & precomputed byte-to-char lookup table
-- ---------------------------------------------------------------------------
local DEFAULT_KEY = 0xF8F2F2F8
local DEFAULT_GATEWAY_PORT = 23332
local DEFAULT_GAME_PORT = 23331
local DEFAULT_WORLDSTATUS_PORT = 23333

local TABLE_SIZE = 65536
local MIN_FRAME_LEN = 6
local CRYPT_OFFSET = 4

local HASH_NETSTREAM = 0x55E0
local HASH_COMPRESSED = 0x73DE
local HASH_ADDITIONAL = 0xFCAA

local OP_WHO_ARE_YOU = 0x945D
local OP_HEARTBEAT = 0x0237
local WHO_ARE_YOU_LEN = 30

local STREAM_NAMES = {
  [HASH_NETSTREAM] = "NetStream",
  [HASH_COMPRESSED] = "CompressedNetStream",
  [HASH_ADDITIONAL] = "AdditionalHeaderNetStream",
}

local BYTE_CHAR = {}
for i = 0, 255 do
  BYTE_CHAR[i] = schar(i)
end

-- ---------------------------------------------------------------------------
-- 3. Pure-Lua S-box core (bit-exact with org.jfzr.crypto.SboxCryptor)
-- ---------------------------------------------------------------------------
local function row_of(k)
  local u = to_u32(k)
  local b1 = band(rshift(u, 8), 0xFF)
  local b2 = band(rshift(u, 16), 0xFF)
  local b3 = band(rshift(u, 24), 0xFF)
  local acc = band(u, 0xFF) + 4
    + bxor(73 * b1, 21)
    + bxor(73 * b2, 21)
    + bxor(73 * b3, 21)
  return band(acc, 0xFF)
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
    return nil, sformat("invalid sbox_decode.bin size at %s: expected %d, got %d",
      path, TABLE_SIZE, raw and #raw or 0)
  end
  local tbl = {}
  for i = 1, TABLE_SIZE do
    tbl[i] = sbyte(raw, i)
  end
  return tbl, nil
end

local function get_script_dir()
  if not debug or not debug.getinfo then
    return "."
  end
  local src = debug.getinfo(1, "S").source
  if not src then
    return "."
  end
  if ssub(src, 1, 1) == "@" then
    src = ssub(src, 2)
  end
  local dir = src:match("^(.*)[/\\][^/\\]+$")
  return dir or "."
end

local function file_exists(path)
  local fh = io.open(path, "rb")
  if fh then
    fh:close()
    return true
  end
  return false
end

local function resolve_sbox_path(preferred_path, script_dir)
  if preferred_path and preferred_path ~= "" then
    return preferred_path
  end
  local base = script_dir or get_script_dir()
  local candidates = {
    base .. "/../../server-source/src/main/resources/sbox_decode.bin",
    base .. "/../../src/main/resources/sbox_decode.bin",
    "server-source/src/main/resources/sbox_decode.bin",
    "src/main/resources/sbox_decode.bin",
  }
  for i = 1, #candidates do
    if file_exists(candidates[i]) then
      return candidates[i]
    end
  end
  return candidates[1]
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
    k = (k + span) % 4294967296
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

local function read_u16_le(buf, zero_off)
  local b0, b1 = sbyte(buf, zero_off + 1, zero_off + 2)
  return b0 + b1 * 256
end

local function read_u32_le(buf, zero_off)
  local b0, b1, b2, b3 = sbyte(buf, zero_off + 1, zero_off + 4)
  return b0 + b1 * 256 + b2 * 65536 + b3 * 16777216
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

local function inspect_container_73de(plain_frame)
  local len = #plain_frame
  if len < MIN_FRAME_LEN or read_u16_le(plain_frame, 2) ~= HASH_COMPRESSED then
    return nil
  end
  local opcode = read_u16_le(plain_frame, 4)
  if opcode == OP_HEARTBEAT then
    return { kind = "heartbeat" }
  end
  if len >= 12 then
    local max_off = len - 4
    for off = 6, max_off do
      local b0, b1 = sbyte(plain_frame, off + 1, off + 2)
      if b0 == 0xE0 and b1 == 0x55 then
        return {
          kind = "inner_netstream",
          inner_offset = off,
          inner_opcode = read_u16_le(plain_frame, off + 2),
        }
      end
    end
  end
  if len >= 11 then
    local max_lzma = len - 5
    for off = 6, max_lzma do
      if sbyte(plain_frame, off + 1) == 0x5D then
        return {
          kind = "lzma_marker",
          lzma_offset = off,
        }
      end
    end
  end
  return { kind = "compressed_raw" }
end

local function parse_hex_u32(text, fallback)
  if not text or text == "" then
    return to_u32(fallback)
  end
  local trimmed = text:match("^%s*(.-)%s*$")
  local val = tonumber(trimmed)
  if not val then
    return to_u32(fallback)
  end
  return to_u32(val)
end

local M = {
  DEFAULT_KEY = DEFAULT_KEY,
  DEFAULT_GATEWAY_PORT = DEFAULT_GATEWAY_PORT,
  DEFAULT_GAME_PORT = DEFAULT_GAME_PORT,
  DEFAULT_WORLDSTATUS_PORT = DEFAULT_WORLDSTATUS_PORT,
  HASH_NETSTREAM = HASH_NETSTREAM,
  HASH_COMPRESSED = HASH_COMPRESSED,
  HASH_ADDITIONAL = HASH_ADDITIONAL,
  OP_WHO_ARE_YOU = OP_WHO_ARE_YOU,
  OP_HEARTBEAT = OP_HEARTBEAT,
  to_u32 = to_u32,
  row_of = row_of,
  load_sbox_file = load_sbox_file,
  resolve_sbox_path = resolve_sbox_path,
  new_cipher = new_cipher,
  decrypt_bytes = decrypt_bytes,
  decrypt_frame = decrypt_frame,
  read_u16_le = read_u16_le,
  read_u32_le = read_u32_le,
  parse_who_are_you = parse_who_are_you,
  inspect_container_73de = inspect_container_73de,
  parse_hex_u32 = parse_hex_u32,
}

-- ---------------------------------------------------------------------------
-- 4. Wireshark Dissector Registration (guarded so standalone Lua can load M)
-- ---------------------------------------------------------------------------
if Proto then
  local kritika_proto = Proto("kritika_sbox", "Kritika S-box Wire Protocol")

  local pf_length = ProtoField.uint16("kritika_sbox.length", "Frame Length", base.DEC)
  local pf_stream = ProtoField.uint16("kritika_sbox.stream_hash", "Stream Hash", base.HEX, STREAM_NAMES)
  local pf_opcode = ProtoField.uint16("kritika_sbox.opcode", "Opcode (Decrypted)", base.HEX)
  local pf_direction = ProtoField.string("kritika_sbox.direction", "Direction")
  local pf_role = ProtoField.string("kritika_sbox.role", "Service Role")
  local pf_encrypted = ProtoField.bool("kritika_sbox.encrypted", "Stream Encrypted")
  local pf_key_init = ProtoField.uint32("kritika_sbox.key_init", "Key Init", base.HEX)
  local pf_key_source = ProtoField.string("kritika_sbox.key_source", "Key Source")
  local pf_cnt_before = ProtoField.uint32("kritika_sbox.counter_before", "Counter Before", base.HEX)
  local pf_cnt_after = ProtoField.uint32("kritika_sbox.counter_after", "Counter After", base.HEX)
  local pf_who_gst = ProtoField.uint32("kritika_sbox.who.gst", "WhoAreYou GameServiceType", base.DEC)
  local pf_who_enc = ProtoField.uint32("kritika_sbox.who.enc_key", "WhoAreYou EncKey (C2S)", base.HEX)
  local pf_who_dec = ProtoField.uint32("kritika_sbox.who.dec_key", "WhoAreYou DecKey (S2C)", base.HEX)
  local pf_who_tag = ProtoField.uint16("kritika_sbox.who.time_tag", "WhoAreYou ServerTime Tag", base.HEX)
  local pf_who_tail = ProtoField.uint16("kritika_sbox.who.tail", "WhoAreYou Tail", base.HEX)
  local pf_cont_kind = ProtoField.string("kritika_sbox.container.kind", "0x73DE Container Kind")
  local pf_cont_inner_op = ProtoField.uint16("kritika_sbox.container.inner_opcode", "Inner 0x55E0 Opcode", base.HEX)
  local pf_cont_lzma_off = ProtoField.uint32("kritika_sbox.container.lzma_offset", "LZMA Header Offset (0x5D)", base.DEC)
  local pf_plain_frame = ProtoField.bytes("kritika_sbox.decrypted_frame", "Decrypted Frame")
  local pf_plain_body = ProtoField.bytes("kritika_sbox.decrypted_body", "Decrypted Payload")
  local pf_diag = ProtoField.string("kritika_sbox.diagnostic", "Diagnostic")

  kritika_proto.fields = {
    pf_length, pf_stream, pf_opcode, pf_direction, pf_role, pf_encrypted,
    pf_key_init, pf_key_source, pf_cnt_before, pf_cnt_after,
    pf_who_gst, pf_who_enc, pf_who_dec, pf_who_tag, pf_who_tail,
    pf_cont_kind, pf_cont_inner_op, pf_cont_lzma_off,
    pf_plain_frame, pf_plain_body, pf_diag,
  }

  kritika_proto.prefs.gateway_port = Pref.uint("Gateway Port", DEFAULT_GATEWAY_PORT, "Gateway server TCP port")
  kritika_proto.prefs.game_port = Pref.uint("Game Port", DEFAULT_GAME_PORT, "Game server TCP port")
  kritika_proto.prefs.worldstatus_port = Pref.uint("WorldStatus Port", DEFAULT_WORLDSTATUS_PORT, "Plaintext WorldStatus TCP port")
  kritika_proto.prefs.sbox_decode_path = Pref.string("sbox_decode.bin Path", "", "Optional override path to 65536-byte sbox_decode.bin")
  kritika_proto.prefs.force_key_override = Pref.bool("Force Key Override", false, "Ignore WhoAreYou keys and force configured override keys")
  kritika_proto.prefs.override_c2s_key = Pref.string("Override C2S Key", "0xF8F2F2F8", "Hex or decimal u32 key for C2S uplink")
  kritika_proto.prefs.override_s2c_key = Pref.string("Override S2C Key", "0xF8F2F2F8", "Hex or decimal u32 key for S2C downlink")

  local f_tcp_stream = Field.new("tcp.stream")
  local script_dir = get_script_dir()
  local sbox_table = nil
  local sbox_error = nil
  local registered_ports = {}
  local sessions = {}
  local frame_cache = {}

  local function reload_sbox()
    local path = resolve_sbox_path(kritika_proto.prefs.sbox_decode_path, script_dir)
    sbox_table, sbox_error = load_sbox_file(path)
  end

  local function register_ports()
    local tcp_table = DissectorTable.get("tcp.port")
    for port in pairs(registered_ports) do
      tcp_table:remove(port, kritika_proto)
    end
    registered_ports = {}
    local ports = {
      kritika_proto.prefs.gateway_port,
      kritika_proto.prefs.game_port,
      kritika_proto.prefs.worldstatus_port,
    }
    for i = 1, #ports do
      local p = ports[i]
      if p and p > 0 and not registered_ports[p] then
        tcp_table:add(p, kritika_proto)
        registered_ports[p] = true
      end
    end
  end

  local function resolve_role_and_direction(pinfo)
    local src_p = pinfo.src_port
    local dst_p = pinfo.dst_port
    local gw = kritika_proto.prefs.gateway_port
    local gm = kritika_proto.prefs.game_port
    local ws = kritika_proto.prefs.worldstatus_port
    if src_p == gw then return "Gateway", "S2C", false end
    if dst_p == gw then return "Gateway", "C2S", false end
    if src_p == gm then return "Game", "S2C", false end
    if dst_p == gm then return "Game", "C2S", false end
    if src_p == ws then return "WorldStatus", "S2C", true end
    if dst_p == ws then return "WorldStatus", "C2S", true end
    return "Unknown", "C2S", false
  end

  local function get_stream_id(pinfo)
    local sf = f_tcp_stream()
    if sf then
      return tostring(sf.value)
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
        c2s_cipher = nil,
        s2c_cipher = nil,
        c2s_key_init = DEFAULT_KEY,
        s2c_key_init = DEFAULT_KEY,
        key_source = "default",
      }
      sessions[stream_id] = sess
    end
    return sess
  end

  local function init_session_ciphers(sess, c2s_key, s2c_key, source_label)
    sess.c2s_key_init = to_u32(c2s_key)
    sess.s2c_key_init = to_u32(s2c_key)
    sess.key_source = source_label
    if sbox_table then
      sess.c2s_cipher = new_cipher(sbox_table, sess.c2s_key_init)
      sess.s2c_cipher = new_cipher(sbox_table, sess.s2c_key_init)
    end
  end

  local function process_first_pass(sess, raw_frame, role, direction, is_plaintext_port)
    local rec = {
      role = role,
      direction = direction,
      encrypted = false,
      plain_bytes = raw_frame,
      key_init = nil,
      key_source = nil,
      counter_before = nil,
      counter_after = nil,
      who = nil,
      sbox_error = nil,
    }
    if is_plaintext_port then
      return rec
    end
    if direction == "S2C" and not sess.handshake_seen then
      local who = parse_who_are_you(raw_frame)
      if who then
        sess.handshake_seen = true
        rec.who = who
        if kritika_proto.prefs.force_key_override then
          init_session_ciphers(
            sess,
            parse_hex_u32(kritika_proto.prefs.override_c2s_key, DEFAULT_KEY),
            parse_hex_u32(kritika_proto.prefs.override_s2c_key, DEFAULT_KEY),
            "override"
          )
        else
          init_session_ciphers(sess, who.enc_key, who.dec_key, "WhoAreYou")
        end
        rec.key_init = sess.s2c_key_init
        rec.key_source = sess.key_source
        return rec
      end
    end
    if not sbox_table then
      rec.sbox_error = sbox_error or "sbox_decode.bin not loaded"
      return rec
    end
    if not sess.c2s_cipher then
      if kritika_proto.prefs.force_key_override then
        init_session_ciphers(
          sess,
          parse_hex_u32(kritika_proto.prefs.override_c2s_key, DEFAULT_KEY),
          parse_hex_u32(kritika_proto.prefs.override_s2c_key, DEFAULT_KEY),
          "override"
        )
      else
        init_session_ciphers(sess, DEFAULT_KEY, DEFAULT_KEY, "default")
      end
    end
    local cipher = (direction == "C2S") and sess.c2s_cipher or sess.s2c_cipher
    rec.encrypted = true
    rec.key_init = cipher.key_init
    rec.key_source = sess.key_source
    rec.counter_before = cipher.counter
    rec.plain_bytes = decrypt_frame(cipher, raw_frame)
    rec.counter_after = cipher.counter
    return rec
  end

  local function populate_frame_tree(tree, frame_tvb, rec)
    local plain = rec.plain_bytes
    local total_len = read_u16_le(plain, 0)
    local stream_hash = read_u16_le(plain, 2)
    local opcode = read_u16_le(plain, 4)
    local label = sformat("Kritika [%s %s] len=%d stream=0x%04X op=0x%04X%s",
      rec.role, rec.direction, total_len, stream_hash, opcode,
      rec.who and " (WhoAreYou)" or (rec.encrypted and " [DEC]" or " [PLAIN]"))
    local sub = tree:add(kritika_proto, frame_tvb, label)
    sub:add(pf_role, rec.role)
    sub:add(pf_direction, rec.direction)
    sub:add(pf_encrypted, rec.encrypted)
    sub:add_le(pf_length, frame_tvb(0, 2))
    sub:add_le(pf_stream, frame_tvb(2, 2))

    if rec.sbox_error then
      sub:add(pf_diag, rec.sbox_error)
      return opcode
    end

    local dec_ba = ByteArray.new(plain, true)
    local dec_tvb = dec_ba:tvb("Kritika Decrypted")
    sub:add_le(pf_opcode, dec_tvb(4, 2))

    if rec.key_init then
      sub:add(pf_key_init, rec.key_init)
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
    if stream_hash == HASH_COMPRESSED then
      local cinfo = inspect_container_73de(plain)
      if cinfo then
        sub:add(pf_cont_kind, cinfo.kind)
        if cinfo.inner_opcode then
          sub:add_le(pf_cont_inner_op, dec_tvb(cinfo.inner_offset + 2, 2))
        elseif cinfo.lzma_offset then
          sub:add(pf_cont_lzma_off, cinfo.lzma_offset)
        end
      end
    end
    sub:add(pf_plain_frame, dec_tvb(0, total_len))
    if total_len > MIN_FRAME_LEN then
      sub:add(pf_plain_body, dec_tvb(MIN_FRAME_LEN, total_len - MIN_FRAME_LEN))
    end
    return opcode
  end

  function kritika_proto.init()
    sessions = {}
    frame_cache = {}
  end

  function kritika_proto.prefs_changed()
    reload_sbox()
    register_ports()
  end

  function kritika_proto.dissector(tvb, pinfo, tree)
    local tvb_len = tvb:len()
    if tvb_len == 0 then
      return 0
    end
    pinfo.cols.protocol = "KRITIKA"

    local stream_id = get_stream_id(pinfo)
    local role, direction, is_plaintext_port = resolve_role_and_direction(pinfo)
    local sess = get_or_create_session(stream_id)
    local fnum = pinfo.number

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
    local summary_ops = {}

    while offset < tvb_len do
      local rem = tvb_len - offset
      if rem < 2 then
        pinfo.desegment_offset = offset
        pinfo.desegment_len = DESEGMENT_ONE_MORE_SEGMENT
        return tvb_len
      end
      local total_len = tvb(offset, 2):le_uint()
      if total_len < MIN_FRAME_LEN then
        local bad = tree:add(kritika_proto, tvb(offset, rem),
          sformat("Kritika Malformed frame length: %d (< %d)", total_len, MIN_FRAME_LEN))
        bad:add(pf_diag, sformat("Malformed frame length: %d (< %d)", total_len, MIN_FRAME_LEN))
        pinfo.cols.info = sformat("[%s %s] Malformed frame length=%d", role, direction, total_len)
        return tvb_len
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
        rec = process_first_pass(sess, raw_frame, role, direction, is_plaintext_port)
        pkt_cache[sub_idx] = rec
      end
      local op = populate_frame_tree(tree, frame_tvb, rec)
      summary_ops[#summary_ops + 1] = sformat("0x%04X", op)
      offset = offset + total_len
    end

    if #summary_ops > 0 then
      pinfo.cols.info = sformat("[%s %s] %s", role, direction, tconcat(summary_ops, ", "))
    end
    return offset
  end

  reload_sbox()
  register_ports()
end

return M
