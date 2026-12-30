# Kritika Zero S-box Wire Dissector & Synthetic PCAP Self-Test (`tools/wire_dissector/`)

自包含的 Kritika Zero / JFZR 协议 Wireshark Lua 解析器、合成 PCAP 炮台与三层降级自测校验器。

## 目录结构与 200 路零冲突隔离约定

全部新增与生成产物严格限定于 `tools/wire_dissector/`，**零触碰** `server-source/src/main/`、`server-source/src/test/`、仓库根目录 `README.md` 或任何其他目录：

- `kritika_sbox.lua` — Wireshark / tshark Lua 协议解析器（兼容 Lua 5.2 / 5.3 / 5.4 / LuaJIT，零外部依赖）。
- `lua_wireshark_stub.lua` — 轻量 Wireshark API 桩，用于在无 `tshark` 但具备 `lua`/`luajit` 的节点直接回放 PCAP 并执行 100,000 帧单核吞吐门禁（`>= 50,000` 帧/秒）。
- `test_kritika_sbox.py` — 一键自测入口（调用同目录只读模块 `java_golden.py` 与 `pcap_builder.py`）：
  1. 校验 `sbox_encode.bin` 非对合性与 `sbox_decode.bin` 严格互逆（65,536 项全量）。
  2. 将只读 `SboxCryptor.java` / `ICryptor.java` 编译至 `tempfile.TemporaryDirectory()`（绝不在 `server-source/` 遗留 `.class`），生成 Java 黄金密文向量。
  3. 使用纯 Python `struct` 生成标准 libpcap（`0xA1B2C3D4`）Ethernet/IPv4/TCP 合成抓包 `fixtures/l101_synthetic_golden.pcap` 并校验 RFC 791/793 校验和。
  4. 校验 `opcodes.csv` 全部 1,614 条记录映射无丢失。
  5. 执行三层自适应回放校验与单核 100,000 帧吞吐基准。
- `fixtures/l101_synthetic_golden.pcap` — 固定黄金合成 PCAP 夹具，覆盖 5 类协议场景：
  - **(a)** 30 字节明文 `WhoAreYou`（`0x945D`，`GST=1`，`EncKey=DecKey=0xF8F2F2F8`）+ C2S/S2C 双向加密帧；
  - **(b)** 单 TCP 段内多帧粘包（C2S 3 帧粘包 + S2C 3 帧粘包）；
  - **(c)** TCP 分片（1 字节切片、6 字节帧头跨段拆分为 3+N、帧体跨 3 段拆分）；
  - **(d)** 全容器类型：`0x55E0`（`NETSTREAM`）、`0x73DE` 心跳（`0x0237`）、`0x73DE` 内嵌 `0xE0 0x55` 容器、`0x73DE` 5 字节 LZMA 属性头（`0x5D 00 00 01 00`）、`0xFCAA`（`ADDITIONAL`）；
  - **(e)** 连续 1,000 帧双向递推（500 C2S + 500 S2C，`keyInit=0xFFFFFE00` 跨越 32 位边界 `0xFFFFFFFF -> 0x00000000` 回绕）。

## Wireshark / tshark 加载与 Prefs 配置

### tshark 命令行加载

```bash
tshark -r tools/wire_dissector/fixtures/l101_synthetic_golden.pcap \
  -X lua_script:tools/wire_dissector/kritika_sbox.lua \
  -Y kritika_sbox \
  -T fields \
  -e frame.number \
  -e kritika_sbox.direction \
  -e kritika_sbox.container_type \
  -e kritika_sbox.opcode \
  -e kritika_sbox.opcode_name
```

如需自定义端口或资源路径，可通过 `-o` 覆盖 Prefs：

```bash
tshark -r capture.pcap \
  -X lua_script:tools/wire_dissector/kritika_sbox.lua \
  -o "kritika_sbox.ports:23331,23332,23333" \
  -o "kritika_sbox.sbox_decode_path:server-source/src/main/resources/sbox_decode.bin" \
  -o "kritika_sbox.opcodes_csv_path:server-source/src/main/resources/opcodes.csv" \
  -o "kritika_sbox.default_key_init:4176671480"
```

### Wireshark GUI 加载

1. 将 `tools/wire_dissector/kritika_sbox.lua` 复制到 Wireshark 个人插件目录（`Help -> About Wireshark -> Folders -> Personal Lua Plugins`），或启动时传入 `-X lua_script:tools/wire_dissector/kritika_sbox.lua`。
2. 在 `Edit -> Preferences -> Protocols -> KRITIKA_SBOX` 中可调整：
   - **TCP Ports**：默认 `23331,23332,23333`（对应 `config.properties` 中的 Game / Gateway / WorldStatus 端口）。
   - **sbox_decode.bin Path**：默认自动相对脚本定位到 `../../server-source/src/main/resources/sbox_decode.bin`。
   - **opcodes.csv Path**：默认自动相对脚本定位到 `../../server-source/src/main/resources/opcodes.csv`。
   - **Default KeyInit**：默认 `0xF8F2F2F8`（当抓包未包含起始 `WhoAreYou` 帧时的兜底初值）。

## 三层自适应自测运行命令

```bash
# 默认自适应模式：自动按 tshark -> lua/luajit 桩 -> python_fallback 三层降级执行，退出码 0
python3 tools/wire_dissector/test_kritika_sbox.py

# 严格 Lua CI 门禁：若既无 tshark 也无 lua/luajit，直接返回非 0 退出码
python3 tools/wire_dissector/test_kritika_sbox.py --require-lua

# 严格 tshark CI 门禁：若无 tshark，直接返回非 0 退出码
python3 tools/wire_dissector/test_kritika_sbox.py --require-tshark

# 将合成 PCAP 写入系统临时目录（不修改 fixtures/）并导出 JSON 报告
python3 tools/wire_dissector/test_kritika_sbox.py --temp-pcap --json-report /tmp/kritika_sbox_report.json
```

### 三层降级语义（杜绝静默假绿）

| 层级 | 检测条件 | 执行内容 | 报告标识 |
| --- | --- | --- | --- |
| 层级 1 | 存在 `tshark` | 调用 `tshark -X lua_script:tools/wire_dissector/kritika_sbox.lua -T json` 逐帧比对 Java 黄金明文、Opcode、方向与容器（0 字节偏差） | `runtime_mode=tshark_native` |
| 层级 2 | 无 `tshark`，存在 `luajit`/`lua` | 通过 `lua_wireshark_stub.lua` 加载同一份 `kritika_sbox.lua` 回放 PCAP 逐帧比对，并校验单核 100,000 帧吞吐 `>= 50,000` 帧/秒 | `runtime_mode=lua_stub (...)` |
| 层级 3 | 无 `tshark` 且无 `lua`/`luajit` | 执行 Java 黄金密文校验 + PCAP 校验和回读 + `kritika_sbox.lua` 静态语法/契约检查 + Python 参考实现逐字节对照 + 1,614 条 `opcodes.csv` 覆盖检查 + Python 单核吞吐实测，并显式标注 `deferred_checks` 待在完整节点补跑 | `runtime_mode=python_fallback (tshark/lua absent)` |
