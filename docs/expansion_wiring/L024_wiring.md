# L024 次日接线清单（特殊竞速全生命周期、探索目录守卫与探索 Buff 护栏）

本文档为独占包 `org.jfzr.expansion.l024` 挂载至主干服务端的单一权威接线说明，所有文件路径、行号与方法签名均已对照 `main` 源码核实，无重复章节、无失效类名。

---

## 1. 特殊竞速全生命周期接线 (`PreventLeavingSystem`)

### 1.1 模块清单（独占包 `org.jfzr.expansion.l024`）

| 类名 | 路径 | 职责 |
| --- | --- | --- |
| `L024SpecialTimeAttackStore` | `server-source/src/main/java/org/jfzr/expansion/l024/L024SpecialTimeAttackStore.java` | 统一单表 `l024_special_time_attack_state`（复合主键 `(character_id, time_attack_id)`）的幂等建表、事务 CAS 读写与状态快照查询 |
| `L024SpecialTimeAttackConditionEvaluator` | `server-source/src/main/java/org/jfzr/expansion/l024/L024SpecialTimeAttackConditionEvaluator.java` | 7 类 `SpecialTimeAttackCatalog.Mission` 运行时匹配与累计疲劳判定（与 `SpecialTimeAttackCatalog.Condition` 契约完全对齐） |
| `L024ExplorationBuffGate` | `server-source/src/main/java/org/jfzr/expansion/l024/L024ExplorationBuffGate.java` | 特殊竞速隐藏词缀 `Rule.buffs()` 白名单、等级上限与互斥组并发上限护栏（独占表 `l024_exploration_buff_state`） |
| `L024SpecialTimeAttackCodec` | `server-source/src/main/java/org/jfzr/expansion/l024/L024SpecialTimeAttackCodec.java` | S2C `0x2B70` 与 `0x2EB7` 逐字节编解码与 `Apple::DateTime` 微秒转换 |
| `L024TimeAttackRuleRotator` | `server-source/src/main/java/org/jfzr/expansion/l024/L024TimeAttackRuleRotator.java` | 5 级 `Rule.next()` 后继轮转、防环过滤与 06:00 CST 业务日切计算 |
| `L024SpecialTimeAttackService` | `server-source/src/main/java/org/jfzr/expansion/l024/L024SpecialTimeAttackService.java` | 零信任 `0x15A9 -> 0x2B70` 单事务领奖、`0xE2DB` 权威时钟校验、事务提交后锁外推送 `0x2EB7` 与 5 级自动轮转 |
| `L024TimeAttackExpiryScheduler` | `server-source/src/main/java/org/jfzr/expansion/l024/L024TimeAttackExpiryScheduler.java` | 权威时钟后台定时过期扫描、06:00 CST 日切重置与优雅停机 |
| `L024RoleMissionSnapshotBuilder` | `server-source/src/main/java/org/jfzr/expansion/l024/L024RoleMissionSnapshotBuilder.java` | 组装 `RoleDynamicNativeCodec` 对齐的 `SpecialTimeAttackMission` 6 字段登录快照，自动过滤跨日、已过期与离线超时记录 |

> **开发库表结构提示**：若本地开发库或预发库曾使用旧版分叉表结构建过 `l024_special_time_attack_state`，接线前请先执行一次 `DROP TABLE IF EXISTS l024_special_time_attack_state;` 再启动服务端，由统一版 `L024SpecialTimeAttackStore` 自动重建权威 Schema。

### 1.2 服务端启动与停机接线 (`GameContext` / `ServerEntry`)

```java
// 1. 初始化统一单表持久化存储（独占表 l024_special_time_attack_state，不改动存量表）
L024SpecialTimeAttackStore l024Store = L024SpecialTimeAttackStore.sqlite(gameContext.database());

// 2. 构建零信任 0x15A9 / 0xE2DB 处理器（注入 0x2EB7 推送与角色等级查询）
L024SpecialTimeAttackService l024TimeAttack =
    new L024SpecialTimeAttackService(
        gameContext.stageReferences().missions(),
        null,
        (characterId, packet) -> gameContext.sendToCharacter(characterId, packet),
        characterId -> gameContext.onlineRoleLevel(characterId));

// 3. 构建权威时钟后台过期扫描器（共用同一 l024Store）
L024TimeAttackExpiryScheduler l024Scheduler =
    new L024TimeAttackExpiryScheduler(
        l024Store,
        gameContext.stageReferences().missions(),
        Clock.systemUTC(),
        (characterId, packet) -> gameContext.sendToCharacter(characterId, packet),
        characterId -> gameContext.onlineRoleLevel(characterId),
        () -> gameContext.onlineCharacterIds());

// 4. 启动后台定时过期扫描（每 5 秒扫描在线角色），并在停机钩子优雅关闭
l024Scheduler.start(5_000L, 5_000L);
Runtime.getRuntime().addShutdownHook(new Thread(l024Scheduler::close, "l024-shutdown"));
```

