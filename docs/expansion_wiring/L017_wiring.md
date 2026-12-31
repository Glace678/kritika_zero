# L017 世界 Boss 统一接线指南（单一权威门面）

## 1. 单一权威入口与内部收敛架构

`org.jfzr.expansion.l017.L017WorldBossProtocolRouter` 为 L017 世界 Boss 协议层**唯一权威门面**，严禁再从外部绕行旧单通道 `WorldBossService.claimReward` 或直查原始 `wb_damage_log`。路由器内部已统一收敛以下 L017 能力（零修改存量共享类、零改动原版 `WorldBossInfo_CN.xml`、零触碰 `MailService`）：

- **冻结排位快照（`L017RankSnapshotStore`）**：终态场次（`KILLED`/`EXPIRED`）优先只读查询不可变冻结快照 `l017_wb_rank_snapshots`，免疫冻结后 `wb_damage_log` 补写漂移；空库与未建表状态严格零写入、零建表。
- **反划水资格门控与有效分母清洗（`L017AntiLeechEligibilityGate` / `L017EffectiveContributionFilter`）**：活跃场次与尚未冻结的终态场次统一经反划水门槛（默认 `minShareBps=10`、`minAbsoluteDamage=1000` 小血量自适应钳制、`minValidHits=3` 单人/尾刀豁免）清洗后再出榜与判定可领状态，划水小号不上榜且强制 `receivable=0`。
- **三通道幂等领奖账本（`L017IdempotentRewardLedger`）**：在 `WriteTxn.withFiveSecondWait` 5 秒忙等待事务内按 `(instance_id, character_id, channel)` 隔离发放 `DAMAGE_TIER`（`0xB3CB`/`0x7C2B`）、`RANK_SETTLEMENT`（`0xE45A`/`0x4BB9` 领奖态）与 `FINISHER_EASTER_EGG`；满包整事务原子回滚。
- **目录前置守卫（`L017CatalogGuard`）**：领奖前强制校验目录启用状态与 `bossLevel` 对应奖励档位，杜绝空目录假成功。
- **战斗与周期扩展组件（同包解耦）**：周期状态机 `L017WorldBossLifecycleEngine`、伤害风控桥接 `L017CombatDamageBridge` / `L017WorldBossDamageGuard` 与残血 CAS 尾刀仲裁 `L017AtomicFinisherArbiter` 均位于 `org.jfzr.expansion.l017`，通过共享表 `wb_instances`/`wb_damage_log`/`l017_wb_rank_snapshots` 与本路由器无缝衔接。

## 2. 权威 7 协议映射与 L004（`0x1018`/`0x385F`）隔离边界

| 协议名 | 权威 C2S (`opcodes.csv`) | 历史兼容 C2S | 权威 S2C | 归属与行为收敛 |
| :--- | :--- | :--- | :--- | :--- |
| `RankSystem::GetWorldBossInfo` | `0xB804` | `0xC356` | `0xD479` | L017 (`P4ReadOnlyQueries`)，只读零建表 |
| `RankSystem::GetWorldBossReward` | `0xE45A` | `0x4BB9` | `0x9ED3` | L017 (`P4ReadOnlyQueries`)：`IsSync=1` 只读查询（划水号 `receivable=0`）；`IsSync=0` 走 `RANK_SETTLEMENT` 幂等领奖 |
| `RankSystem::GetWorldBossIndividualRank` | `0x0547` | — | `0x979A` | L017 (`P12WaveRouter`)：终态读冻结快照，活跃态走反划水过滤 |
| `RankSystem::GetWorldBossGuildRank` | `0x0806` | — | `0x921A` | L017 (`P12WaveRouter`)：终态读冻结快照，活跃态走反划水过滤 |
| `RankSystem::GetWorldBossIndividualMyRank` | `0x1032` | — | `0xCDCA` | L017 (`P12WaveRouter`)：与个人分页同口径定位 |
| `RankSystem::ReceiveWorldBossDamageReward` | `0xB3CB` | `0x7C2B` | `0x138C` | L017 (`P12WaveRouter`)：目录守卫 + 反划水门控 + `DAMAGE_TIER` 幂等领奖 |
| `RaidSystem::RefreshWorldBoss` | `0x1ABF` | — | 推送 `0xD479` + `0x9ED3` | L017 (`P12WaveRouter`)：惰性过期并推送一致状态帧 |
| `RankSystem::GetWorldBossResult` | `0x1018` | `0xB010` | `0xA1D7` | **L004 专属（L017 严禁拦截）** |
| `RankSystem::ListWorldBossContribution` | `0x385F` | `0x8C25` | `0xE727` | **L004 专属（L017 严禁拦截）** |

## 3. 次日一键挂载（精确 2 行总路由注册代码）

### 3.1 `P12WaveRouter.java`（1 行注册）

文件：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`  
位置：`tryHandle(GameContext context, Session clientSession, Packet packet)` 中 `if (isRedlineOpcode(opcode) || !P12BinaryWireCodec.supportsC2s(opcode))` **之前**（避免权威码 `0xB3CB` 被旧表拦截）：

```java
    if (org.jfzr.expansion.l017.L017WorldBossProtocolRouter.tryHandleP12(context, clientSession, packet)) {
      return true;
    }
```

### 3.2 `P4ReadOnlyQueries.java`（1 行注册）

文件：`server-source/src/main/java/org/jfzr/feature/P4ReadOnlyQueries.java`  
位置：`handle(GameContext context, Session session, Packet packet)` 入口最顶部（`if (!SHAPES.containsKey(...))` **之前**，承接 `0xB804`/`0xC356` 与 `0xE45A`/`0x4BB9`）：

```java
    if (WearSync.selected(context, session)
        && org.jfzr.expansion.l017.L017WorldBossProtocolRouter.tryHandleReadOnlyQuery(context, session, packet)) {
      return true;
    }
```

## 4. 热回滚开关与运行不变量

- **零改代码热回滚**：JVM 启动参数追加 `-Djfzr.l017.router=false`，`tryHandleP12` 与 `tryHandleReadOnlyQuery` 立即返回 `false`，100% 退回既有 `P12WaveRouter` / `P4ReadOnlyQueries` 逻辑。
- **源码彻底回滚**：撤销上述 2 行挂载即可完全解除接线，`org.jfzr.expansion.l017.*` 独立包不影响主干编译。
- **只读与事务不变量**：空库或未初始化 L017 扩展表时，`0xB804`/`0x0547`/`0x0806`/`0x1032`/`0xE45A`（查询态）严格零写库、零建表；写事务统一采用 `WriteTxn.withFiveSecondWait` 防 `SQLITE_BUSY`。

## 5. 回归验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/tc_l017 server-source/src/test/java/org/jfzr/expansion/L017*.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/tc_l017:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L017ProtocolRoutingTest
```
