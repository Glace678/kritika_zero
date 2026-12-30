# L017 世界 Boss 统一 7 协议路由次日接线指南

## 1. 权威协议映射与 L004 隔离边界

| 协议名 | 权威 C2S (`opcodes.csv`) | 历史兼容 C2S | 权威 S2C | 归属 |
| :--- | :--- | :--- | :--- | :--- |
| `RankSystem::GetWorldBossInfo` | `0xB804` | `0xC356` | `0xD479` | L017 (`P4ReadOnlyQueries`) |
| `RankSystem::GetWorldBossReward` | `0xE45A` | `0x4BB9` | `0x9ED3` | L017 (`P4ReadOnlyQueries`) |
| `RankSystem::GetWorldBossIndividualRank` | `0x0547` | — | `0x979A` | L017 (`P12WaveRouter`) |
| `RankSystem::GetWorldBossGuildRank` | `0x0806` | — | `0x921A` | L017 (`P12WaveRouter`) |
| `RankSystem::GetWorldBossIndividualMyRank` | `0x1032` | — | `0xCDCA` | L017 (`P12WaveRouter`) |
| `RankSystem::ReceiveWorldBossDamageReward` | `0xB3CB` | `0x7C2B` | `0x138C` | L017 (`P12WaveRouter`) |
| `RaidSystem::RefreshWorldBoss` | `0x1ABF` | — | 推送 `0xD479` + `0x9ED3` | L017 (`P12WaveRouter`) |
| `RankSystem::GetWorldBossResult` | `0x1018` | `0xB010` | `0xA1D7` | **L004 专属（L017 严禁拦截）** |
| `RankSystem::ListWorldBossContribution` | `0x385F` | `0x8C25` | `0xE727` | **L004 专属（L017 严禁拦截）** |

## 2. 次日一键挂载（精确 2 行注册代码）

### 2.1 挂载到 `P12WaveRouter.java`

文件：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`  
位置：`tryHandle(GameContext context, Session clientSession, Packet packet)` 中 `if (isRedlineOpcode(opcode) || !P12BinaryWireCodec.supportsC2s(opcode))` **之前**（确保权威上行码 `0xB3CB` 不被 `p12_wire_schemas.tsv` 旧码过滤拦截）：

```java
    if (org.jfzr.expansion.l017.L017WorldBossProtocolRouter.tryHandleP12(context, clientSession, packet)) {
      return true;
    }
```

### 2.2 挂载到 `P4ReadOnlyQueries.java`

文件：`server-source/src/main/java/org/jfzr/feature/P4ReadOnlyQueries.java`  
位置：`handle(GameContext context, Session session, Packet packet)` 入口最顶部（`if (!SHAPES.containsKey(...))` **之前**，承接权威码 `0xB804`/`0xE45A` 及历史兼容码 `0xC356`/`0x4BB9`，且保持角色已选中校验）：

```java
    if (WearSync.selected(context, session)
        && org.jfzr.expansion.l017.L017WorldBossProtocolRouter.tryHandleReadOnlyQuery(context, session, packet)) {
      return true;
    }
```

## 3. 回滚说明

1. **零改代码热回滚（JVM 启动参数）**：启动服务端时追加 `-Djfzr.l017.router=false`，`L017WorldBossProtocolRouter.tryHandleP12` 与 `tryHandleReadOnlyQuery` 会立即返回 `false`，100% 退回既有 `P12WaveRouter` / `P4ReadOnlyQueries` 逻辑。
2. **源码彻底回滚**：撤销上述 2 处挂载调用即可完全解除接线；`org.jfzr.expansion.l017.*` 为独立包，不会影响其他模块编译或运行。

## 4. 接线后验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/tc_l017 server-source/src/test/java/org/jfzr/expansion/L017ProtocolRoutingTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/tc_l017:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L017ProtocolRoutingTest
```
