# L016 密室门禁状态机与穿墙拦截 — 次日总路由一键接线清单

## 1. 概述与设计原则

本模块位于独立包 `org.jfzr.expansion.l016`，严格遵守零冲突硬文件锁，不修改任何存量共享 `.java` 文件，也不依赖 `-Djfzr.p9.physics` 或 `-Djfzr.p9.enforceReports` 系统开关。

- `L016SecretRoomBarrierRegistry`：不可变只读密室空间与障碍物注册表，复用 `org.jfzr.physics.SweptColliderCCD.Box`、`Vec` 与 `HULL = new Vec(0.2, 0.35, 0.2)`。
- `L016WallclipGatekeeper`：按 `(runKey, sessionId)` 隔离的前置状态机与四段式穿墙拦截核心守卫（边界检查 → 冷却窗与高风险阻断 → 单步位移与 `SweptColliderCCD.first` 连续扫描 → 未解锁密室点包含兜底），违规时保持锚点不变、进入冷却惩罚窗并节流调用 `FairPlayReportBridge.recordGeometryViolation`。
- `L016MovementAndLocationGate`：面向总路由的统一前置门面，所有异常在门面边界隔离，绝不向 Netty EventLoop 抛出未捕获异常。

---

## 2. 次日合入总路由 2 行最小注册代码

### 位置 1：`GameHandler.java:L548`（`TownServiceRouter.notePosition` 调用之前）

在 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 的 `dispatchTarget` 方法中，第 548 行 `if (target.preparation() != Preparation.IMMEDIATE)` 之前插入：

```java
if (!org.jfzr.expansion.l016.L016MovementAndLocationGate.preCheckPacket(this.ctx.database(), session, packet)) {
  return;
}
```

**作用**：在移动类数据包进入 `TownServiceRouter.notePosition`（`EncounterGeometry` 与 `StageWaveRuntime.onValidatedPosition`）之前优先执行 L016 密室门禁与 `SweptColliderCCD` 穿墙扫描，从执行顺序上根除 `GameHandler.java:L549` 先于 `L557` 的 TOCTOU 倒挂。非移动包、城镇会话及未注册密室的普通扇区直接快速放行（零行为变化）。

### 位置 2：`FeatureCommandRouter.java:L210`（`onLocationConditionAchieve` 入口）

在 `server-source/src/main/java/org/jfzr/handler/FeatureCommandRouter.java` 的 `onLocationConditionAchieve`（`0xD67A`）方法第一行插入：

```java
if (!org.jfzr.expansion.l016.L016MovementAndLocationGate.allowLocationTrigger(game.ctx.database(), clientSession, packet)) {
  return;
}
```

**作用**：对 `0xD67A` 独立核验当前锚点、密室前置解锁状态与违规冷却时间窗，彻底封堵未解锁密室的抢跑触发。

---

## 3. 公开方法签名速查

### `org.jfzr.expansion.l016.L016MovementAndLocationGate`

```java
// 静态总路由接线入口（默认实例）
public static boolean preCheckPacket(Database db, Session session, Packet packet);
public static boolean allowLocationTrigger(Database db, Session session, Packet packet);
public static L016MovementAndLocationGate defaultGate();

// 实例门面方法
public boolean preCheckMovement(Database db, Session session, float[] pos, long nowMs);
public boolean allowLocationEvent(Database db, Session session, String stageId, String sectorId, float[] pos, long nowMs);
public void markPrerequisiteUnlocked(String runKey, String prerequisiteKey);
public void syncAuthorizedAnchor(Session session, String stageId, String sectorId, float[] spawnPos, long nowMs);
public void clearSession(Session session);
```

### 建议配套生命周期调用（可选扩展）

- 机关解锁暗门 / 击破隐藏雕像时：调用 `L016MovementAndLocationGate.defaultGate().markPrerequisiteUnlocked(session.dungeonRunId(), prerequisiteKey)`。
- 合法切区 / 复活传送时：调用 `L016MovementAndLocationGate.defaultGate().syncAuthorizedAnchor(session, stageId, sectorId, spawnPos, System.currentTimeMillis())`。
- 会话断线 / 换角清理时：调用 `L016MovementAndLocationGate.defaultGate().clearSession(session)`。

---

## 4. 一键回滚指引

如需紧急回滚，**仅需移除上述 2 行接线调用**（`GameHandler.java:L548` 与 `FeatureCommandRouter.java:L210`）并重新编译发布即可瞬间退回基线行为：
- 无需修改任何数据库表结构。
- 无需改动任何存量业务类或配置项。
- `org.jfzr.expansion.l016` 包内类无主动副作用，未接线时不会影响任何既有路由逻辑。

---

## 5. 验证命令

```bash
# 1. 编译主工程
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L016 红队单元测试（默认关闭 P9 开关）
mkdir -p /tmp/l016-test-classes
javac --release 21 -encoding UTF-8 -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l016-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L016WallclipGatekeeperTest.java
java -Djfzr.p9.enforceReports=false -Djfzr.p9.physics=false \
  -cp "/tmp/l016-test-classes:server-source/build/server.jar:app/lib/*" \
  org.jfzr.expansion.L016WallclipGatekeeperTest

# 3. 重跑既有物理权威回归
javac --release 21 -encoding UTF-8 -cp "server-source/build/server.jar:app/lib/*" \
  -d /tmp/l016-test-classes \
  server-source/src/test/java/PhysicsAuthorityRegressionTest.java
java -cp "/tmp/l016-test-classes:server-source/build/server.jar:app/lib/*" \
  PhysicsAuthorityRegressionTest
```
