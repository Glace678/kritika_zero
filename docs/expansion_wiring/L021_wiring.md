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
