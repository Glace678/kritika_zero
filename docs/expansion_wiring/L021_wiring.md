# L021 副本动态事件总装门面（`L021StageDynamicCoordinator`）精准接线清单

> 基线核对：`Glace678/kritika_zero` `main`（`c76e293b`）
> 硬文件锁：本扩展仅写入 `org.jfzr.expansion.l021`、`server-source/src/test/java/org/jfzr/expansion/L021*Test.java` 与本文档，**未修改**任何共享核心类。

## 1. 模块清单与职责

独占业务包：`server-source/src/main/java/org/jfzr/expansion/l021/`

| 类名 | 职责 |
| --- | --- |
| `L021StageDynamicCoordinator` | **统一总装门面**：以 `String roomInstanceId` 统一编排进退房、重连快照、Boss 锁血/破防、隐藏波次预警与竞速倒计时，全部动态帧经 `RoomDynamicPushBus` 发送 |
| `RoomDynamicPushBus` | 房间级权威事件总线（严格单调 `eventSeq`、代次强校验、退房/退役零鬼影帧、原子重连补推） |
| `BuffDurationRoomScopedBridge` | `0x7E42 ChangeBuffDuration` 按 `actorSerial -> roomInstanceId` 房间级路由与快照采集 |
| `RoomReconnectSnapshot` | 重连快照编码器（固定顺序 `0x3105 -> 0x7E6B -> 0x2EB7 -> 0x7E42* -> 0x08F3`） |
| `BossPhaseStateMachine` | Boss 阶段锁血与破防状态机（支持 `String roomInstanceId` 重载与 `snapshotView(String, long)`） |
| `HiddenWaveWarningScheduler` | 隐藏波次提前 3 秒预警与幂等槽位调度器（支持 `snapshotView(String, long)`） |
| `AuthoritativeTimeAttackController` | 单调时钟竞速引擎与超时 `0xDF84` 强关守卫（支持 `snapshotView()` / `snapshotView(long)`） |
| `StageDynamicEventPushCodec` | Boss 阶段与动态事件 7 项 S2C 编解码（`0x7E6B`/`0x3105`/`0x79D9`/`0x3D5E`/`0x43D1`/`0x6009`/`0x7E42`） |
| `StageDynamicEventPushCodec_PR858` | 竞速与 DPS 5 项 S2C 编解码（`0x2EB7`/`0xE25C`/`0xF51E`/`0xDF84`/`0x4719`） |
| `StageDynamicEventPushCodec_PR861` | 隐藏波次与乱入 6 项 S2C 编解码（`0x08F3`/`0x6D54`/`0x761C`/`0x7EAE`/`0xD66C`/`0x1DFB`） |

回归测试：`server-source/src/test/java/org/jfzr/expansion/`
- `L021StageDynamicCoordinatorTest.java`（端到端总装 + 文档签名编译回归）
- `L021BossPhaseLockTest.java` / `L021HiddenWavePushTest.java` / `L021TimeAttackGuardTest.java` / `L021RoomIsolationAndReconnectTest.java`

---

## 2. 服务端启动期初始化与 Buff 出口替换

### 2.1 创建全局总装门面（`GameContext` / `ServerListenerRun` 启动期）

```java
import org.jfzr.expansion.l021.L021StageDynamicCoordinator;

L021StageDynamicCoordinator l021Coordinator = new L021StageDynamicCoordinator(scheduledExecutor);
```

### 2.2 替换 `BuffTickScheduler` 全局广播出口

宿主位点：`server-source/src/main/java/org/jfzr/ServerListenerRun.java:L166`（`startSchedulers` 方法 L163-L169，原代码 `buffScheduler = new BuffTickScheduler(this::broadcast, null);`）：

```java
buffScheduler = new BuffTickScheduler(l021Coordinator.buffPacketEmitter(), null);
l021Coordinator.bindBuffScheduler(buffScheduler);
```

紧随其后的 `ServerListenerRun.java:L167`（`org.jfzr.feature.P12CombatReports.bindDefaultBuffScheduler(buffScheduler);`）与 `L168`（`buffScheduler.start();`）保持不变。

---

## 3. 房间创建、进房、退房退役与断线重连

### 3.1 房间创建与进房（`StageRoom` 创建 / 成员入房）

```java
String roomId = l021Coordinator.createRoom();
l021Coordinator.joinMember(roomId, session, pkt -> context.sendPacket(session, pkt));
```

将房内玩家与刷出 NPC/Boss 绑定到 Buff 房间路由（确保 `0x7E42` 按 `actorSerial -> roomId` 投递）：

```java
l021Coordinator.bindActor(actorSerial, roomId);
```

### 3.2 成员离房与空房退役

宿主位点：`server-source/src/main/java/org/jfzr/session/SessionEncounterActors.java:L231-L241`（`leaveStageRoom()` 中紧邻 `L233` `departing.retireDeparting();` 调用）：

```java
l021Coordinator.leaveMemberAndRetireIfEmpty(departingRoomId, owner.id());
```

