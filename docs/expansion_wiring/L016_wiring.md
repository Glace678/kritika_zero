# L016 脚本对象到期补发清场探针适配器接线指南

## 1. 背景与根因

在实时副本房间中，当玩家先清空扇区所有敌对怪，再等待 `Destructibleobject` / `SelfDestroy` 脚本对象到期退场解除 `StageWaveRuntime.blocksClear` 阻塞时：

- `StageSectorProgress.java#L169-L186`：实时房间（`room.formulas != null`）中 `onActorDestroyed` 恒返回 `false`，开门仅依赖怪物死亡或重入已清扇区触发。
- `StageSectorProgress.java#L214-L218`：清怪时因 `StageWaveRuntime.blocksClear` 为 `true`，`sendSectorClearProbe` 返回 `false`，扇区暂不开门。
- `StageObjectTimeline.java#L116-L131`：脚本对象到期后退场实体、记入 `scripted` 集合，但仅回调 `changed.run()`。
- `StageWaveRuntime.java#L167-L186`：`registerScripts` 传入 `StageObjectTimeline` 的 `changed` 回调仅为 `() -> refresh(bound)`，只刷新了内存快照，未补调 `sendSectorClearProbe` 或下发 `0x3D5E SectorClear` + `0x43D1 EnableWarpGate`，导致客户端传送门永久锁死。

## 2. 次日挂载到 `StageWaveRuntime.java#L167-L186` 的 2 行接线代码

在 `StageWaveRuntime.java` 中，为 `registerScripts(Session owner, StageActionCatalog scripts, List<Packet> packets)`（约第 176–186 行）替换 `changed` 回调时，仅需如下 **2 行核心接线代码**（不修改 `StageObjectTimeline` 倒计时时长与 `StageObjectPermit` 语义）：

```java
// StageWaveRuntime.java#L182-L186（次日接线位置）
var bound = state.binding();
var expiryHook = new org.jfzr.expansion.l016.L016ScriptedExpiryClearHook(
    new org.jfzr.expansion.l016.L016ScriptedExpiryClearHook.SectorContextKey(bound.stage(), bound.sector(), bound.entry()),
    () -> blocksClear(owner, owner.stageRoom().combat().defeatedWaveNpcCounts(owner)),
    () -> owner.clearedSectors().contains(bound.stage() + "/" + bound.sector()),
    org.jfzr.expansion.l016.L016ScriptedExpiryClearHook.onExecutor(
        owner.channel().eventLoop(), () -> dispatchExpiryClearProbe(owner, bound)));
objects = new StageObjectTimeline(owner, scripts, () -> current(bound), () -> { refresh(bound); expiryHook.onTimelineChanged(bound.stage(), bound.sector(), bound.entry()); });
```

精简为 `registerScripts` 内与 `objects` 构造直接对应的 **2 行接线**：

1. **第 1 行（创建代次绑定钩子）**：以 `(bound.stage(), bound.sector(), bound.entry())`、`blocksClear(...)`、`clearedSectors().contains(...)` 及经 `owner.channel().eventLoop()` 包装的探针回调构造 `L016ScriptedExpiryClearHook`（并在 `invalidate()` 中同步调用 `expiryHook.invalidate()`）。
2. **第 2 行（挂载 `changed` 回调）**：将 `StageObjectTimeline` 的 `changed` 回调由 `() -> refresh(bound)` 改为 `() -> { refresh(bound); expiryHook.onTimelineChanged(bound.stage(), bound.sector(), bound.entry()); }`，确保先刷新 `snapshot` 再判定阻塞解除。

## 3. 事件循环线程安全派发契约（`sendSectorClearProbe` / `sendWarpGateOpen`）

`StageObjectTimeline.expire` 虽默认由 `owner.channel().eventLoop().schedule(...)` 调度，但在扩展测试、并发定时器或跨线程通知场景下仍可能从非事件循环线程触发回调。`L016ScriptedExpiryClearHook` 已在内部通过 `AtomicReference<BindingSlot>` + `AtomicBoolean` 保证幂等状态线程安全，而**实际探针判定与协议发包必须严格在会话所属 Netty `EventLoop` 中执行**：

```java
// 建议在 StageRoom / GameHandler 接线回调中执行（通过 owner.stageRoom().runOnOwner 或 owner.channel().eventLoop().execute 派发）
private void dispatchExpiryClearProbe(GameHandler game, Session owner, StageWaveView.Binding bound) {
  owner.stageRoom().runOnOwner(() -> {
    // 1. 二次核验房间归属、通道活跃、扇区与绑定代次，防止切区或重进后的延迟回调误开门
    if (!current(bound) || owner.stageRoom().combat().sectorEntryGeneration() != bound.entry()) {
      return;
    }
    // 2. 仍在所属 EventLoop 内执行既有清场探针；若仍有敌对怪存活，返回 false 不开门
    if (owner.stageRoom().combat().sendSectorClearProbe(owner, "L016_SCRIPTED_EXPIRY")) {
      // 3. 仅当探针确认清空并写入 clearedSectors() 后，下发单次 0x3D5E + 0x43D1
      CombatActionRouter.sendWarpGateOpen(game, owner, "L016脚本对象到期");
    }
  });
}
```

### 线程与不变量清单

| 约束项 | 保证机制 |
| --- | --- |
| **定时线程到事件循环切换** | 通过 `L016ScriptedExpiryClearHook.onExecutor(owner.channel().eventLoop(), ...)` 或 `owner.stageRoom().runOnOwner(...)` 将探针与发包投递到会话所属 Netty `EventLoop`，不在调度线程直接写 `Channel` 或竞争战斗锁。 |
| **先清怪后到期单次开门** | `StageObjectTimeline.expire` 调用 `refresh(bound)` 后 `blocksClear` 由 `true` 转为 `false`，钩子原子抢占本代次 `triggered` 标记并派发 1 次探针；`sendSectorClearProbe` 写入 `clearedSectors()` 并返回 `true`，随后下发单次 `0x3D5E + 0x43D1`。 |
| **多脚本对象先后/并发到期** | 前序对象到期时 `blocksClear` 仍为 `true`，钩子仅记录已进入阻塞态且不消耗触发权；最后一个对象到期解除阻塞时，即便并发触发也仅 1 次 CAS 胜出。 |
| **仍有敌对怪存活不误开** | 探针进入 `StageSectorProgress.sendSectorClearProbe` 后因 `livingCount > clearThreshold` 返回 `false`，保持关门；后续击杀最后一只怪仍走 `CombatActionRouter.java#L483-L486` 既有路径正常开门。 |
| **切区/重置防跨扇区误开** | `invalidate()` 或新扇区 `bind(newKey, ...)` 立即原子替换活跃槽位；旧定时器携带旧 `generation` 回调被代次锁拦截，且事件循环内再次比对 `sectorEntryGeneration() == bound.entry()`。 |

## 4. 验证与回滚

- **编译验证**：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`
- **回归验证**：编译并运行 `org.jfzr.expansion.L016ScriptedExpiryClearHookTest` 及 `StageWaveRegression`、`StageWaveOwnerLaneRegression`、`StageFailureRegression`、`StageTransferRegression`。
- **回滚方式**：次日接线若需回退，只需将 `StageWaveRuntime.java#L183` 恢复为 `() -> refresh(bound)` 并移除 `expiryHook` 引用，不涉及数据库结构或协议字段变更。
