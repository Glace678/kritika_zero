-- 【模块职责】Wireshark Kritika SBox 协议解析器：按方向分桶动态加载 opcodes.csv 并渲染全容器协议树。
-- 【上游入口与下游输出】挂载于 TCP 端口解析表，读取 opcodes.csv 构建 O(1) 索引，输出 Wireshark 协议树与 Info 摘要。
-- 【线程模型与不变量】CSV 仅在初始化或 Prefs 变更时一次性加载到内存；不修改源 CSV 或任何服务端代码，完整保留 1,614 条目与碰撞别名。
-- 【安全修改指南】修改帧头、容器解包或 LZMA 识别逻辑后，运行 python3 tools/wire_dissector/test_kritika_sbox.py 验证。

local kritika_proto = Proto("kritika", "Kritika SBox Wire Protocol")

local HEADER_LEN = 6
local MAX_FRAME_BYTES = 1048576
local HASH_NETSTREAM = 0x55E0
local HASH_COMPRESSED = 0x73DE
local HASH_ADDITIONAL = 0xFCAA
local OP_HEARTBEAT = 0x0237
local OP_WHO_ARE_YOU = 0x945D
local LZMA_MAX_PROPS_BYTE = 224
local LZMA_MAX_DICT_SIZE = 67108864
local DEFAULT_PORTS_STR = "23331,23332,23333"

local STREAM_NAMES = {
    [HASH_NETSTREAM] = "NetStream",
    [HASH_COMPRESSED] = "CompressedNetStream",
    [HASH_ADDITIONAL] = "AdditionalHeaderNetStream",
}

local f_length = ProtoField.uint16("kritika.length", "Frame Length", base.DEC)
local f_stream_hash = ProtoField.uint16("kritika.stream_hash", "Stream Hash", base.HEX)
local f_stream_type = ProtoField.string("kritika.stream_type", "Stream Type")
local f_direction = ProtoField.string("kritika.direction", "Direction")
local f_opcode = ProtoField.uint16("kritika.opcode", "Opcode", base.HEX)
local f_opcode_name = ProtoField.string("kritika.opcode_name", "Opcode Name")
local f_opcode_aliases = ProtoField.string("kritika.opcode_aliases", "Opcode Aliases")
local f_opcode_collision = ProtoField.bool("kritika.opcode_collision", "Opcode Collision")
local f_is_heartbeat = ProtoField.bool("kritika.is_heartbeat", "Is Heartbeat")
local f_is_lzma = ProtoField.bool("kritika.is_lzma", "Is LZMA Compressed")
local f_lzma_props = ProtoField.string("kritika.lzma_props", "LZMA Properties")
local f_inner_opcode = ProtoField.uint16("kritika.inner_opcode", "Inner Opcode", base.HEX)
local f_inner_opcode_name = ProtoField.string("kritika.inner_opcode_name", "Inner Opcode Name")
local f_payload = ProtoField.bytes("kritika.payload", "Payload")

kritika_proto.fields = {
    f_length,
    f_stream_hash,
    f_stream_type,
    f_direction,
    f_opcode,
    f_opcode_name,
    f_opcode_aliases,
    f_opcode_collision,
    f_is_heartbeat,
    f_is_lzma,
    f_lzma_props,
    f_inner_opcode,
    f_inner_opcode_name,
    f_payload,
}

kritika_proto.prefs.opcodes_csv_path = Pref.string(
    "opcodes.csv Path",
    "",
    "Optional explicit path to opcodes.csv (leave blank for automatic script-relative discovery)"
)
kritika_proto.prefs.server_ports = Pref.string(
    "Server TCP Ports",
    DEFAULT_PORTS_STR,
    "Comma-separated Kritika server TCP ports used for C2S/S2C direction detection"
)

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
local server_port_set = {}
local registered_ports = {}
local inferred_servers = {}

local function trim(text)
    if not text then
        return ""
    end
    return (text:gsub("^%s+", ""):gsub("%s+$", ""))
end

