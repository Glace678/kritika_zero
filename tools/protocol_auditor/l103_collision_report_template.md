# L103 16 位 Opcode 哈希冲突与方向/域隔离审计报告

## 1. 审计总览

- 状态: `{status}`
- P1 缺陷数量: `{p1_count}`
- 目录条目总数: `{total_entries}`（去重 16 位编号: `{distinct_opcodes}`，TBD 条目: `{tbd_entries}`）
- 16 位哈希冲突组数: `{total_collisions}`（`C2S_vs_C2S`: `{c2s_vs_c2s}`、`C2S_vs_S2C`: `{c2s_vs_s2c}`、`S2C_vs_S2C`: `{s2c_vs_s2c}`）
- 检出缺陷列表: `{defect_codes}`

## 2. OpcodeRegistry 方向/域隔离静态检查

- 源码定位: `{registry_location}`
- 是否消费 `fields[2]`（`direction`）: `{consumes_direction}`
- 是否维护分方向索引: `{has_direction_map}`
- 是否存在单表 `byId.put` 后写覆盖: `{has_single_table_put}`
- 判定结论: `{registry_verdict}`

## 3. C2S-vs-C2S 碰撞在 P12BinaryWireCodec / Phase9Wire 中的核验

- `P12BinaryWireCodec` 单维表定位: `{p12_table_location}`
- `Phase9Wire` 单维表定位: `{phase9_table_location}`

| 规范 Opcode | 系统域 | 消息名 | 下游表 | 实际登记 Opcode | 源码位置 | 核验状态 |
| --- | --- | --- | --- | --- | --- | --- |
{c2s_wire_rows}

## 4. 全部 16 位哈希冲突明细（共 {total_collisions} 组）

| Opcode | 冲突类型 | 受影响系统域 | 被后写覆盖名称 | 当前胜出名称 | CSV 行号 |
| --- | --- | --- | --- | --- | --- |
{collision_rows}
