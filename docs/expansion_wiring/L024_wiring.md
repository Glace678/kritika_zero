# L024 特殊竞速规则引擎与 0x15A9 闭环处理器次日接线文档

## 1. 模块位置（独占包，零存量文件修改）

- `org.jfzr.expansion.l024.L024SpecialTimeAttackConditionEvaluator`：7 类 `SpecialTimeAttackCatalog.Mission` 运行时匹配与累计疲劳判定。
- `org.jfzr.expansion.l024.L024ExplorationBuffGate`：隐藏词缀 `Rule.buffs()` 白名单、等级上限与互斥组并发上限护栏（独占表 `l024_exploration_buff_state`）。
- `org.jfzr.expansion.l024.L024SpecialTimeAttackStore`：独占持久化表 `l024_special_time_attack_state`，绝不修改存量 `P12PreventLeavingTimeAttackStore`。
- `org.jfzr.expansion.l024.L024SpecialTimeAttackService`：零信任 `0x15A9 -> 0x2B70` 单事务领奖闭环与条件 CAS 防重。

## 2. 次日接线代码（2 行）

在 `server-source/src/main/java/org/jfzr/feature/P12EventSessionService.java` 的 `handleWave5` 中替换 `"PreventLeavingSystem"` 分支（第 280-284 行）：

```java
L024SpecialTimeAttackService l024TimeAttack = new L024SpecialTimeAttackService(stageReferences.missions());
l024TimeAttack.handle(stateDao, characterId, clientSession, packet, overrides);
```

## 3. 7 类任务触发源接入说明

在服务端对应权威业务完成回调处调用 `l024TimeAttack.recordMissionEvent(stateDao, characterId, timeAttackId, event)`：

- `START_STAGE`：`MissionEvent.startStage(roleLevel, stage, confirmedTab, nowMs)`
- `CLEAR_STAGE`：`MissionEvent.clearStage(roleLevel, stage, confirmedTab, fatigueDelta, nowMs)`
- `FATIGUE`：`MissionEvent.fatigue(roleLevel, fatigueDelta, nowMs)`
- `ENHANCE`：`MissionEvent.enhance(roleLevel, nowMs)`
- `MARKET`：`MissionEvent.market(roleLevel, nowMs)`
- `FISHING`：`MissionEvent.fishing(roleLevel, nowMs)`
- `AUTOHUNTING`：`MissionEvent.autoHunting(roleLevel, nowMs)`

---

<!-- Merged from PR #1048 -->

# L024 探索目录零信任扫描器与解锁白名单门面 — 次日接线清单

## 1. 模块位置与只读契约
- 独占模块包：`server-source/src/main/java/org/jfzr/expansion/l024/`
  - `L024EffectPathPolicy`：路径规范化与非玩家前缀（Boss/Monster/NPC/GM/Admin/Debug）策略。
  - `L024SafeExplorationCatalogScanner`：`toRealPath().startsWith(realRoot)` 根边界校验、符号链接拒绝计数与不可变玩家白名单扫描器。
  - `L024ExplorationEffectGuard`：带 `characterId` 与只读 SQLite 连接的 `p14_exploration_unlock` (`unlocked = 1`) 零信任解析门面。
- 回归验证：`server-source/src/test/java/org/jfzr/expansion/L024ExplorationCatalogGuardTest.java`
- 不修改《疾风之刃》原版 `FALLBACK_EFFECT`（`Effect/Common/Zenith_SafeFallback_Aura.effectInfo`）及 `p14_exploration_unlock` 表结构。

## 2. 次日挂载至 `ZenithPillarHub` 的 2 行注册代码

在 `server-source/src/main/java/org/jfzr/feature/zenith/ZenithPillarHub.java` 中（参考 `explorationCatalog()` 延迟初始化区域，第 132–165 行）：

```java
private volatile org.jfzr.expansion.l024.L024ExplorationEffectGuard explorationEffectGuard;
public org.jfzr.expansion.l024.L024ExplorationEffectGuard explorationEffectGuard() { return explorationEffectGuard != null ? explorationEffectGuard : (explorationEffectGuard = initL024Guard()); }
```

> 说明：推荐在 `ZenithPillarHub` 的 `synchronized (this)` 预热块中调用 `org.jfzr.expansion.l024.L024ExplorationEffectGuard.scanAndCreate(this.resourceRoot)`（与 `ExplorationEffectCatalogService.scan(this.resourceRoot)` 同生命周期），并在读取路径统一通过 `hub.explorationEffectGuard().resolveForCharacter(readOnlyConn, characterId, entryKey, requestedRef)` 执行鉴权解析；若只需最小 2 行挂载，也可直接使用以下两行在 `explorationCatalog()` 激活后同步绑定：

```java
private volatile org.jfzr.expansion.l024.L024ExplorationEffectGuard l024ExplorationGuard;
public org.jfzr.expansion.l024.L024ExplorationEffectGuard l024ExplorationGuard() throws java.io.IOException { if (l024ExplorationGuard == null) { synchronized (this) { if (l024ExplorationGuard == null) l024ExplorationGuard = org.jfzr.expansion.l024.L024ExplorationEffectGuard.scanAndCreate(this.resourceRoot); } } return l024ExplorationGuard; }
```

## 3. 接线后验收检查
1. 编译服务端：`JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py`（预期 0 错误）。
2. 运行 L024 回归测试：编译并执行 `org.jfzr.expansion.L024ExplorationCatalogGuardTest`。
3. 检查 `AdminControlPlane` `/api/view?view=zenith` 中 Pillar II 状态保持 `ACTIVE` 且日志无服务器绝对路径泄露。

## 4. 快速回滚方式
1. 从 `ZenithPillarHub.java` 删除上述 2 行字段与访问器方法（或 `git revert <wiring-commit>`）。
2. 将调用方切回只读 `hub.explorationCatalog().resolveEffectOrFallback(...)`。
3. 由于 L024 模块纯只读、无 DDL 变更且不修改原版资源文件，回滚无需任何数据库迁移或资源恢复，重新执行 `python3 server-source/build.py` 即可生效。
