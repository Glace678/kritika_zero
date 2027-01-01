-- 【模块职责】校准版 Wireshark/tshark Lua 协议解析器，按 FrameCodec 与 RawLzmaCodec 最新契约解析 0x73DE 与边界上限。
-- 【上游入口与下游输出】由 Wireshark/tshark、lua_wireshark_stub.lua 或 l101_test_codec_limits.py 加载，读取 sbox_decode.bin 与 opcodes.csv。
-- 【线程模型与不变量】按 TCP 流维护 C2S/S2C 独立 32 位计数器并首遍缓存明文；LZMA 仅做 5 字节元数据校验以保持 >=50,000 帧/秒吞吐。
-- 【安全修改指南】修改帧长上限、0x73DE 解包或 LZMA 字典上限后，运行 python3 tools/wire_dissector/l101_test_codec_limits.py --temp-pcap 验证。

local PROTO_NAME = "kritika_sbox"
local HEADER_LEN = 6
local MAX_FRAME_U16 = 65535
local HASH_NETSTREAM = 0x55E0
local HASH_COMPRESSED = 0x73DE
local HASH_ADDITIONAL = 0xFCAA
local OP_WHOAREYOU = 0x945D
local OP_HEARTBEAT = 0x0237
local LZMA_MAX_PROPS_BYTE = 224
local LZMA_MIN_DICT_SIZE = 4096
local LZMA_MAX_DICT_SIZE = 4194304
local U32_MOD = 4294967296

local proto = Proto(PROTO_NAME, "Kritika Zero S-box Wire Protocol (L101 Calibrated)")

local STREAM_NAMES = {
  [HASH_NETSTREAM] = "NETSTREAM (0x55E0)",
  [HASH_COMPRESSED] = "COMPRESSED (0x73DE)",
  [HASH_ADDITIONAL] = "ADDITIONAL (0xFCAA)",
}

local f_total_len = ProtoField.uint16(PROTO_NAME .. ".total_len", "Total Length", base.DEC)
local f_stream_hash = ProtoField.uint16(PROTO_NAME .. ".stream_hash", "Stream Hash", base.HEX, STREAM_NAMES)
local f_container = ProtoField.string(PROTO_NAME .. ".container_type", "Container Type")
local f_direction = ProtoField.string(PROTO_NAME .. ".direction", "Direction")
local f_encrypted = ProtoField.bool(PROTO_NAME .. ".encrypted", "Encrypted")
local f_counter = ProtoField.uint32(PROTO_NAME .. ".key_counter", "S-box Counter", base.HEX)
local f_opcode = ProtoField.uint16(PROTO_NAME .. ".opcode", "Opcode", base.HEX)
local f_opcode_name = ProtoField.string(PROTO_NAME .. ".opcode_name", "Opcode Name")
local f_payload = ProtoField.bytes(PROTO_NAME .. ".payload", "Decrypted Payload")
local f_plain_frame = ProtoField.bytes(PROTO_NAME .. ".plain_frame", "Plaintext Frame")
local f_inner_opcode = ProtoField.uint16(PROTO_NAME .. ".inner_opcode", "Inner Opcode", base.HEX)
local f_inner_name = ProtoField.string(PROTO_NAME .. ".inner_opcode_name", "Inner Opcode Name")
local f_lzma_props = ProtoField.bytes(PROTO_NAME .. ".lzma_props", "LZMA Properties (5B)")
local f_lzma_dict_size = ProtoField.uint32(PROTO_NAME .. ".lzma_dict_size", "LZMA Dictionary Size", base.DEC)
local f_codec_anomaly = ProtoField.string(PROTO_NAME .. ".codec_anomaly", "Codec Limit Anomaly")
local f_way_gst = ProtoField.uint32(PROTO_NAME .. ".whoareyou_gst", "WhoAreYou GST", base.DEC)
local f_way_enc = ProtoField.uint32(PROTO_NAME .. ".whoareyou_enc_key", "WhoAreYou EncKey", base.HEX)
local f_way_dec = ProtoField.uint32(PROTO_NAME .. ".whoareyou_dec_key", "WhoAreYou DecKey", base.HEX)

proto.fields = {
  f_total_len, f_stream_hash, f_container, f_direction, f_encrypted,
  f_counter, f_opcode, f_opcode_name, f_payload, f_plain_frame,
  f_inner_opcode, f_inner_name, f_lzma_props, f_lzma_dict_size,
  f_codec_anomaly, f_way_gst, f_way_enc, f_way_dec,
}

