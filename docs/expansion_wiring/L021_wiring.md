# L021 Boss 阶段原子锁血状态机接入指南

## 1. 模块位置与隔离说明
- 状态机：`server-source/src/main/java/org/jfzr/expansion/l021/BossPhaseStateMachine.java`（默认注入墙钟 `System::currentTimeMillis`，输出 `0x3105.StageStateStartTime` 时统一经 `toAppleDateTimeMicros` 换算；单调 `nowNanos` 仅用于无敌/破防持续时长判断）
- 全部 18 项 S2C 唯一权威编解码器：`server-source/src/main/java/org/jfzr/expansion/l021/StageDynamicEventPushCodec.java`（已合并原 PR858/PR861 全部方法与 `toAppleDateTimeMicros`，旧类保留为 `@Deprecated` 薄转发代理）
- 回归测试：`server-source/src/test/java/org/jfzr/expansion/L021BossPhaseLockTest.java`、`L021CodecWireParityTest.java`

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

在队员重连恢复至原副本房间时调用（2 行），在房间派发锁内原子捕获并按 `0x3105 -> 0x7E6B -> 0x2EB7 -> 0x7E42 -> 0x08F3` 顺序经由 `StageDynamicEventPushCodec` 统一补发，绝不与实时事件交错乱序；其中 `0x7E6B` 统一使用 `List<StageDynamicEventPushCodec.RaidPatternBuffEntry>`，`0x3105`/`0x2EB7`/`0x08F3` 所有 `Apple::DateTime` 字段均统一经 `toAppleDateTimeMicros` 转换，未完成竞速 `CompletedTime` 恒为 `0L`：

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

---

# L021 服务端单调时钟竞速引擎与超时 0xDF84 强关守卫接线指南

本目录属于 L021 独占扩展包，遵循零冲突写锁：核心逻辑与 5 项 S2C 编解码全部收口在 `org.jfzr.expansion.l021`，合并主干时只需在副本生命周期的 3 个入口各挂载 2 行接线代码即可启用。

## 1. 副本开图（Stage Entry / Dungeon Start）

在玩家进入限时竞速副本并分配 `dungeonRunId` 后初始化控制器并开表（自动下发 `0xE25C StartGuildTimeRecord` 与首帧 `0x2EB7 OnSpecialTimeAttackChange`）：

```java
var timeAttack = new AuthoritativeTimeAttackController(stageId, runId, timeAttackSeconds, pkt -> context.sendPacket(session, pkt));
timeAttack.start();
```

## 2. 定时 Tick 与 DPS 推帧（Stage Tick / Combat Loop）

在副本房间定时驱动（如 100ms~500ms tick）及伤害统计变更时推进单调时钟状态机（关键节点自动下发 `0x2EB7`、DPS 变更下发 `0x4719`，越过 `deadlineNanos` 瞬间原子置 `closedByTimeout = true` 并仅发 1 次 `0xDF84 PopStageClose`）：

```java
timeAttack.tick();
timeAttack.recordDps(currentStageDps);
```

## 3. 结算前门控（Pre-Settlement Guard in `StageSettlementSync.open`）

在 `StageSettlementSync.open(session)` 执行 `prepareAtomicOpen(...)` 之前调用强校验；即使定时器尚未触发，只要 `System.nanoTime() - deadlineNanos >= 0`，立即补发一次 `0xDF84` 并硬拒绝迟到通关结算（忽略一切客户端时钟与停表篡改）：

```java
if (!timeAttack.canAcceptClear()) { return; }
timeAttack.completeClear();
```

（若调用方希望通过异常中断结算事务，也可直接调用 `timeAttack.assertClearAllowed();`。）

## 4. 协议与时钟不变量

- **单调时钟权威**：所有倒计时节点、超时关图与迟到通关拦截均严格以 `System.nanoTime()`（支持测试注入 `LongSupplier`）为准，不读取任何客户端上传时间，也不使用 `System.currentTimeMillis()` 判超时。
- **S2C 协议对齐 `p12_s2c_catalog.tsv`**：
  - `0x2EB7` (`11959`) `OnSpecialTimeAttackChange`
  - `0xE25C` (`57948`) `StartGuildTimeRecord` (`EMPTY`)
  - `0xF51E` (`62750`) `ResetGuildTimeRecord` (`EMPTY`)
  - `0xDF84` (`57220`) `PopStageClose`
  - `0x4719` (`18201`) `DpsStageInfosChange`

