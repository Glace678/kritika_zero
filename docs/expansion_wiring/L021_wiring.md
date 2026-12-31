# L021 Boss 阶段原子锁血状态机接入指南

## 1. 模块位置与隔离说明
- 状态机：`server-source/src/main/java/org/jfzr/expansion/l021/BossPhaseStateMachine.java`
- 7 项 S2C 推帧编解码器：`server-source/src/main/java/org/jfzr/expansion/l021/StageDynamicEventPushCodec.java`
- 回归测试：`server-source/src/test/java/org/jfzr/expansion/L021BossPhaseLockTest.java`

本扩展遵循 200 路并发零冲突写锁，不直接修改 `StageProjectileContact.java`、`StageTargetDamage.java`、`ToughnessEngine.java` 或 `DamageFormulaEngine`。在主干合流窗口期按以下两处 2 行注册代码接入即可。

## 2. 伤害结算前注册（截断溢出伤害 + 原子无敌锁血）

在 `StageProjectileContact.finishProjectileContact(...)` 调用 `StageTargetDamage.damageTarget(...)` 之前（`server-source/src/main/java/org/jfzr/protocol/StageProjectileContact.java` 第 653 行前），为 Boss 目标插入以下 2 行注册代码：

```java
var phaseDecision = room.bossPhaseMachine.evaluateIncomingDamage(targetSerial, room.roster.monsterHp(targetSerial), room.roster.monsterMaxHp(targetSerial), authoritativeDamage, now);
phaseDecision.frames().forEach(frame -> sendPacket.accept(frame.opcode(), frame.body()));
```

随后若 `phaseDecision.outcome() == BossPhaseStateMachine.Outcome.IGNORED` 直接 `return false;`，否则将 `authoritativeDamage` 替换为 `phaseDecision.appliedDamage()` 再传入 `StageTargetDamage.damageTarget(...)`。

### 行为不变量
1. 跨过 `70% / 40% / 15%` 任意未触发阈值时，先原子置 `invincibleUntilNanos` 与 `triggeredPhaseMask`，再将扣血截断为 `currentHp - thresholdHp`，并按 `[0x79D9, 0x7E6B, 0x3105, 0x6009]` 顺序推帧。
2. 同包多段连发命中中，触发阈值的首段即完成切无敌，后续段全部命中无敌门控返回 `IGNORED`（`appliedDamage = 0.0`）并下发 `0x79D9`。
3. 即使 Boss 回血或重放旧命中包，`currentPhaseIndex` 与 `triggeredPhaseMask` 单调递增、永不回退。

## 3. 韧性破防边缘注册（破防窗口易伤 + 推帧）

在 `StageProjectileContact.emitToughnessEdgeAndCleanup(...)` 检测到韧性从未破防切换为破防（`toughnessBefore != null && !toughnessBefore.broken() && toughnessAfter != null && toughnessAfter.broken()`）的边缘处，插入以下 2 行注册代码：

```java
var breakDecision = room.bossPhaseMachine.onToughnessBroken(npcSerial, Math.max(1L, toughnessAfter.breakUntilNanos() - now), now);
breakDecision.frames().forEach(frame -> sendPacket.accept(frame.opcode(), frame.body()));
```

该边缘将同步推送 `0x7E42 ChangeBuffDuration` 与 `0x3105 UpdateRaidStageState`，并保持阶段位图与阶段索引单调不变。

## 4. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l021_tc server-source/src/test/java/org/jfzr/expansion/L021BossPhaseLockTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l021_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L021BossPhaseLockTest
```

---

<!-- Merged from PR #876 -->

# L021 房间级动态事件总线最小接线清单

本文档定义 `org.jfzr.expansion.l021`（`RoomDynamicPushBus`、`BuffDurationRoomScopedBridge`、`RoomReconnectSnapshot`）在合入主干时的 2 行最小接线位点。当前分支严格遵守 200 路并发零冲突写锁，未修改任何存量共享文件。

## 共享实例初始化（服务端启动期）

在 `GameContext` 或 `ServerListenerRun` 启动期创建全局单例总线与 Buff 房间桥接器：

```java
RoomDynamicPushBus roomPushBus = new RoomDynamicPushBus();
BuffDurationRoomScopedBridge buffBridge = new BuffDurationRoomScopedBridge(roomPushBus);
```

## 1. 房间创建（`StageRoom` 创建 / 进图）

在新建 `StageRoom` 并绑定首名成员及房内实体时接入（2 行）：

```java
String roomId = roomPushBus.createRoom();
roomPushBus.joinMember(roomId, RoomDynamicPushBus.MemberEndpoint.forSession(session, pkt -> context.sendPacket(session, pkt)));
```

房内玩家与刷出 NPC/Boss 注册到 Buff 桥接器（便于 `0x7E42` 按 `actorSerial -> roomId` 路由）：

```java
buffBridge.bindActor(actorSerial, roomId);
```

## 2. 成员离房与房间退役（对齐 `server-source/docs/ZENITH_WAVE_RETIRE_ON_DEPARTURE.md`）

在 `SessionEncounterActors.leaveStageRoom()` 中紧邻 `departing.retireWavesOnOwner()` 调用（2 行），保证在发布新 `StageRoom` 前完成旧房间成员移出与退役，彻底消除 `0x08F3`、`0x6D54`、`0xDF84`、`0x7E42` 鬼影帧：

```java
roomPushBus.leaveMember(departingRoomId, owner.id());
if (roomPushBus.activeMembers(departingRoomId).isEmpty()) { roomPushBus.retireRoom(departingRoomId); buffBridge.unbindRoomActors(departingRoomId); }
```

延迟定时器回调（隐藏波次预警 `0x08F3`、延迟刷怪 `0x6D54`、竞速超时关图 `0xDF84`）统一改经带房间代次强校验的入口发送：

```java
roomPushBus.broadcastGuarded(sourceRoomId, capturedRoomGeneration, packet);
```

## 3. 队员断线重连进房（原子快照补推）

在队员重连恢复至原副本房间时调用（2 行），在房间派发锁内原子捕获并按 `0x3105 -> 0x7E6B -> 0x2EB7 -> 0x7E42 -> 0x08F3` 顺序补发，绝不与实时事件交错乱序：

```java
RoomReconnectSnapshot.StateProvider provider = rid -> new RoomReconnectSnapshot(rid, bossPhaseStateMachine.snapshotView(rid), timeAttackController.snapshotView(rid), buffBridge.collectActiveBuffFrames(buffScheduler, rid, nowMs), hiddenWaveWarningScheduler.snapshotView(rid));
roomPushBus.onMemberRejoin(roomId, RoomDynamicPushBus.MemberEndpoint.forSession(session, pkt -> context.sendPacket(session, pkt)), provider);
```

## 4. Buff 调度出口替换（`ServerListenerRun.startSchedulers()`）

将 `ServerListenerRun.java`（L127）中的全局广播 `this::broadcast` 替换为房间级桥接器出口（2 行），彻底根除 `0x7E42` 跨房与城镇污染：

```java
buffScheduler = new BuffTickScheduler(buffBridge.packetEmitter(), null);
org.jfzr.feature.P12CombatReports.bindDefaultBuffScheduler(buffScheduler);
```

## 边界说明

- 本模块仅负责副本房间级动态推帧与 `0x7E42`/`0x3105`/`0x7E6B`/`0x2EB7`/`0x08F3`/`0x6D54`/`0xDF84` 隔离路由。
- 严禁经本总线发送全服公告（归 L019）或社交红点（归 L020）协议。