local function script_dir()
  local info = debug and debug.getinfo(1, "S")
  local src = info and info.source or ""
  if src:sub(1, 1) == "@" then
    src = src:sub(2)
  end
  return src:match("^(.*)[/\\]") or "."
end

local BASE_DIR = script_dir()
local DEFAULT_SBOX = BASE_DIR .. "/../../server-source/src/main/resources/sbox_decode.bin"
local DEFAULT_OPCODES = BASE_DIR .. "/../../server-source/src/main/resources/opcodes.csv"

proto.prefs.ports = Pref.string("TCP Ports", "23331,23332,23333", "Comma-separated Kritika Zero TCP ports")
proto.prefs.sbox_decode_path = Pref.string("sbox_decode.bin Path", DEFAULT_SBOX, "Path to 65536-byte sbox_decode.bin")
proto.prefs.opcodes_csv_path = Pref.string("opcodes.csv Path", DEFAULT_OPCODES, "Path to opcodes.csv")
proto.prefs.default_key_init = Pref.uint("Default KeyInit", 0xF8F2F2F8, "Fallback unsigned 32-bit keyInit")

local function bxor_int(a, b)
  local res, bitval = 0, 1
  while a > 0 or b > 0 do
    if (a % 2) ~= (b % 2) then
      res = res + bitval
    end
    a = math.floor(a / 2)
    b = math.floor(b / 2)
    bitval = bitval * 2
  end
  return res
end

local ROW_TERM = {}
for b = 0, 255 do
  ROW_TERM[b] = bxor_int(73 * b, 21)
end

local function row_of(k)
  local b1 = math.floor(k / 256) % 256
  local b2 = math.floor(k / 65536) % 256
  local b3 = math.floor(k / 16777216) % 256
  return ((k % 256) + 4 + ROW_TERM[b1] + ROW_TERM[b2] + ROW_TERM[b3]) % 256
end

local sbox_dec = nil
local opcodes_by_dir = { C2S = {}, S2C = {}, ANY = {} }
local server_ports = {}
local streams = {}

local function parse_ports(port_str)
  local map = {}
  for token in tostring(port_str):gmatch("[^,%s]+") do
    local p = tonumber(token)
    if p and p > 0 and p <= 65535 then
      map[p] = true
    end
  end
  return map
end

