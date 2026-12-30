# L004 双哈希编解码与 0x08EA 推送模块挂载指南

## 1. 模块概览
本模块位于独占包 `org.jfzr.expansion.l004`，无侵入承接 `opcodes.csv` 中 6 条冷门 `RankSystem` C2S 真实协议、对应 6 条历史测试别名以及 `ActorSystem::SyncKirenosKnightsInfo`（`0x08EA`）S2C 推送：

| 协议名 | 真实 C2S (`opcodes.csv`) | 历史别名 C2S | 真实 S2C | 历史别名 S2C | 备注 |
| --- | --- | --- | --- | --- | --- |
| `ReceiveKirenosReward` | `0x2359` | `0x9914` | `0xBEA6` | `0xBEA6` | `0x2359` 领奖成功（`Result == 0`）后追加推送 `0x08EA` |
| `GetWorldBossResult` | `0x1018` | `0xB010` | `0xA1D7` | `0xA1D7` | 个人/公会双段摘要独立编码 |
| `RequestMentorRankList` | `0x1E48` | `0x7FA3` | `0x2152` | `0x2152` | 师徒榜数组元素类型 `Apple::MentorRankInfo` |
| `ListWorldBossContribution` | `0x385F` | `0x8C25` | `0xE727` | `0xCF54` | `0xE727` 与 `InventorySystem::OpenItemPackageResult` 同号，仅在 `0x385F` 回复上下文下发 |
| `RequestGuildBossRankList` | `0x6CDA` | `0xBFF5` | `0xD532` | `0xD532` | 公会/成员双数组 |
| `RequestGuildCompetitionRankList` | `0x73E9` | `0x5D80` | `0xEAA6` | `0xEAA6` | `Infos` 数组 + `MyRank` 结构体 |
| `SyncKirenosKnightsInfo` (Push) | — | — | `0x08EA` | `0x08EA` | `KirenosKnightsLevel|u32|0|0`（4 字节小端） |

## 2. 次日一键挂载（精确 2 行注册代码）
在 `server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java` 的 `tryHandle(GameContext, Session, Packet)` 方法中，在 `if (isRedlineOpcode(opcode) || !P12BinaryWireCodec.supportsC2s(opcode))` **之前**（约第 141 行前）插入以下精确 2 行：

```java
    if (org.jfzr.expansion.l004.L004RankRouter.tryHandle(context, clientSession, packet)) {
      return true;
    }
```

### 挂载说明与 `0xE727` 上下文隔离
1. 真实客户端发送 `0x2359`、`0x1018`、`0x1E48`、`0x385F`、`0x6CDA`、`0x73E9` 时，将直接命中 `L004RankRouter.tryHandle(...)`，不再因 `P12BinaryWireCodec.supportsC2s(opcode) == false` 而被丢弃。
2. `ListWorldBossContribution` 严格按来源分流：`0x385F -> 0xE727`，`0x8C25 -> 0xCF54`。`0xE727` 仅在 `RankSystem` 直接回包路径产出，不进入 `InventorySystem::OpenItemPackageResult` 道具开包发包路径。
3. 历史回归用例发送 `0x9914`（`ReceiveKirenosReward` 别名）时仅回发单包 `0xBEA6`，保持 `WorldBossMentorKirenosRankRegression` 零回归；真实客户端 `0x2359` 领奖成功后回发 `0xBEA6` 并立即下发 `0x08EA`。

## 3. 验收命令
```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/tc \
  server-source/src/test/java/org/jfzr/expansion/L004ProtocolWireTest.java \
  server-source/src/test/java/WorldBossMentorKirenosRankRegression.java
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L004ProtocolWireTest
LC_ALL=C.UTF-8 java -Xmx512m -cp "/tmp/tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  WorldBossMentorKirenosRankRegression
```

## 4. 回滚说明
- **运行期热关闭（无需重新编译）**：JVM 启动参数增加 `-Djfzr.expansion.l004=false`，`L004RankRouter.tryHandle` 立即返回 `false`，完全恢复挂载前行为。
- **代码回滚**：删除 `P12WaveRouter.java` 中插入的 2 行 `L004RankRouter.tryHandle(...)` 调用，或直接移除独占目录 `server-source/src/main/java/org/jfzr/expansion/l004/`、`server-source/src/test/java/org/jfzr/expansion/L004ProtocolWireTest.java` 与本文件即可零残留还原。
