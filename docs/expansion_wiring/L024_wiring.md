# L024 特殊竞速全生命周期接线清单 (`PreventLeavingSystem`)

本文档列出次日将独占包 `org.jfzr.expansion.l024` 挂载到主干服务端的精确注册位置与代码片段。所有核心逻辑已在 `org.jfzr.expansion.l024` 独立实现并通过 `L024TimeAttackLifecycleTest` 验收。

## 1. 模块清单

| 类名 | 路径 | 职责 |
| --- | --- | --- |
| `L024SpecialTimeAttackCodec` | `org/jfzr/expansion/l024/L024SpecialTimeAttackCodec.java` | S2C `0x2B70` 与 `0x2EB7` 逐字节编解码与 `Apple::DateTime` 微秒转换 |
| `L024SpecialTimeAttackStore` | `org/jfzr/expansion/l024/L024SpecialTimeAttackStore.java` | 角色竞速状态原子缓存与独立表 `l024_special_time_attack_state` 持久化 |
| `L024RoleMissionSnapshotBuilder` | `org/jfzr/expansion/l024/L024RoleMissionSnapshotBuilder.java` | 组装 `RoleDynamicNativeCodec` 对齐的 `SpecialTimeAttackMission` 6 字段快照 |
| `L024TimeAttackExpiryScheduler` | `org/jfzr/expansion/l024/L024TimeAttackExpiryScheduler.java` | 权威时钟定时过期扫描、C2S `0xE2DB` 幂等清算、`0x2EB7` 推送与 5 级 `Rule.next()` 轮转 |

## 2. 服务端启动与停机接线 (`GameContext` / `ServerEntry`)

在 `GameContext` 初始化完成后创建并启动单例 `L024SpecialTimeAttackStore` 与 `L024TimeAttackExpiryScheduler`，停机钩子中调用 `scheduler.close()`：

```java
// 1. 初始化持久化存储（独立建表 l024_special_time_attack_state，不改动存量表）
L024SpecialTimeAttackStore l024Store = L024SpecialTimeAttackStore.sqlite(gameContext.database());

// 2. 构建权威时钟过期轮转器（复用 StageReferences 已加载的 SpecialTimeAttackCatalog）
L024TimeAttackExpiryScheduler l024Scheduler =
    new L024TimeAttackExpiryScheduler(
        l024Store,
        gameContext.stageReferences().missions(),
        Clock.systemUTC(),
        (characterId, packet) -> gameContext.sendToCharacter(characterId, packet),
        characterId -> gameContext.onlineRoleLevel(characterId),
        () -> gameContext.onlineCharacterIds());

// 3. 启动后台定时过期扫描（例如每 5 秒扫描一次在线角色）
l024Scheduler.start(5_000L, 5_000L);

// 4. 停机阶段优雅关闭（确保零线程泄漏）
Runtime.getRuntime().addShutdownHook(new Thread(l024Scheduler::close, "l024-shutdown"));
```

## 3. 登录角色动态体快照接线 (`RoleSaveProjection.java:156`)

在 `RoleSaveProjection` 读取 `RoleProtocolDefaults.dynamic()` 之后、交由 `RoleBusinessFrames` 调用 `RoleDynamicNativeCodec.encode(...)` 之前，填充 `SpecialTimeAttackMission` 6 字段快照：

```java
// 在 RoleSaveProjection 构建 DynamicInfo 时注入真实竞速快照
L024RoleMissionSnapshotBuilder.applyToDynamicInfo(
    dynamicInfo,
    gameContext.l024TimeAttackStore(),
    (int) inputCharacter.id(),
    System.currentTimeMillis());
```

## 4. C2S `0xE2DB` / `0x15A9` 路由与疲劳进度接线 (`P12EventSessionService.java:280-284`)

在 `P12EventSessionService` 的 `PreventLeavingSystem` 分支中：
- `0xE2DB (ExpireSpecialTimeAttack)` 交由 `l024Scheduler.handleClientExpire(characterId)` 执行幂等清算、推送 `0x2EB7` 并按 `Rule.next()` 轮转下轮窗口。
- `0x15A9 (RequestSpecialTimeAttackReward)` 沿用 `P12PreventLeavingTimeAttackService` 原子发奖后，调用 `l024Scheduler.markRewardClaimedAndRotate(characterId)` 推送 `0x2EB7` 并刷新下一档窗口。

```java
if ("PreventLeavingSystem".equals(systemName)) {
  if (opcode == P12EventSessionService.OP_PREVENT_LEAVING_EXPIRE) {
    gameContext.l024TimeAttackScheduler().handleClientExpire(characterId);
    return;
  }
  P12PreventLeavingTimeAttackService.handle(
      stateDao, characterId, clientSession, packet, overrides);
  if (Integer.valueOf(0).equals(overrides.get("Result"))) {
    gameContext.l024TimeAttackScheduler().markRewardClaimedAndRotate(characterId);
  }
  return;
}
```

副本消耗疲劳结算点（如关卡扣除疲劳后）同步调用：

```java
gameContext.l024TimeAttackScheduler().recordFatigueProgress(characterId, spentFatigueDelta);
```

## 5. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
java -ea -cp "server-source/build/classes:server-source/build/test-classes:server-source/src/main/resources:app/lib/*" \
  org.jfzr.expansion.L024TimeAttackLifecycleTest
```
