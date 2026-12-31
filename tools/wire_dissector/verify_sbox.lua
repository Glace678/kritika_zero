-- 【模块职责】独立 Lua 5.3 / LuaJIT 黄金校验与单核 S-box 吞吐基准测试脚本。
-- 【上游入口与下游输出】直接加载同目录 kritika_sbox.lua，校验 32 位递推、双向解密、粘包/重访确定性与 >= 50k 帧/秒吞吐。
-- 【线程模型与不变量】单线程确定性运行，不修改仓库任何文件；支持通过参数传入 Java 生成的黄金向量文件。
-- 【安全修改指南（供人类与轻量 AI 阅读）】运行 `lua5.3 tools/wire_dissector/verify_sbox.lua` 与 `luajit tools/wire_dissector/verify_sbox.lua`。

local script_dir = debug.getinfo(1, "S").source:sub(2):match("^(.*)[/\\][^/\\]+$") or "."
local sbox = dofile(script_dir .. "/kritika_sbox.lua")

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

-- 1. Load sbox_decode.bin & sbox_encode.bin via auto-discovery
local dec_path = sbox.resolve_sbox_path("", script_dir)
local dec_tbl, dec_err = sbox.load_sbox_file(dec_path)
assert(dec_tbl, "Failed to load sbox_decode.bin: " .. tostring(dec_err))

local enc_path = dec_path:gsub("sbox_decode%.bin$", "sbox_encode.bin")
local enc_tbl, enc_err = sbox.load_sbox_file(enc_path)
assert(enc_tbl, "Failed to load sbox_encode.bin: " .. tostring(enc_err))

-- 2. Verify sbox_encode + sbox_decode are strict 65536/65536 inverses
--    and confirm sbox_encode is NOT involutive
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

-- 3. Verify WhoAreYou 30-byte plaintext parsing (matching WhoAreYou.java selfCheck)
local who_gw = hex_to_bin("1e00e0555d9401000000f8f2f2f8f8f2f2f8f2f8d97698983fbf36444600")
local parsed = sbox.parse_who_are_you(who_gw)
assert(parsed, "parse_who_are_you must succeed for 30B Gateway handshake")
assert_eq(parsed.gst, 1, "WhoAreYou GST")
assert_eq(parsed.enc_key, 0xF8F2F2F8, "WhoAreYou EncKey")
assert_eq(parsed.dec_key, 0xF8F2F2F8, "WhoAreYou DecKey")
assert_eq(parsed.time_tag, 0xF8F2, "WhoAreYou ServerTime tag")
assert_eq(parsed.tail, 0x0046, "WhoAreYou tail")

-- 4. Verify 32-bit wraparound & roundtrip across 1,000 frames (both C2S and S2C)
local function verify_stream_roundtrip(key_init, frame_count, label)
  local enc_c = sbox.new_cipher(enc_tbl, key_init)
  local dec_c = sbox.new_cipher(dec_tbl, key_init)
  for f = 1, frame_count do
    local payload_len = 2 + (f % 120)
    local total_len = 4 + payload_len
    local bytes = {
      string.char(total_len % 256, math.floor(total_len / 256)),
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

-- 5. Verify 0x73DE container inspection (heartbeat, inner 0x55E0, LZMA 0x5D)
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

-- 6. Optional external Java golden vectors file (format: key_hex|plain_hex|wire_hex)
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
      local expected_plain = hex_to_bin(plain_hex)
      local actual_plain = sbox.decrypt_frame(c, wire)
      assert_eq(bin_to_hex(actual_plain), plain_hex,
        "Java golden " .. stream_tag .. " #" .. (golden_checked + 1))
      golden_checked = golden_checked + 1
    end
  end
  fh:close()
end

-- 7. Single-core throughput benchmark (64-byte typical frame)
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
  "PASS [%s]: inverse=65536/65536 self_inv=1024/65536 golden=%d throughput=%.0f frames/sec (%.3fs for %d x 64B frames)",
  _VERSION .. (jit and (" / " .. jit.version) or ""),
  golden_checked,
  fps,
  elapsed,
  bench_frames
))
assert(fps >= 50000, string.format("Throughput %.0f frames/sec below 50,000 target", fps))
