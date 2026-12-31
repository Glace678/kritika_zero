# L103 C2S 协议解码安全审计报告

- **扫描根目录**: `{source_root}`
- **扫描 Java 文件数**: `{files_scanned}`
- **P0 截断崩溃/OOM 缺陷总数**: `{p0_total}`（无界容器 OOM: `{p0_oom_count}`，原始数组越界: `{p0_bounds_count}`）
- **P2 未消费尾字节文件数**: `{p2_trailing_count}`
- **CI 门禁结论**: `{gate_status}`

> 说明：报告中的最小复现十六进制载荷仅用于本地与 CI 单元测试验证解码器 fail-closed 行为，不包含任何网络发包逻辑。

## P0 截断崩溃/OOM（CI 阻断）

### 1. 无界容器预分配（`P0_UNBOUNDED_CONTAINER_OOM`）

{p0_oom_section}

### 2. 原始数组字节拼装缺失边界校验（`P0_UNCHECKED_BOUNDS`）

{p0_bounds_section}

## P2 未消费尾字节（分级治理）

### 3. 业务域 `PacketReader` 缺失尾字节断言（`P2_UNCONSUMED_TRAILING_BYTES`）

{p2_trailing_section}