`leaveMemberAndRetireIfEmpty` 会在移出成员后自动检测空房并调用 `retireRoom(departingRoomId)`，一次性完成总线退役（代次递增）、Buff 实体解绑、隐藏波次取消、Boss 状态清理与竞速控制器移除，确保延迟回调零鬼影帧。

### 3.3 队员断线重连进房（自动原子补推快照）

在队员重连恢复至原副本房间时调用 1 行：

```java
l021Coordinator.onMemberRejoin(roomId, session, pkt -> context.sendPacket(session, pkt));
```

协调器内部通过 `l021Coordinator.stateProvider()` 自动汇总 `BossPhaseStateMachine.snapshotView`、`AuthoritativeTimeAttackController.snapshotView`、`BuffDurationRoomScopedBridge.collectActiveBuffFrames` 与 `HiddenWaveWarningScheduler.snapshotView`，并在 `RoomDynamicPushBus` 房间派发锁内按 `0x3105 -> 0x7E6B -> 0x2EB7 -> 0x7E42* -> 0x08F3` 顺序原子下发（单调 `eventSeq`，绝不与实时推帧交错）。

---

## 4. Boss 伤害锁血与存活韧性破防挂接

宿主文件：`server-source/src/main/java/org/jfzr/protocol/StageProjectileContact.java`（`finishProjectileContact`，`L692-L748`）

### 4.1 伤害落地前：Boss 血线锁血与溢出截断

挂钩位点：`StageProjectileContact.java:L708`（调用 `StageTargetDamage.damageTarget(room, clientSession, targetSerial, attackerSerial, authoritativeDamage)` **之前**）：

```java
var phaseDecision = l021Coordinator.onBossDamage(roomId, targetSerial, room.roster.monsterHp(targetSerial), room.roster.monsterMaxHp(targetSerial), authoritativeDamage, now);
if (phaseDecision.outcome() == org.jfzr.expansion.l021.BossPhaseStateMachine.Outcome.IGNORED) { return false; } else { authoritativeDamage = phaseDecision.appliedDamage(); }
```

- 跨过 `70% / 40% / 15%` 阈值时原子置无敌并截断 `appliedDamage`，自动经 `RoomDynamicPushBus` 广播 `[0x79D9, 0x7E6B, 0x3105, 0x6009]`。
- 无敌期内后续命中直接返回 `IGNORED`（`appliedDamage = 0.0`）并下发 `0x79D9`。

### 4.2 存活 Boss 韧性破防边沿检测（严禁挂在 `emitToughnessEdgeAndCleanup`）

> **关键防坑说明**：`StageProjectileContact.java:L796-L811` 的 `emitToughnessEdgeAndCleanup(...)` 在 `L802` 明确写有 `if (remainingHealth != 0.0) { return; }` 且**无 `toughnessBefore` 参数**，仅在怪物死亡时触发，**绝对不可作为存活 Boss 破防钩子**。

正确挂钩位点：`StageProjectileContact.java:L702-L716`（在 `L704` `room.toughness.accepted(...)` 之前记录破防前状态，在 `L716` `emitToughnessEdgeAndCleanup(...)` 之前判定存活破防边沿）：

```java
// 在 L704 room.toughness.accepted(...) 之前记录破防前状态：
boolean wasBrokenBefore = isBroken(room, npcSerial, now);
// 在 L716 emitToughnessEdgeAndCleanup(...) 之前（且 remainingHealth > 0.0）触发存活破防：
if (!wasBrokenBefore && toughnessAfter != null && toughnessAfter.broken() && remainingHealth > 0.0) { l021Coordinator.onBossToughnessBroken(roomId, npcSerial, Math.max(1L, toughnessAfter.breakUntilNanos() - now), now); }
```

该调用自动经 `RoomDynamicPushBus` 广播 `0x7E42 ChangeBuffDuration` 与 `0x3105 UpdateRaidStageState`，并保持阶段位图单调不变。

---

## 5. 隐藏波次 3 秒预警与幂等刷怪挂接

宿主文件：`server-source/src/main/java/org/jfzr/world/stage/StageWaveRuntime.java`

### 5.1 调度提前 3 秒预警与代次守卫刷怪

挂钩位点：`StageWaveRuntime.java:L422-L435`（`schedule(GameContext context, Binding bound, Key key, long delay)`）：

```java
var warningPacket = org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861.encodeNotifyIntrusion(new org.jfzr.expansion.l021.StageDynamicEventPushCodec_PR861.IntrusionNotice(key.hashCode()));
l021Coordinator.scheduleHiddenWave(roomId, bound.entry(), key.group() + ":" + key.info(), delay, warningPacket, () -> attempt(context, bound, key));
```

### 5.2 波次运行态失效清理

挂钩位点：`StageWaveRuntime.java:L209-L222`（`invalidate()`）：

```java
l021Coordinator.hiddenWaveScheduler().clearRoom(roomId);
```

---

## 6. 权威单调时钟竞速与超时 `0xDF84` 强关守卫

### 6.1 副本开图启表（自动经总线广播 `0xE25C` + 首帧 `0x2EB7`）

```java
l021Coordinator.startTimeAttack(roomId, stageId, runId, timeAttackSeconds);
```