---

# L021 副本隐藏波次 3 秒预警与全套 S2C 编解码接线清单

## 1. 模块边界（200 路并发零冲突写锁）

- 独占业务包：`server-source/src/main/java/org/jfzr/expansion/l021/`
  - `StageDynamicEventPushCodec.java`：严格对表 `p12_s2c_catalog.tsv` 的全部 18 项 L021 S2C 唯一权威编解码器（含隐藏波次 6 项 `0x08F3`、`0x6D54`、`0x761C`、`0x7EAE`、`0xD66C`、`0x1DFB`）。
  - `HiddenWaveWarningScheduler.java`：基于服务端单调时钟（`System.nanoTime`）的提前 3 秒（`3_000_000_000L` ns）预警调度状态机与 `(roomInstanceId, sectorEpoch, waveSlotKey)` 一次性幂等槽位门控。
- 独占回归测试：`server-source/src/test/java/org/jfzr/expansion/L021HiddenWavePushTest.java`
- 本次提交零修改 `StageWaveRuntime.java`、`StageWaveEngine.java`、`StageRoom.java`、`P12WaveRouter.java` 等任何存量共享文件。

## 2. 次日最小 2 行挂载入口

在 `StageWaveRuntime.schedule(GameContext context, Binding bound, Key key, long delay)`（`server-source/src/main/java/org/jfzr/world/stage/StageWaveRuntime.java`）接入点，仅需以下 **2 行最小注册代码** 即可完成隐藏波次 3 秒前预警与幂等防重入挂载：

```java
// 第 1 行：绑定当前房间 Netty EventLoop 与服务端单调时钟创建 L021 预警调度器（可提升为 StageWaveRuntime 字段复用）
var l021Warning = new org.jfzr.expansion.l021.HiddenWaveWarningScheduler(bound.owner().channel().eventLoop());
// 第 2 行：按 (roomInstanceId=bound.run(), sectorEpoch=bound.entry(), waveSlotKey=key.group()+":"+key.info()) 调度提前 3 秒预警与 0x6D54 放行
l021Warning.scheduleHiddenWave(new org.jfzr.expansion.l021.HiddenWaveWarningScheduler.WaveSlotKey(bound.run(), bound.entry(), key.group() + ":" + key.info()), delay, () -> context.sendPacket(bound.owner(), org.jfzr.expansion.l021.StageDynamicEventPushCodec.encodeNotifyIntrusion(new org.jfzr.expansion.l021.StageDynamicEventPushCodec.IntrusionNotice(key.hashCode()))), () -> attempt(context, bound, key));
```

### 房间销毁 / 切图清理提示

在 `StageWaveRuntime.invalidate()` 中可按需调用 `l021Warning.clearRoom(bound.run())`，即时取消该房间内尚未到期的预警/刷怪句柄并释放幂等槽位。

## 3. 已对齐 S2C 协议清单（`p12_s2c_catalog.tsv`）

| Opcode | 十进制 | 协议名 | 目录行 | 编码入口 |
| --- | --- | --- | --- | --- |
| `0x08F3` | 2291 | `SyncMonsterWaveInfo` | L817 | `StageDynamicEventPushCodec.encodeSyncMonsterWaveInfo` |
| `0x6D54` | 27988 | `CreateNpc` | L845 | `StageDynamicEventPushCodec.encodeCreateNpc` |
| `0x761C` | 30236 | `PopStageSchedule` | L849 | `StageDynamicEventPushCodec.encodePopStageSchedule` |
| `0x7EAE` | 32430 | `SetPopStageInfos` | L852 | `StageDynamicEventPushCodec.encodeSetPopStageInfos` |
| `0xD66C` | 54892 | `SummonNpcByItem` | L864 | `StageDynamicEventPushCodec.encodeSummonNpcByItem` |
| `0x1DFB` | 7675 | `NotifyIntrusion` | L269 | `StageDynamicEventPushCodec.encodeNotifyIntrusion` |