local function load_sbox(path)
  local f = io.open(path, "rb")
  if not f then
    error("l101_kritika_sbox: failed to open sbox_decode.bin at " .. tostring(path))
  end
  local raw = f:read("*a")
  f:close()
  if not raw or #raw ~= 65536 then
    error("l101_kritika_sbox: sbox_decode.bin must be 65536 bytes, got " .. tostring(raw and #raw or 0))
  end
  local tbl = {}
  for i = 1, 65536 do
    tbl[i] = string.byte(raw, i)
  end
  return tbl
end

local function load_opcodes(path)
  local tbl = { C2S = {}, S2C = {}, ANY = {} }
  local f = io.open(path, "r")
  if not f then
    return tbl
  end
  for line in f:lines() do
    local trimmed = line:match("^%s*(.-)%s*$")
    if trimmed ~= "" and trimmed:sub(1, 1) ~= "#" then
      local code_s, name_s, dir_s = trimmed:match("^([^,]+),([^,]+),([^,]*)")
      local id = code_s and tonumber(code_s)
      if id and name_s then
        local name = name_s:match("^%s*(.-)%s*$")
        local dir = (dir_s or ""):match("^%s*(.-)%s*$")
        local bucket = tbl[dir] or tbl.ANY
        bucket[id] = bucket[id] and (bucket[id] .. " | " .. name) or name
        tbl.ANY[id] = tbl.ANY[id] or name
      end
    end
  end
  f:close()
  return tbl
end

local function lookup_opcode(direction, opcode)
  if opcode == OP_WHOAREYOU then
    return "WhoAreYou"
  end
  if opcode == OP_HEARTBEAT then
    return "Heartbeat"
  end
  local bucket = opcodes_by_dir[direction]
  if bucket and bucket[opcode] then
    return bucket[opcode]
  end
  return opcodes_by_dir.ANY[opcode] or string.format("UNKNOWN_0x%04X", opcode)
end

local function decrypt_tail(raw_bytes, start_idx, count, counter)
  local out = {}
  local k = counter % U32_MOD
  local pos = start_idx
  local remaining = count
  while remaining > 0 do
    local span = 256 - (k % 256)
    if span > remaining then
      span = remaining
    end
    local r = row_of(k)
    for j = 0, span - 1 do
      local b = string.byte(raw_bytes, pos + j)
      local idx = ((r + j) % 256) * 256 + b + 1
      out[#out + 1] = string.char(sbox_dec[idx])
    end
    pos = pos + span
    remaining = remaining - span
    k = (k + span) % U32_MOD
  end
  return table.concat(out), k
end

local function read_u16_le(s, idx)
  local b0, b1 = string.byte(s, idx, idx + 1)
  return b0 + b1 * 256
end

local function read_u32_le(s, idx)
  local b0, b1, b2, b3 = string.byte(s, idx, idx + 3)
  return b0 + b1 * 256 + b2 * 65536 + b3 * 16777216
end

local function is_known_hash(h)
  return h == HASH_NETSTREAM or h == HASH_COMPRESSED or h == HASH_ADDITIONAL
end

local function validate_frame_length(frame_len)
  if frame_len < HEADER_LEN then
    return false, "LEN_TOO_SMALL"
  end
  if frame_len > MAX_FRAME_U16 then
    return false, "LEN_TOO_LARGE"
  end
  return true, nil
end

local function unwrap_embedded_netstream(plain_frame)
  local total_len = #plain_frame
  if total_len < HEADER_LEN * 2 or total_len > MAX_FRAME_U16 then
    return nil
  end
  if read_u16_le(plain_frame, 1) ~= total_len then
    return nil
  end
  if read_u16_le(plain_frame, 3) ~= HASH_COMPRESSED then
    return nil
  end
  if read_u16_le(plain_frame, 5) == OP_HEARTBEAT then
    return nil
  end
  local inner_total_len = read_u16_le(plain_frame, 7)
  local inner_hash = read_u16_le(plain_frame, 9)
  if inner_total_len < HEADER_LEN or inner_hash ~= HASH_NETSTREAM then
    return nil
  end
  if HEADER_LEN + inner_total_len ~= total_len then
    return nil
  end
  return {
    inner_total_len = inner_total_len,
    inner_opcode = read_u16_le(plain_frame, 11),
    inner_payload = plain_frame:sub(13),
  }
end

local function inspect_lzma_header(plain_frame)
  if #plain_frame < HEADER_LEN + 5 then
    return nil, nil
  end
  local props_byte = string.byte(plain_frame, 7)
  if props_byte > LZMA_MAX_PROPS_BYTE then
    return nil, nil
  end
  local lc = props_byte % 9
  local lp = math.floor(props_byte / 9) % 5
  local pb = math.floor(props_byte / 45)
  if lc + lp > 4 or pb > 4 then
    return nil, nil
  end
  local dict_size = read_u32_le(plain_frame, 8)
  if dict_size > LZMA_MAX_DICT_SIZE then
    return nil, "LZMA_DICT_EXCEEDS_LIMIT", dict_size
  end
  if dict_size < LZMA_MIN_DICT_SIZE then
    return nil, "LZMA_DICT_TOO_SMALL", dict_size
  end
  return {
    props_raw = plain_frame:sub(7, 11),
    lc = lc,
    lp = lp,
    pb = pb,
    dict_size = dict_size,
  }, nil, dict_size
end

local function inspect_compressed(plain_frame, direction, info)
  if info.opcode == OP_HEARTBEAT then
    info.container = "COMPRESSED_HEARTBEAT"
    return info
  end
  local unwrapped = unwrap_embedded_netstream(plain_frame)
  if unwrapped then
    info.container = "COMPRESSED_EMBEDDED_NETSTREAM"
    info.inner_opcode = unwrapped.inner_opcode
    info.inner_name = lookup_opcode(direction, unwrapped.inner_opcode)
    info.inner_payload = unwrapped.inner_payload
    return info
  end
  local lzma, lzma_err, dict_size = inspect_lzma_header(plain_frame)
  if lzma then
    info.container = "COMPRESSED_LZMA"
    info.lzma_props = lzma.props_raw
    info.lzma_dict_size = lzma.dict_size
    return info
  end
  if lzma_err then
    info.container = "COMPRESSED_LZMA_ANOMALY"
    info.codec_anomaly = lzma_err
    info.lzma_dict_size = dict_size
    return info
  end
  info.container = "COMPRESSED_RAW"
  return info
end

local function inspect_container(stream_hash, plain_frame, direction)
  local ok_len, len_err = validate_frame_length(#plain_frame)
  if not ok_len then
    return {
      container = "INVALID_FRAME_LENGTH",
      opcode = 0,
      opcode_name = "INVALID",
      codec_anomaly = len_err,
    }
  end
  local opcode = read_u16_le(plain_frame, 5)
  local info = {
    container = "NETSTREAM",
    opcode = opcode,
    opcode_name = lookup_opcode(direction, opcode),
    inner_opcode = nil,
    inner_name = nil,
    inner_payload = nil,
    lzma_props = nil,
    lzma_dict_size = nil,
    codec_anomaly = nil,
  }
  if stream_hash == HASH_ADDITIONAL then
    info.container = "ADDITIONAL"
    return info
  end
  if stream_hash == HASH_COMPRESSED then
    return inspect_compressed(plain_frame, direction, info)
  end
  return info
end

local function ensure_loaded()
  if not sbox_dec then
    sbox_dec = load_sbox(proto.prefs.sbox_decode_path)
    opcodes_by_dir = load_opcodes(proto.prefs.opcodes_csv_path)
    server_ports = parse_ports(proto.prefs.ports)
  end
end

local function get_stream_key(pinfo)
  local src = tostring(pinfo.src)
  local dst = tostring(pinfo.dst)
  local sp = tonumber(pinfo.src_port) or 0
  local dp = tonumber(pinfo.dst_port) or 0
  if src < dst or (src == dst and sp <= dp) then
    return src .. ":" .. sp .. "<->" .. dst .. ":" .. dp
  end
  return dst .. ":" .. dp .. "<->" .. src .. ":" .. sp
end

local function get_direction(pinfo)
  local sp = tonumber(pinfo.src_port) or 0
  local dp = tonumber(pinfo.dst_port) or 0
  if server_ports[dp] then
    return "C2S"
  end
  if server_ports[sp] then
    return "S2C"
  end
  return (sp > dp) and "C2S" or "S2C"
end

local function get_stream_state(pinfo)
  local key = get_stream_key(pinfo)
  local st = streams[key]
  if not st then
    local def_key = tonumber(proto.prefs.default_key_init) or 0xF8F2F2F8
    st = {
      encrypted = false,
      c2s_counter = def_key % U32_MOD,
      s2c_counter = def_key % U32_MOD,
      cache = {},
    }
    streams[key] = st
  end
  return st
end

local function dissect_one_frame(raw_frame, direction, st)
  local total_len = read_u16_le(raw_frame, 1)
  local stream_hash = read_u16_le(raw_frame, 3)
  local rec = {
    total_len = total_len,
    stream_hash = stream_hash,
    direction = direction,
    encrypted = false,
    counter_before = 0,
    plain_frame = raw_frame,
  }
  if (not st.encrypted) and direction == "S2C" and total_len == 30
      and stream_hash == HASH_NETSTREAM and read_u16_le(raw_frame, 5) == OP_WHOAREYOU then
    rec.way_gst = read_u32_le(raw_frame, 7)
    rec.way_enc = read_u32_le(raw_frame, 11)
    rec.way_dec = read_u32_le(raw_frame, 15)
    st.c2s_counter = rec.way_enc % U32_MOD
    st.s2c_counter = rec.way_dec % U32_MOD
    st.encrypted = true
  elseif st.encrypted then
    rec.encrypted = true
    local cur = (direction == "C2S") and st.c2s_counter or st.s2c_counter
    rec.counter_before = cur
    local plain_tail, next_k = decrypt_tail(raw_frame, 5, total_len - 4, cur)
    rec.plain_frame = raw_frame:sub(1, 4) .. plain_tail
    if direction == "C2S" then
      st.c2s_counter = next_k
    else
      st.s2c_counter = next_k
    end
  end
  local cinfo = inspect_container(stream_hash, rec.plain_frame, direction)
  rec.container = cinfo.container
  rec.opcode = cinfo.opcode
  rec.opcode_name = cinfo.opcode_name
  rec.inner_opcode = cinfo.inner_opcode
  rec.inner_name = cinfo.inner_name
  rec.lzma_props = cinfo.lzma_props
  rec.lzma_dict_size = cinfo.lzma_dict_size
  rec.codec_anomaly = cinfo.codec_anomaly
  return rec
end

local function emit_frame_tree(tree, tvb, offset, rec)
  local sub = tree:add(proto, tvb(offset, rec.total_len),
    string.format("Kritika Frame [%s] %s 0x%04X (%s) len=%d",
      rec.direction, rec.container, rec.opcode, rec.opcode_name, rec.total_len))
  sub:add_le(f_total_len, tvb(offset, 2))
  sub:add_le(f_stream_hash, tvb(offset + 2, 2))
  sub:add(f_container, rec.container)
  sub:add(f_direction, rec.direction)
  sub:add(f_encrypted, rec.encrypted)
  sub:add(f_counter, rec.counter_before)
  sub:add(f_opcode, rec.opcode)
  sub:add(f_opcode_name, rec.opcode_name)
  sub:add(f_plain_frame, ByteArray.new(rec.plain_frame, true):tvb("Plaintext Frame")())
  if rec.total_len > HEADER_LEN then
    sub:add(f_payload, ByteArray.new(rec.plain_frame:sub(7), true):tvb("Payload")())
  end
  if rec.inner_opcode then
    sub:add(f_inner_opcode, rec.inner_opcode)
    sub:add(f_inner_name, rec.inner_name)
  end
  if rec.lzma_props then
    sub:add(f_lzma_props, ByteArray.new(rec.lzma_props, true):tvb("LZMA Props")())
  end
  if rec.lzma_dict_size then
    sub:add(f_lzma_dict_size, rec.lzma_dict_size)
  end
  if rec.codec_anomaly then
    sub:add(f_codec_anomaly, rec.codec_anomaly)
  end
  if rec.way_gst then
    sub:add(f_way_gst, rec.way_gst)
    sub:add(f_way_enc, rec.way_enc)
    sub:add(f_way_dec, rec.way_dec)
  end
end

function proto.init()
  streams = {}
  sbox_dec = nil
  ensure_loaded()
end

function proto.dissector(tvb, pinfo, tree)
  ensure_loaded()
  local total_avail = tvb:len()
  if total_avail == 0 then
    return 0
  end
  local direction = get_direction(pinfo)
  local st = get_stream_state(pinfo)
  local pkt_num = pinfo.number
  local cached = st.cache[pkt_num]
  local offset = 0
  local frame_idx = 0
  local records = cached or {}

  while offset < total_avail do
    local rem = total_avail - offset
    if rem < HEADER_LEN then
      pinfo.desegment_offset = offset
      pinfo.desegment_len = DESEGMENT_ONE_MORE_SEGMENT
      return offset
    end
    local frame_len = tvb(offset, 2):le_uint()
    local stream_hash = tvb(offset + 2, 2):le_uint()
    local ok_len = validate_frame_length(frame_len)
    if (not ok_len) or (not is_known_hash(stream_hash)) then
      return offset
    end
    if rem < frame_len then
      pinfo.desegment_offset = offset
      pinfo.desegment_len = frame_len - rem
      return offset
    end
    frame_idx = frame_idx + 1
    local rec = records[frame_idx]
    if not rec then
      rec = dissect_one_frame(tvb(offset, frame_len):raw(), direction, st)
      records[frame_idx] = rec
    end
    emit_frame_tree(tree, tvb, offset, rec)
    offset = offset + frame_len
  end

  if not cached then
    st.cache[pkt_num] = records
  end
  pinfo.cols.protocol = "KRITIKA_SBOX"
  return offset
end

local function register_ports()
  ensure_loaded()
  local tcp_table = DissectorTable.get("tcp.port")
  for port in pairs(server_ports) do
    tcp_table:add(port, proto)
  end
end

function proto.prefs_changed()
  sbox_dec = nil
  register_ports()
end

register_ports()

return {
  proto = proto,
  row_of = row_of,
  decrypt_tail = decrypt_tail,
  ensure_loaded = ensure_loaded,
  validate_frame_length = validate_frame_length,
  unwrap_embedded_netstream = unwrap_embedded_netstream,
  inspect_lzma_header = inspect_lzma_header,
  inspect_container = inspect_container,
  MAX_FRAME_U16 = MAX_FRAME_U16,
  LZMA_MIN_DICT_SIZE = LZMA_MIN_DICT_SIZE,
  LZMA_MAX_DICT_SIZE = LZMA_MAX_DICT_SIZE,
}