### 6.2 定时 Tick 与 DPS 推帧（`0x2EB7` / `0x4719` / 超时单次 `0xDF84`）

```java
l021Coordinator.tickTimeAttack(roomId);
l021Coordinator.recordTimeAttackDps(roomId, currentStageDps);
```

### 6.3 结算前门控（硬拒迟到通关）

宿主位点：`server-source/src/main/java/org/jfzr/game/StageSettlementSync.java:L42-L58`（`open(Session session)` 中调用 `L58` `prepareAtomicOpen(...)` **之前**）：

```java
if (!l021Coordinator.canAcceptClear(roomId)) { return; }
l021Coordinator.completeTimeAttackClear(roomId);
```

---

## 7. 已对齐权威 S2C 编解码入口清单（`p12_s2c_catalog.tsv`）

| 编解码类 | Opcode | 协议名 | 静态编码入口 |
| --- | --- | --- | --- |
| `StageDynamicEventPushCodec` | `0x7E6B` | `AddRaidPatternBuffs` | `StageDynamicEventPushCodec.encodeAddRaidPatternBuffs(List<RaidPatternBuffEntry>)` |
| `StageDynamicEventPushCodec` | `0x3105` | `UpdateRaidStageState` | `StageDynamicEventPushCodec.encodeUpdateRaidStageState(String, int, long)` |
| `StageDynamicEventPushCodec` | `0x79D9` | `NotifyFailBuffIgnored` | `StageDynamicEventPushCodec.encodeNotifyFailBuffIgnored()` |
| `StageDynamicEventPushCodec` | `0x3D5E` | `SectorClear` | `StageDynamicEventPushCodec.encodeSectorClear(int, String, boolean)` |
| `StageDynamicEventPushCodec` | `0x43D1` | `EnableWarpGate` | `StageDynamicEventPushCodec.encodeEnableWarpGate(int)` |
| `StageDynamicEventPushCodec` | `0x6009` | `OnSetStepLevelStage` | `StageDynamicEventPushCodec.encodeOnSetStepLevelStage(String)` |
| `StageDynamicEventPushCodec` | `0x7E42` | `ChangeBuffDuration` | `StageDynamicEventPushCodec.encodeChangeBuffDuration(int, List<BuffDurationEntry>)` |
| `StageDynamicEventPushCodec_PR858` | `0x2EB7` | `OnSpecialTimeAttackChange` | `StageDynamicEventPushCodec_PR858.encodeSpecialTimeAttackChange(SpecialTimeAttackChange)` |
| `StageDynamicEventPushCodec_PR858` | `0xE25C` | `StartGuildTimeRecord` | `StageDynamicEventPushCodec_PR858.encodeStartGuildTimeRecord()` |
| `StageDynamicEventPushCodec_PR858` | `0xF51E` | `ResetGuildTimeRecord` | `StageDynamicEventPushCodec_PR858.encodeResetGuildTimeRecord()` |
| `StageDynamicEventPushCodec_PR858` | `0xDF84` | `PopStageClose` | `StageDynamicEventPushCodec_PR858.encodePopStageClose(PopStageClose)` |
| `StageDynamicEventPushCodec_PR858` | `0x4719` | `DpsStageInfosChange` | `StageDynamicEventPushCodec_PR858.encodeDpsStageInfosChange(DpsStageInfo)` |
| `StageDynamicEventPushCodec_PR861` | `0x08F3` | `SyncMonsterWaveInfo` | `StageDynamicEventPushCodec_PR861.encodeSyncMonsterWaveInfo(MonsterWaveInfo)` |
| `StageDynamicEventPushCodec_PR861` | `0x6D54` | `CreateNpc` | `StageDynamicEventPushCodec_PR861.encodeCreateNpc(CreateNpcSpec)` |
| `StageDynamicEventPushCodec_PR861` | `0x761C` | `PopStageSchedule` | `StageDynamicEventPushCodec_PR861.encodePopStageSchedule(PopStageSchedule)` |
| `StageDynamicEventPushCodec_PR861` | `0x7EAE` | `SetPopStageInfos` | `StageDynamicEventPushCodec_PR861.encodeSetPopStageInfos(CompressedPopStageInfos)` |
| `StageDynamicEventPushCodec_PR861` | `0xD66C` | `SummonNpcByItem` | `StageDynamicEventPushCodec_PR861.encodeSummonNpcByItem(SummonNpcByItem)` |
| `StageDynamicEventPushCodec_PR861` | `0x1DFB` | `NotifyIntrusion` | `StageDynamicEventPushCodec_PR861.encodeNotifyIntrusion(IntrusionNotice)` |

---

## 8. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l021_tc \
  server-source/src/test/java/org/jfzr/expansion/L021StageDynamicCoordinatorTest.java \
  server-source/src/test/java/org/jfzr/expansion/L021BossPhaseLockTest.java \
  server-source/src/test/java/org/jfzr/expansion/L021HiddenWavePushTest.java \
  server-source/src/test/java/org/jfzr/expansion/L021TimeAttackGuardTest.java \
  server-source/src/test/java/org/jfzr/expansion/L021RoomIsolationAndReconnectTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l021_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L021StageDynamicCoordinatorTest
```
