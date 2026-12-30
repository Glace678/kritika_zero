# 分级奖励与账号副本限次协议号分歧兼容策略

## 1. 分歧清单

对比 `server-source/src/main/resources/p12_wire_schemas.tsv`（L321, L331）与 `server-source/src/main/resources/opcodes.csv`（L618, L899, L1059, L1381），存在以下 3 处协议号分歧（`ListAccountStageLimit` C2S `0xD9DC` 一致）：

| 协议名 | 方向 | `p12_wire_schemas.tsv`（当前线协议） | `opcodes.csv`（`hash16(md5)`） | 当前策略 |
| --- | --- | --- | --- | --- |
| `StageSystem::RequestGradedReward` | C2S | `0x7408` (`29704`) | `0xA97D` | 保留 `0x7408`，预留 `0xA97D` 别名检查点 |
| `StageSystem::GradedRewardStageEnd` | S2C | `0x33B0` (`13232`) | `0x8FF0` | 保留 `0x33B0`，预留 `0x8FF0` 别名检查点 |
| `StageSystem::ListAccountStageLimit` | S2C | `0x70C4` (`28868`) | `0x6040` | 保留 `0x70C4`，预留 `0x6040` 别名检查点 |
| `StageSystem::ListAccountStageLimit` | C2S | `0xD9DC` (`55772`) | `0xD9DC` | 双方一致 |

## 2. 兼容策略与实测客户端检查点

1. **保持现有回归基线**：继续以 `0x7408 -> 0x33B0` 与 `0xD9DC -> 0x70C4` 作为 `P12CombatStageService`、`p12_wire_schemas.tsv` 及既有回归套件（`LoopG12StageRankingEventRegression`、`StageRankingHardeningRegression`、`P12AllWavesRegression`）的权威路由，避免破坏既有二进制录制与线协议解码。
2. **代码检查点**：`StageGradedRewardStore.opcodeAliasCheckpoints()` 显式登记上述 3 组 `(wireSchemaOpcode, formulaHashOpcode)` 映射，供回归测试锁定与后续实测客户端抓包核对。
3. **后续实机核验步骤**：若实机客户端抓包确认发送 `0xA97D` 或期望 `0x8FF0` / `0x6040`，可在 `P12BinaryWireCodec` / `StageVisitRequests` 层基于上述检查点启用兼容别名映射，无需改动 `StageGradedRewardStore` 业务与事务逻辑。
