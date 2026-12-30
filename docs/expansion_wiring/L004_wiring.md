# L004 6+1 协议双哈希编解码与 0x08EA 推送模块挂载说明

## 1. 模块清单（独占写锁路径）

- 生产代码目录：`server-source/src/main/java/org/jfzr/expansion/l004/`
  - `L004ProtocolModels.java`：6 条 C2S 请求、6+1 条 S2C 响应及 `L004ErrorCode` / `L004DecodeResult` 不可变模型。
  - `L004OpcodeRegistry.java`：双哈希协议号注册表、启动期 `OpcodeHash.of(...)` 自检与 `0xE727` 冲突隔离元数据。
  - `L004WirePrimitives.java`：小端数值、UTF-16LE 宽字符串、结构体/数组头安全读写原语。
  - `L004RankS2cCodec.java`：6 条 RankSystem S2C 响应的独立逐字节编解码器。
  - `L004WireCodec.java`：6+1 协议统一编解码入口（畸形/截断载荷返回明确 `L004ErrorCode`，不抛未捕获异常）。
  - `L004KirenosKnightsPush.java`：`ActorSystem::SyncKirenosKnightsInfo`（`0x08EA`）包体/NetStream 帧编解码与领奖后推送触发器。
  - `L004RankRouter.java`：双哈希路由器（`tryHandle` / `dispatch` / `dispatchDetailed`）。
- 单测文件：`server-source/src/test/java/org/jfzr/expansion/L004ProtocolWireTest.java`

## 2. 6+1 协议权威映射与 `0xE727` 隔离规则

| 协议 | 权威 C2S (`opcodes.csv`) | 历史别名 C2S | 权威 S2C | 历史 S2C | 隔离/推送说明 |
|---|---|---|---|---|---|
| `RankSystem::ReceiveKirenosReward` | `0x2359` | `0x9914` | `0xBEA6` | `0xBEA6` | `Result == 0` 时追加下发 `0x08EA` |
| `RankSystem::GetWorldBossResult` | `0x1018` | `0xB010` | `0xA1D7` | `0xA1D7` | — |
| `RankSystem::RequestMentorRankList` | `0x1E48` | `0x7FA3` | `0x2152` | `0x2152` | — |
| `RankSystem::ListWorldBossContribution` | `0x385F` | `0x8C25` | `0xE727` | `0xCF54` | `0x385F -> 0xE727`；`0x8C25 -> 0xCF54`；`0xE727` 严禁与 `InventorySystem::OpenItemPackageResult` 共用发包通道 |
| `RankSystem::RequestGuildBossRankList` | `0x6CDA` | `0xBFF5` | `0xD532` | `0xD532` | — |
| `RankSystem::RequestGuildCompetitionRankList` | `0x73E9` | `0x5D80` | `0xEAA6` | `0xEAA6` | — |
| `ActorSystem::SyncKirenosKnightsInfo` (Push) | — | — | `0x08EA` | `0x08EA` | 单字段 `KirenosKnightsLevel` (`u32`，4 字节小端) |

## 3. 次日一键挂载到 `P12WaveRouter`（精确 2 行代码）

在 `server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java` 的 `tryHandle(...)` 方法中，位于 `int opcode = packet.opcode();` 之后、`if (isRedlineOpcode(opcode) || !P12BinaryWireCodec.supportsC2s(opcode))`（第 141 行）之前，插入以下精确 2 行：

```java
if (!isRedlineOpcode(opcode) && org.jfzr.expansion.l004.L004RankRouter.tryHandle(context, clientSession, packet)) {
  return true;
}
```

说明：
- 仅当 `L004RankRouter.isEnabled()` 为 `true`（默认开启）且 `opcode` 命中 6 条权威 C2S 或 6 条历史别名时接管；其余 476+ 条 P12 路由零影响。
- `L004RankRouter` 内部继续复用了 `RankingPersistenceService.handlePacket(...)`，保证数据库语义与既有逻辑 100% 一致。

## 4. 挂载后验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l004_tc \
  server-source/src/test/java/org/jfzr/expansion/L004ProtocolWireTest.java \
  server-source/src/test/java/WorldBossMentorKirenosRankRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l004_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" org.jfzr.expansion.L004ProtocolWireTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/l004_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" WorldBossMentorKirenosRankRegression
```

## 5. 回滚说明

1. **运行期热关闭（无需重新编译）**：在 JVM 启动参数增加 `-Djfzr.expansion.l004.enabled=false`，`L004RankRouter.tryHandle(...)` 立即返回 `false`，完全回退到原有 `P12WaveRouter` 路径。
2. **代码彻底回滚**：删除 `P12WaveRouter.java` 中上述 2 行调用即可恢复原状；`org.jfzr.expansion.l004` 为零耦合独占模块，不影响任何既有代码编译与运行。
