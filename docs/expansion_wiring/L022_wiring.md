# L022 GM 天气预览控制器接线清单

本文件记录次日集成阶段将 `org.jfzr.expansion.l022` 挂载至既有控制面的最小 2 行注册代码。本批次遵循 200 路并发零冲突硬文件锁，**未直接修改** `AdminControlPlane.java`、`LiveGmOperator.java` 或 `ConsoleData.java`。

## 1. 模块单点持有

在 `LiveGmOperator`（或共享控制面上下文）中持有单一控制器实例：

```java
private final org.jfzr.expansion.l022.L022GmWeatherPreviewController weatherPreview =
    new org.jfzr.expansion.l022.L022GmWeatherPreviewController();
```

## 2. `LiveGmOperator.execute(...)` 挂载写动作（2 行最小注册）

位置：`server-source/src/main/java/org/jfzr/admin/LiveGmOperator.java`（L251 `switch (action)` 分支内，位于既有 `VIEWER` 拒绝守卫 L244-248 之后）：

```java
case "preview_weather", "clear_weather_preview" ->
    weatherPreview.executeControlPlaneAction(
        new org.jfzr.expansion.l022.L022CallerPrincipal(user.user(), user.role().name(), false),
        action, args);
```

- **零信任约束**：
  - 仅允许控制面已鉴权会话（`fromPlayerChannel = false`）且角色为 `SUPER_ADMIN` 或 `GM_OPERATOR` 放行。
  - **严禁**在 `LiveGmOperator.executeInGameCommand(...)`（L575-605，玩家游戏内通道）挂载 `preview_weather` / `clear_weather_preview`；即便接入层误传 `fromPlayerChannel = true`，控制器也会 100% 返回 `403 FORBIDDEN`、递增 `unauthorizedAttemptCount` 并写入防篡改 SHA-256 审计链。

## 3. `ConsoleData` / `AdminControlPlane` 挂载只读观测视图（2 行最小注册）

位置：`server-source/src/main/java/org/jfzr/admin/ConsoleData.java`（L330 `case "zenith"` 之后，对应 `AdminControlPlane` 只读查询路径）：

```java
case "weather_status" -> List.of(weatherPreview.observabilityView().snapshotStatusNow());
case "weather_audit" -> weatherPreview.observabilityView().exportAuditLog();
```

- **只读约束**：`snapshotStatusNow()` 与 `exportAuditLog()` 均返回不可变集合，不产生任何状态写入或数据库写事务；若当前预览已超过 `expiresAtEpochMs`，读取时自动通过 `AtomicReference.compareAndSet(current, null)` 惰性清除并无缝回退至确定性 UTC 历法时钟（`TownWeatherClockService`）。

## 4. 回滚策略

移除上述 4 行注册分支并删除 `org.jfzr.expansion.l022` 包即可完整回滚，不影响任何既有协议、数据库表或原版天气时钟。
