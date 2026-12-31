# L043 跨模块只读审计发现（Cross-Module Findings）

## 1. 发现摘要

- **位置**: `server-source/src/main/java/org/jfzr/ServerListenerRun.java:L131-L135`
- **状态**: 只读发现（本轮严守 L043 写入边界，未修改 `ServerListenerRun.java`）
- **现状代码**:
  ```java
  if (ai) {
    aiScheduler = new MonsterAiScheduler(() -> MonsterAiScheduler.TargetSnapshot.NONE,
        null, this::broadcast);
    aiScheduler.start();
  }
  ```
- **问题影响**: 全局 `aiScheduler` 启动时固定传入常量 `() -> MonsterAiScheduler.TargetSnapshot.NONE`，尚未接入房间内真实存活玩家列表快照。在未接入真实目标提供者前，依赖全局 `aiScheduler` 的怪物不会感知玩家位置变化，也无法在多人副本中自动发挥本次新增的多目标仇恨切换能力。

## 2. 跨模块接入建议

在后续解锁 `ServerListenerRun.java` 及会话/房间快照查询层后，建议按以下契约完成联调接入：

1. **改用多目标工厂或配置方法**:
   - 初始化时替换为 `MonsterAiScheduler.withMultiTargets(this::snapshotActivePlayers, null, this::broadcast)`，或在房间绑定阶段调用 `aiScheduler.setTargetsSupplier(roomPlayerSnapshots)`。
2. **玩家快照构造契约**:
   - 每个在线且处于战斗场景中的玩家构造 `new MonsterAiScheduler.TargetSnapshot(playerSerial, x, z, alive)`，保证 `playerSerial > 0` 且坐标有限（`MonsterAiScheduler` 与 `MonsterAiBrain` 均已统一过滤 `serial <= 0`、`!alive` 及非有限坐标）。
3. **伤害事件联动仇恨累计**:
   - 玩家对怪物造成伤害时，调用 `aiScheduler.applyDamage(monsterSerial, attackerPlayerSerial, damageAmount, nowMs)`（或在持锁路径调用 `brain.addThreat(attackerPlayerSerial, threatAmount)`），使主坦克/高输出玩家的仇恨值实时进入 `MonsterAiBrain` 有界仇恨表。
4. **切区/离线/死亡清理**:
   - 玩家死亡时上报 `alive = false`，离线或切区时从候选列表中移除；`MonsterAiBrain` 将在下一帧 `tick` 内即时剔除失效条目并无缝切换至次高仇恨存活目标，全员失效时自动脱战归位并清空仇恨表。