### 1.3 `PreventLeavingSystem` 路由接线 (`server-source/src/main/java/org/jfzr/feature/P12EventSessionService.java:L410-L414`)

将 `P12EventSessionService.java:L410-L414` 的 `"PreventLeavingSystem"` 分支统一替换为 `L024SpecialTimeAttackService.handle(...)`：

```java
if ("PreventLeavingSystem".equals(systemName)) {
  gameContext
      .l024TimeAttackService()
      .handle(stateDao, characterId, clientSession, packet, overrides);
  return;
}
```

> **安全红线**：**严禁回退或继续调用旧版 `P12PreventLeavingTimeAttackService`**。旧服务保留 `DEFAULT_ONLINE_QUALIFY_MS = 300_000L`（在线满 5 分钟免条件领奖）绕过漏洞，所有 `0x15A9` 领奖与 `0xE2DB` 过期请求必须统一经由 `L024SpecialTimeAttackService` 执行零信任单事务校验、发奖、5 级轮转与提交后 `0x2EB7` 推送。

### 1.4 7 类任务触发源接入说明

在服务端对应权威业务完成回调处调用 `l024TimeAttack.recordMissionEvent(stateDao, characterId, timeAttackId, event)`：

- `START_STAGE`：`MissionEvent.startStage(roleLevel, stage, confirmedTab, nowMs)`
- `CLEAR_STAGE`：`MissionEvent.clearStage(roleLevel, stage, confirmedTab, fatigueDelta, nowMs)`
- `FATIGUE`：`MissionEvent.fatigue(roleLevel, fatigueDelta, nowMs)`
- `ENHANCE`：`MissionEvent.enhance(roleLevel, nowMs)`
- `MARKET`：`MissionEvent.market(roleLevel, nowMs)`
- `FISHING`：`MissionEvent.fishing(roleLevel, nowMs)`
- `AUTOHUNTING`：`MissionEvent.autoHunting(roleLevel, nowMs)`

### 1.5 登录角色动态体快照接线 (`server-source/src/main/java/org/jfzr/protocol/RoleSaveProjection.java:L155-L157`)

在 `RoleSaveProjection.dynamicValues(...)`（`L155-L157`）加载 `RoleProtocolDefaults.dynamic()` 之后，注入真实竞速快照（跨日、`Status.EXPIRED` 或离线超时未领奖自动回落 `MissionSnapshot.empty()`）：

```java
L024RoleMissionSnapshotBuilder.applyToDynamicInfo(
    lookup2,
    this.ctx.l024TimeAttackStore(),
    (int) inputCharacter.id(),
    System.currentTimeMillis());
```

---

## 2. 探索目录零信任扫描与解锁守卫接线 (`ZenithPillarHub`)

### 2.1 模块位置与只读契约

- `org.jfzr.expansion.l024.L024EffectPathPolicy`：路径规范化与非玩家前缀（Boss/Monster/NPC/GM/Admin/Debug）阻断策略。
- `org.jfzr.expansion.l024.L024SafeExplorationCatalogScanner`：`toRealPath().startsWith(realRoot)` 根边界校验、符号链接拒绝计数与不可变玩家白名单扫描器。
- `org.jfzr.expansion.l024.L024ExplorationEffectGuard`：基于只读 SQLite 连接校验 `p14_exploration_unlock` (`unlocked = 1`) 的零信任解析门面。
- 不修改原版 `FALLBACK_EFFECT`（`Effect/Common/Zenith_SafeFallback_Aura.effectInfo`）及 `p14_exploration_unlock` 表结构。

### 2.2 挂载至 `server-source/src/main/java/org/jfzr/feature/zenith/ZenithPillarHub.java`

参考 `ZenithPillarHub.java:L128-L165` 的 `explorationCatalog` 预热与延迟初始化区域，添加只读守卫实例并在解析路径调用 `resolveForCharacter(readOnlyConn, characterId, entryKey, requestedRef)`：

