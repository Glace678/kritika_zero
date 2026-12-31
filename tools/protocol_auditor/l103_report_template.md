# L103 全仓 C2S 路由覆盖与幽灵指令分级审计报告

## 1. 基线与口径说明

- **清单总条目**: {{TOTAL_ENTRIES}} 条（唯一 16 位编号 {{UNIQUE_OPCODES}} 个）
- **C2S 基线总数**: {{C2S_TOTAL}} 条（唯一 C2S 编号 {{C2S_UNIQUE_OPCODES}} 个）
- **已路由 C2S**: {{ROUTED_C2S}} 条（覆盖率 **{{COVERAGE_PCT}}**）
- **检出幽灵 C2S**: **{{GHOST_TOTAL}}** 条
  - 一级（完全零引用业务指令）: **{{TIER_ZERO_REF_COUNT}}** 条
  - 二级（短名命中但编号不符的异号指令）: **{{TIER_MISMATCHED_COUNT}}** 条
  - 三级（`DevEnvSystem` 内部调试指令）: **{{TIER_DEVENV_COUNT}}** 条
- **扫描范围**: {{SCANNED_JAVA_FILES}} 个业务 Java 文件 + `p12_wire_schemas.tsv` + `Phase9Wire.java`
- **显式剔除元数据表**: {{EXCLUDED_METADATA_FILES}}
- **口径差异说明**: {{DISCREPANCY_NOTE}}
- **最小复现帧头格式**: `FrameCodec` 6 字节小端帧头 `06 00 E0 55 <op_lo> <op_hi>`（`totalLength=6`, `HASH_NETSTREAM=0x55E0`, 空包体）。

---

## 2. 幽灵 C2S 分级清单

### 2.1 一级：完全零引用业务指令（{{TIER_ZERO_REF_COUNT}} 条）

> 官方 C2S 编号在 `p12_wire_schemas.tsv`、`Phase9Wire.java` 及全部非元数据 Java 代码中均无引用，且未以异号形式登记。

{{TIER_ZERO_REF_TABLE}}

### 2.2 二级：短名命中但编号不符的异号指令（{{TIER_MISMATCHED_COUNT}} 条）

> 官方 C2S 编号无路由承接，但相同系统与短名在 `p12_wire_schemas.tsv` 或 `Phase9Wire.java` 中被登记为其他编号，导致客户端发送官方编号时落入未路由黑洞。

{{TIER_MISMATCHED_TABLE}}

### 2.3 三级：`DevEnvSystem` 内部调试指令（{{TIER_DEVENV_COUNT}} 条）

> 客户端开发/内存剖析/作弊调试指令，生产服通常按策略忽略或禁用。

{{TIER_DEVENV_TABLE}}

---

## 3. 全量异号登记与碰撞核查（共 {{REG_MISMATCH_TOTAL}} 条）

> 包含上述二级幽灵指令，以及因 16 位哈希碰撞或别名兜底导致官方编号被其他指令占用、但自身在 `p12_wire_schemas.tsv` / `Phase9Wire.java` 中异号登记的条目（例如 `Phase9Wire.java:L61` 将 `UseSoulStone` 登记为 `0x4496`，官方公式真值 `0x4498` 与 `MarketSystem::RequestProductList` 碰撞）。

{{REG_MISMATCH_TABLE}}
