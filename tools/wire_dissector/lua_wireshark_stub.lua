-- 【模块职责】无 tshark 环境下运行 kritika_sbox.lua 的轻量 Wireshark API 桩与吞吐基准工具。
-- 【上游入口与下游输出】由 test_kritika_sbox.py 在层级 2（lua/luajit 可用）调用，读取 PCAP 并输出 JSON。
-- 【线程模型与不变量】单线程按 PCAP 顺序重组 TCP 载荷，严格遵循 desegment_len/desegment_offset 契约。
-- 【安全修改指南】保持与 Wireshark Lua API 兼容，改动后运行 test_kritika_sbox.py --require-lua 回归。

DESEGMENT_ONE_MORE_SEGMENT = 0x0FFFFFFF
base = { DEC = 1, HEX = 2 }

local registered_ports = {}
local captured_frames = {}

local function to_hex(str)
  return (str:gsub(".", function(c)
    return string.format("%02x", string.byte(c))
  end))
end

local function json_escape(s)
  return tostring(s):gsub("\\", "\\\\"):gsub('"', '\\"')
end

local TvbRange = {}
TvbRange.__index = TvbRange
function TvbRange.new(data, off, len)
  return setmetatable({ _data = data, _off = off, _len = len }, TvbRange)
end
function TvbRange:len() return self._len end
function TvbRange:raw() return self._data:sub(self._off + 1, self._off + self._len) end
function TvbRange:le_uint()
  local s = self:raw()
  local val, mul = 0, 1
  for i = 1, #s do
    val = val + string.byte(s, i) * mul
    mul = mul * 256
  end
  return val
end

local Tvb = {}
Tvb.__index = Tvb
function Tvb.new(data)
  return setmetatable({ _data = data }, Tvb)