local function script_directory()
    if type(debug) ~= "table" or type(debug.getinfo) ~= "function" then
        return nil
    end
    local info = debug.getinfo(1, "S")
    if not info or type(info.source) ~= "string" then
        return nil
    end
    local source = info.source
    if source:sub(1, 1) == "@" then
        source = source:sub(2)
    end
    local normalized = source:gsub("\\", "/")
    return normalized:match("^(.*)/[^/]+$")
end

local function candidate_csv_paths()
    local paths = {}
    local pref_path = trim(kritika_proto.prefs.opcodes_csv_path)
    if pref_path ~= "" then
        paths[#paths + 1] = pref_path
    end
    local base_dir = script_directory()
    if base_dir then
        paths[#paths + 1] = base_dir .. "/../../server-source/src/main/resources/opcodes.csv"
        paths[#paths + 1] = base_dir .. "/../../src/main/resources/opcodes.csv"
    end
    paths[#paths + 1] = "server-source/src/main/resources/opcodes.csv"
    paths[#paths + 1] = "src/main/resources/opcodes.csv"
    return paths
end

local function open_first_existing(paths)
    for _, path in ipairs(paths) do
        local handle = io.open(path, "rb")
        if handle then
            return handle, path
        end
    end
    return nil, nil
end

local function append_unique(bucket, opcode, name)
    local list = bucket[opcode]
    if not list then
        bucket[opcode] = { name }
        return true
    end
    for _, existing in ipairs(list) do
        if existing == name then
            return false
        end
    end
    list[#list + 1] = name
    return true
end

local function parse_csv_line(line)
    local cleaned = trim(line)
    if cleaned == "" or cleaned:sub(1, 1) == "#" then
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
    if not opcode or opcode < 0 or opcode > 65535 or opcode ~= math.floor(opcode) then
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

local function load_opcode_catalog(explicit_path)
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
    local paths = explicit_path and { explicit_path } or candidate_csv_paths()
    local handle, resolved_path = open_first_existing(paths)
    if not handle then
        inject_builtin_heartbeat()
        return false
    end
    local content = handle:read("*a")
    handle:close()
    if content:sub(1, 3) == "\239\187\191" then
        content = content:sub(4)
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
    catalog_meta.path = resolved_path
    compute_catalog_stats(unique_map)
    inject_builtin_heartbeat()
    return true
end

local function refresh_server_ports()
    local tcp_table = DissectorTable.get("tcp.port")
    if tcp_table then
        for port in pairs(registered_ports) do
            tcp_table:remove(port, kritika_proto)
        end
    end
    server_port_set = {}
    registered_ports = {}
    local raw = kritika_proto.prefs.server_ports or DEFAULT_PORTS_STR
    for token in raw:gmatch("[^,%s]+") do
        local port = tonumber(token)
        if port and port >= 1 and port <= 65535 and port == math.floor(port) then
            server_port_set[port] = true
            registered_ports[port] = true
            if tcp_table then
                tcp_table:add(port, kritika_proto)
            end
        end
    end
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
    local joined = table.concat(names, " | ")
    return {
        names = names,
        primary = names[1],
        display = joined,
        aliases = joined,
        collision = (#names > 1),
        builtin = builtin_tags[opcode],
    }
end

local function conversation_endpoints(pinfo)
    local src_ep = tostring(pinfo.src) .. ":" .. tostring(pinfo.src_port)
    local dst_ep = tostring(pinfo.dst) .. ":" .. tostring(pinfo.dst_port)
    local conv_key = (src_ep < dst_ep) and (src_ep .. "<->" .. dst_ep) or (dst_ep .. "<->" .. src_ep)
    return conv_key, src_ep, dst_ep
end

local function resolve_direction(pinfo, opcode, inner_opcode)
    local src_is_srv = server_port_set[pinfo.src_port] == true
    local dst_is_srv = server_port_set[pinfo.dst_port] == true
    if dst_is_srv and not src_is_srv then
        return "C2S"
    end
    if src_is_srv and not dst_is_srv then
        return "S2C"
    end
    local conv_key, src_ep, dst_ep = conversation_endpoints(pinfo)
    if opcode == OP_WHO_ARE_YOU or inner_opcode == OP_WHO_ARE_YOU then
        inferred_servers[conv_key] = src_ep
        return "S2C"
    end
    local cached_srv = inferred_servers[conv_key]
    if cached_srv == src_ep then
        return "S2C"
    end
    if cached_srv == dst_ep then
        return "C2S"
    end
    return "UNKNOWN"
end

local function unwrap_compressed_container(tvbuf, offset, total_len, opcode)
    if total_len < 12 or opcode == OP_HEARTBEAT then
        return nil
    end
    local max_rel = total_len - 4
    for rel = 6, max_rel do
        local b0 = tvbuf(offset + rel, 1):uint()
        local b1 = tvbuf(offset + rel + 1, 1):uint()
        if b0 == 0xE0 and b1 == 0x55 then
            if rel + 4 > total_len then
                return nil
            end
            return {
                marker_offset = offset + rel,
                inner_opcode = tvbuf(offset + rel + 2, 2):le_uint(),
                payload_offset = offset + rel + 4,
                payload_len = total_len - rel - 4,
            }
        end
    end
    return nil
end

local function detect_lzma_header(tvbuf, offset, total_len)
    if total_len < HEADER_LEN + 5 then
        return nil
    end
    local props_byte = tvbuf(offset + HEADER_LEN, 1):uint()
    if props_byte > LZMA_MAX_PROPS_BYTE then
        return nil
    end
    local lc = props_byte % 9
    local lp = math.floor(props_byte / 9) % 5
    local pb = math.floor(props_byte / 45)
    if lc + lp > 4 or pb > 4 then
        return nil
    end
    local dict_size = tvbuf(offset + HEADER_LEN + 1, 4):le_uint()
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

local function render_opcode_fields(subtree, op_tvb, entry)
    local name_item = subtree:add(f_opcode_name, op_tvb, entry.display)
    if entry.collision then
        name_item:append_text(" [collision=true]")
    end
    if entry.builtin then
        name_item:append_text(" [" .. entry.builtin .. "]")
    end
    if entry.aliases then
        local alias_item = subtree:add(f_opcode_aliases, op_tvb, entry.aliases)
        if entry.collision then
            alias_item:append_text(" (collision=true)")
        end
    end
    subtree:add(f_opcode_collision, op_tvb, entry.collision)
end

local function render_compressed_body(subtree, tvbuf, offset, total_len, direction, is_hb, unwrapped, lzma)
    local payload_len = total_len - HEADER_LEN
    if is_hb then
        if payload_len > 0 then
            subtree:add(f_payload, tvbuf(offset + HEADER_LEN, payload_len))
        end
        return
    end
    if lzma then
        local lzma_tvb = tvbuf(offset + HEADER_LEN, 5)
        local desc = string.format(
            "LZMA Compressed (lc=%d, lp=%d, pb=%d, dictSize=%u)",
            lzma.lc, lzma.lp, lzma.pb, lzma.dict_size
        )
        subtree:add(f_lzma_props, lzma_tvb, desc)
    end
    if unwrapped then
        local inner_entry = lookup_opcode(direction, unwrapped.inner_opcode)
        local container_len = (offset + total_len) - unwrapped.marker_offset
        local inner_tree = subtree:add(
            kritika_proto,
            tvbuf(unwrapped.marker_offset, container_len),
            string.format("Embedded 0x55E0 Container (%s, 0x%04X)", inner_entry.display, unwrapped.inner_opcode)
        )
        local inner_op_tvb = tvbuf(unwrapped.marker_offset + 2, 2)
        inner_tree:add_le(f_inner_opcode, inner_op_tvb)
        local inner_name_item = inner_tree:add(f_inner_opcode_name, inner_op_tvb, inner_entry.display)
        if inner_entry.collision then
            inner_name_item:append_text(" [collision=true]")
        end
        if unwrapped.payload_len > 0 then
            inner_tree:add(f_payload, tvbuf(unwrapped.payload_offset, unwrapped.payload_len))
        end
    elseif payload_len > 0 then
        subtree:add(f_payload, tvbuf(offset + HEADER_LEN, payload_len))
    end
end

local function dissect_single_frame(tvbuf, offset, total_len, pinfo, root_tree)
    local stream_hash = tvbuf(offset + 2, 2):le_uint()
    local opcode = tvbuf(offset + 4, 2):le_uint()
    local stream_type = STREAM_NAMES[stream_hash] or "UnknownStream"
    local is_heartbeat = (stream_hash == HASH_COMPRESSED and opcode == OP_HEARTBEAT)
    local unwrapped = nil
    local lzma = nil
    if stream_hash == HASH_COMPRESSED and not is_heartbeat then
        unwrapped = unwrap_compressed_container(tvbuf, offset, total_len, opcode)
        lzma = detect_lzma_header(tvbuf, offset, total_len)
    end
    local inner_op = unwrapped and unwrapped.inner_opcode or nil
    local direction = resolve_direction(pinfo, opcode, inner_op)
    local entry = lookup_opcode(direction, opcode)
    local summary = string.format("[%s] %s (0x%04X, %dB, %s)", direction, entry.display, opcode, total_len, stream_type)
    local subtree = root_tree:add(kritika_proto, tvbuf(offset, total_len), "Kritika Frame: " .. summary)
    subtree:add_le(f_length, tvbuf(offset, 2))
    subtree:add_le(f_stream_hash, tvbuf(offset + 2, 2))
    subtree:add(f_stream_type, tvbuf(offset + 2, 2), stream_type)
    subtree:add(f_direction, tvbuf(offset, HEADER_LEN), direction)
    local op_tvb = tvbuf(offset + 4, 2)
    subtree:add_le(f_opcode, op_tvb)
    render_opcode_fields(subtree, op_tvb, entry)
    subtree:add(f_is_heartbeat, op_tvb, is_heartbeat)
    subtree:add(f_is_lzma, tvbuf(offset + 2, 2), lzma ~= nil)
    if stream_hash == HASH_COMPRESSED then
        render_compressed_body(subtree, tvbuf, offset, total_len, direction, is_heartbeat, unwrapped, lzma)
    elseif total_len > HEADER_LEN then
        subtree:add(f_payload, tvbuf(offset + HEADER_LEN, total_len - HEADER_LEN))
    end
    return summary
end

function kritika_proto.dissector(tvbuf, pinfo, tree)
    local total_buf_len = tvbuf:len()
    if total_buf_len == 0 then
        return 0
    end
    pinfo.cols.protocol = "KRITIKA"
    local offset = 0
    local info_parts = {}
    while offset < total_buf_len do
        local remaining = total_buf_len - offset
        if remaining < HEADER_LEN then
            pinfo.desegment_len = DESEGMENT_ONE_MORE_SEGMENT or -1
            pinfo.desegment_offset = offset
            break
        end
        local frame_len = tvbuf(offset, 2):le_uint()
        if frame_len < HEADER_LEN or frame_len > MAX_FRAME_BYTES then
            info_parts[#info_parts + 1] = string.format("[INVALID frame_len=%d at offset=%d]", frame_len, offset)
            break
        end
        if remaining < frame_len then
            pinfo.desegment_len = frame_len - remaining
            pinfo.desegment_offset = offset
            break
        end
        info_parts[#info_parts + 1] = dissect_single_frame(tvbuf, offset, frame_len, pinfo, tree)
        offset = offset + frame_len
    end
    if #info_parts > 0 then
        pinfo.cols.info = table.concat(info_parts, " ; ")
    end
    return offset
end

function kritika_proto.init()
    inferred_servers = {}
end

function kritika_proto.prefs_changed()
    load_opcode_catalog()
    refresh_server_ports()
end

load_opcode_catalog()
refresh_server_ports()

local _kritika_test_exports = {
    proto = kritika_proto,
    lookup_opcode = lookup_opcode,
    load_opcode_catalog = load_opcode_catalog,
    refresh_server_ports = refresh_server_ports,
    get_catalog = function() return catalog end,
    get_catalog_meta = function() return catalog_meta end,
    get_builtin_tags = function() return builtin_tags end,
}

return _kritika_test_exports