```java
private volatile org.jfzr.expansion.l024.L024ExplorationEffectGuard l024ExplorationGuard;
public org.jfzr.expansion.l024.L024ExplorationEffectGuard l024ExplorationGuard()
    throws java.io.IOException {
  if (l024ExplorationGuard == null) {
    synchronized (this) {
      if (l024ExplorationGuard == null) {
        l024ExplorationGuard =
            org.jfzr.expansion.l024.L024ExplorationEffectGuard.scanAndCreate(this.resourceRoot);
      }
    }
  }
  return l024ExplorationGuard;
}
```

---

## 3. 双路探索 Buff 互斥组唯一槽护栏说明与验证命令

### 3.1 模块清单（独占包 `org.jfzr.expansion.l024`）

| 类名 | 职责 |
| --- | --- |
| `L024ExplorationBuffPolicy` | 不可变服务端白名单、互斥组（`mutexGroup`）、权威 `maxStacks`、`maxDurationMs`、单属性/全局封顶目录及 Boss 专用 ID 阻断表 |
| `L024ExplorationEffectGuard_PR1064` | 角色探索词缀解锁态缓存与 `ExplorationEffectCatalogService`（`p14_exploration_unlock`）只读同步守卫（失败关闭） |
| `L024ExplorationBuffGate_PR1064` | 按 `scopeKey` 分段加锁的互斥组唯一槽索引，提供 `CombatModifiers`（纳秒时基）与 `BuffTickScheduler`（毫秒时基）双路安全施加及作用域清理 |

### 3.2 推荐挂载示例

```java
// 启动期初始化
L024ExplorationBuffPolicy l024Policy = L024ExplorationBuffPolicy.defaultPolicy();
L024ExplorationEffectGuard_PR1064 l024UnlockGuard = new L024ExplorationEffectGuard_PR1064();
L024ExplorationBuffGate_PR1064 l024BuffGate =
    new L024ExplorationBuffGate_PR1064(l024Policy, l024UnlockGuard);

// 进图或探索解锁后只读同步
try (Connection conn = database.open()) {
  l024UnlockGuard.syncFromCatalog(conn, characterId, zenithHub.explorationCatalog());
}

// 双路安全施加（忽略客户端传入的 source/maxStacks/数值/时长）
String scopeKey = "char:" + characterId + ":room:" + roomId;
L024ExplorationBuffGate_PR1064.ActivationRequest req =
    new L024ExplorationBuffGate_PR1064.ActivationRequest(
        scopeKey, characterId, playerSerial, playerSerial, requestedEffectId, System.currentTimeMillis());
L024ExplorationBuffGate_PR1064.GateDecision decision =
    l024BuffGate.applyDual(req, roomModifiers, buffTickScheduler, System.nanoTime(), TimeUnit.NANOSECONDS);

// 切区 / 退房 / 断线清理
l024BuffGate.evictScope(scopeKey, playerSerial, buffTickScheduler, System.currentTimeMillis());
```

### 3.3 验收构建与回归测试命令

```bash
# 1. 编译全量服务端（预期退出码 0，0 编译错误）
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并执行 L024 全套回归测试（开启 -ea）
javac --release 21 -encoding UTF-8 \
  -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l024-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L024SpecialTimeAttackTest.java \
  server-source/src/test/java/org/jfzr/expansion/L024TimeAttackLifecycleTest.java \
  server-source/src/test/java/org/jfzr/expansion/L024ExplorationCatalogGuardTest.java \
  server-source/src/test/java/org/jfzr/expansion/L024ExplorationBuffGuardTest.java

LC_ALL=C.UTF-8 java -ea -Xmx512m \
  -cp "/tmp/l024-test-classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.L024SpecialTimeAttackTest

LC_ALL=C.UTF-8 java -ea -Xmx512m \
  -cp "/tmp/l024-test-classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.L024TimeAttackLifecycleTest

LC_ALL=C.UTF-8 java -ea -Xmx512m \
  -cp "/tmp/l024-test-classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.L024ExplorationCatalogGuardTest

LC_ALL=C.UTF-8 java -ea -Xmx512m \
  -cp "/tmp/l024-test-classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.L024ExplorationBuffGuardTest
```

### 3.4 快速回滚方式

所有逻辑与持久化均隔离在 `org.jfzr.expansion.l024` 与独占表 `l024_*` 内，不改动存量表结构；如需回滚，直接 `git revert <wiring-commit>` 并重新执行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 即可零残留恢复。