end
function Tvb:len() return #self._data end
function Tvb:__call(off, len)
  off = off or 0
  len = len or (#self._data - off)
  return TvbRange.new(self._data, off, len)
end

ByteArray = {}
function ByteArray.new(raw, _is_raw)
  return {
    tvb = function(_, _name)
      return Tvb.new(raw)
    end,
  }
end

ProtoField = {}
local function make_field(ftype, abbr, name)
  return { ftype = ftype, abbr = abbr, name = name }
end
function ProtoField.uint16(abbr, name) return make_field("uint16", abbr, name) end
function ProtoField.uint32(abbr, name) return make_field("uint32", abbr, name) end
function ProtoField.string(abbr, name) return make_field("string", abbr, name) end
function ProtoField.bool(abbr, name) return make_field("bool", abbr, name) end
function ProtoField.bytes(abbr, name) return make_field("bytes", abbr, name) end

Pref = {}
function Pref.string(_label, default_val) return default_val end
function Pref.uint(_label, default_val) return default_val end

DissectorTable = {}
function DissectorTable.get(_name)
  return {
    add = function(_, port, proto)
      registered_ports[port] = proto
    end,
  }
end

function Proto(name, desc)
  return { name = name, desc = desc, fields = {}, prefs = {} }
end

local function make_tree(sink)
  local node = { _sink = sink }
  function node:add(field_or_proto, val_or_range)
    if type(field_or_proto) == "table" and field_or_proto.abbr then
      local key = field_or_proto.abbr:match("%.([^.]+)$") or field_or_proto.abbr
      if type(val_or_range) == "table" and val_or_range.raw then
        self._sink[key] = to_hex(val_or_range:raw())
      else
        self._sink[key] = val_or_range
      end
      return node
    end
    local rec = {}
    captured_frames[#captured_frames + 1] = rec
    return make_tree(rec)
  end
  function node:add_le(field, range)
    local key = field.abbr:match("%.([^.]+)$") or field.abbr
    self._sink[key] = range:le_uint()
    return node
  end
  return node
end

local function u16_be(s, i)
  local a, b = string.byte(s, i, i + 1)
  return a * 256 + b
end

local function u32_le(s, i)
  local a, b, c, d = string.byte(s, i, i + 3)
  return a + b * 256 + c * 65536 + d * 16777216
end

local function parse_pcap(path)
  local f = assert(io.open(path, "rb"))
  local data = f:read("*a")
  f:close()
  assert(u32_le(data, 1) == 0xA1B2C3D4, "Unsupported PCAP magic")
  local pos = 25
  local packets = {}
  while pos + 15 <= #data do
    local incl_len = u32_le(data, pos + 8)
    local pkt = data:sub(pos + 16, pos + 15 + incl_len)
    pos = pos + 16 + incl_len
    if #pkt >= 54 and u16_be(pkt, 13) == 0x0800 then
      local ihl = (string.byte(pkt, 15) % 16) * 4
      local ip_proto = string.byte(pkt, 24)
      if ip_proto == 6 then
        local src_ip = string.format("%d.%d.%d.%d", string.byte(pkt, 27, 30))
        local dst_ip = string.format("%d.%d.%d.%d", string.byte(pkt, 31, 34))
        local tcp_off = 15 + ihl
        local sp = u16_be(pkt, tcp_off)
        local dp = u16_be(pkt, tcp_off + 2)
        local tcp_hdr = math.floor(string.byte(pkt, tcp_off + 12) / 16) * 4
        local ip_total = u16_be(pkt, 17)
        local payload_len = ip_total - ihl - tcp_hdr
        if payload_len > 0 then
          local payload = pkt:sub(tcp_off + tcp_hdr, tcp_off + tcp_hdr + payload_len - 1)
          packets[#packets + 1] = {
            src = src_ip, dst = dst_ip, src_port = sp, dst_port = dp, payload = payload,
          }
        end
      end
    end
  end
  return packets
end

local function replay_pcap(pcap_path, dissector_mod, bench_frames)
  local packets = parse_pcap(pcap_path)
  local pending = {}
  local pkt_num = 0
  for _, pkt in ipairs(packets) do
    local proto = registered_ports[pkt.dst_port] or registered_ports[pkt.src_port]
    if proto then
      pkt_num = pkt_num + 1
      local flow = pkt.src .. ":" .. pkt.src_port .. "->" .. pkt.dst .. ":" .. pkt.dst_port
      local buf = (pending[flow] or "") .. pkt.payload
      local pinfo = {
        number = pkt_num,
        src = pkt.src,
        dst = pkt.dst,
        src_port = pkt.src_port,
        dst_port = pkt.dst_port,
        desegment_offset = 0,
        desegment_len = 0,
        cols = {},
      }
      local root = make_tree({})
      local consumed = proto.dissector(Tvb.new(buf), pinfo, root)
      if pinfo.desegment_len and pinfo.desegment_len > 0 then
        pending[flow] = buf:sub((pinfo.desegment_offset or 0) + 1)
      elseif consumed and consumed < #buf then
        pending[flow] = buf:sub(consumed + 1)
      else
        pending[flow] = ""
      end
    end
  end

  local sample = string.rep("\x5A", 32)
  local k = 0xF8F2F2F8
  local t0 = os.clock()
  for _ = 1, bench_frames do
    _, k = dissector_mod.decrypt_tail(sample, 1, 32, k)
  end
  local elapsed = math.max(os.clock() - t0, 1e-6)
  return captured_frames, bench_frames / elapsed
end

local pcap_path = arg[1]
local script_path = arg[2]
local bench_frames = tonumber(arg[3]) or 100000
assert(pcap_path and script_path, "Usage: lua lua_wireshark_stub.lua <pcap> <kritika_sbox.lua> [bench_frames]")

local mod = dofile(script_path)
local frames, fps = replay_pcap(pcap_path, mod, bench_frames)

io.write('{"frames":[')
for i, rec in ipairs(frames) do
  if i > 1 then io.write(",") end
  io.write(string.format(
    '{"direction":"%s","container":"%s","opcode":%d,"opcode_name":"%s","plain_frame":"%s","encrypted":%s,"inner_opcode":%s,"lzma_props":%s}',
    json_escape(rec.direction or ""),
    json_escape(rec.container_type or ""),
    tonumber(rec.opcode) or 0,
    json_escape(rec.opcode_name or ""),
    json_escape(rec.plain_frame or ""),
    rec.encrypted and "true" or "false",
    rec.inner_opcode and tostring(rec.inner_opcode) or "null",
    rec.lzma_props and ('"' .. json_escape(rec.lzma_props) .. '"') or "null"
  ))
end
io.write(string.format('],"bench_frames":%d,"frames_per_sec":%.2f}\n', bench_frames, fps))
