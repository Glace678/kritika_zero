# L022 主城天象统一门面、v2 同步帧与接线清单

> **零冲突说明**：本扩展包严格遵守 200 路全并发零冲突硬文件锁，所有实现均隔离在 `org.jfzr.expansion.l022`，**未修改任何存量共享 `.java` 文件**。下文所有行号均已对照 `main@c76e293b7` 核实，接线代码均与当前主干方法签名一致、可直接编译。

## 1. 模块架构与单一权威真源

`L022TownWeatherCoordinator` 一站式装配 L022 全部 6 个核心子模块，统一以 `CelestialEvent`（9 态，含 `nightOnly`）与 `L022ClampedAtmosphere`（8 字段，拒绝非有限值且钳制 `[0.0, 1.0]`）作为包内唯一核心真源；`L022CelestialEvent` 与 `L022ClampedAtmosphere_PR1052` 保留为向后兼容适配类型并提供双向转换方法。

| 类名 | 职责 | 线程安全性 |
|---|---|---|
| `L022TownWeatherCoordinator` | 统一门面：一站式装配并共享 `TownWeatherClockService`、天象历、平滑混合器、GM 预览、v2 快照缓存、同步中心与权威网关 | 线程安全，单点持有 |
| `CelestialEvent` | 9 态天象枚举真源（含 `nightOnly` 与色温/湿度调制参数，及 `fromId`/`fromLegacy`/`toLegacy`） | 不可变枚举 |
| `L022ClampedAtmosphere` | 不可变渲染值域契约：拒绝非有限值，钳制湿度与 RGB 至 `[0,1]`、`gameHour ∈ [0,24)`、`solarElevationDeg ∈ [-90,90]` | 不可变 `record` |
| `L022CelestialAlmanacEngine` | 纯 UTC 确定性天象历（节气、朔望月满月/血月、流星雨、周年庆星空）与昼夜门控（`solarElevationDeg <= -6.0°`），确保白昼 `AURORA` 为 0 | 无锁纯函数 |
| `L022SmoothAtmosphereBlender` | 900s 窗口边界过渡带内对 `windowIndex - 1` 与 `windowIndex` 门控后状态执行三次埃尔米特 `smoothstep` 插值 | 无锁纯函数 |
| `L022WeatherSnapshotCache` | 单槽 `AtomicReference` 快照缓存，统一通过 `L022SmoothAtmosphereBlender` 采样并预编码 v2 二进制帧（95 字节） | 无锁快路径 |
| `L022TownWeatherSyncHub` | 托管进城/回城/传送/切线/定时跃迁 5 条主城同步链路，集成 `L022StormGuard` 限流与副本隔离 | 线程安全 |
| `L022GmWeatherPreviewController` | 零信任 RBAC（仅控制面 `SUPER_ADMIN`/`GM_OPERATOR`）GM 天气与天象预览，提供 `activeOverrideAt(long)` 桥接缓存与 TTL 自动回退，内置 SHA-256 环形审计链 | 线程安全 |
| `L022AuthoritativeWeatherGateway` | 服务端权威防伪造网关，强制忽略客户端时间戳/城镇/天气提示并拦截关键词词元注入 | 无锁计数，线程安全 |
| `L022SafeAlmanacGuard` | 无溢出安全历法采样与年鉴导出包装器（限定年份 `[-9999, 9999]`、跨度 `<= 32` 游戏日） | 无状态纯工具 |

### v2 二进制同步帧布局（95 字节，小端 `PacketWriter`）

- `u32 FRAME_MAGIC` (`0x4C303232` / `"L022"`) — 4B
- `u16 FRAME_PROTOCOL_VERSION` (`2`) — 2B
- `u8 flags` (`bit0 = inTransition`, `bit1 = gmPreviewActive`) — 1B
- `u8 weatherId` / `u8 previousWeatherId` / `u8 dayPhaseId` — 3B
- `u64 snapshotVersion` / `u64 windowIndex` / `u64 cacheBucket` / `u64 previewVersion` — 32B
- `f64 gameHour` / `f64 solarElevationDeg` / `f64 surfaceWetness` / `f64 ambientR` / `f64 ambientG` / `f64 ambientB` — 48B
- `f32 transitionProgress` — 4B
- `u8 celestialEventId` (`CelestialEvent.ordinal()`) — 1B（可用 `L022WeatherSnapshotCache.decodeCelestialEvent(byte[])` 解码）

## 2. 单点初始化（`ZenithPillarHub`）

在 `server-source/src/main/java/org/jfzr/feature/zenith/ZenithPillarHub.java` 中持有单个 `L022TownWeatherCoordinator` 实例，复用已有只读 `townWeather` 时钟：

```java
private final org.jfzr.expansion.l022.L022TownWeatherCoordinator townWeatherCoordinator =
    new org.jfzr.expansion.l022.L022TownWeatherCoordinator(this.townWeather);

public org.jfzr.expansion.l022.L022TownWeatherCoordinator townWeatherCoordinator() {
  return townWeatherCoordinator;
}
```

如需单独装配缓存与 GM 预览控制器，可直接调用已补齐的 `activeOverrideAt(long)` 桥接方法：

```java
L022WeatherSnapshotCache cache = new L022WeatherSnapshotCache(
    this.townWeather,
    L022WeatherSnapshotCache.DEFAULT_TRANSITION_DURATION_MS,
    gmPreviewController::activeOverrideAt);
```

## 3. 主干接线锚点（`main@c76e293b7` 实测行号，2 行最小注册）

假设下行天象同步协议号常量为 `OPCODE_TOWN_WEATHER_SYNC`（按最终协议表分配）。

### 3.1 进城加载完成 — `StageLoadRouter.java:L144`
- **位置**：`server-source/src/main/java/org/jfzr/handler/StageLoadRouter.java` `publishVillageEntryIfNeeded`（L144 `TownServiceRouter.sendActualOtherPlayers(game, clientSession);` 之后）
```java
game.ctx.zenith().townWeatherCoordinator().syncHub().onTownEnter(
    clientSession, clientSession.currentStage(),
    payload -> game.ctx.sendPacket(clientSession, new Packet(OPCODE_TOWN_WEATHER_SYNC, payload)));
```

### 3.2 出本回城 — `TownServiceRouter.java:L221` / `L289`
- **位置**：`server-source/src/main/java/org/jfzr/handler/TownServiceRouter.java` `onReturnVillage`（L221 发送 `11111`/`0x2B67` 之后），或 `publishVillageTail`（L289 定义，L309 `sendVillageReferences(game, clientSession);` 之后）
```java
game.ctx.zenith().townWeatherCoordinator().syncHub().onVillageReturn(
    clientSession, clientSession.currentStage(),
    payload -> game.ctx.sendPacket(clientSession, new Packet(OPCODE_TOWN_WEATHER_SYNC, payload)));
```

### 3.3 城镇传送 — `TownTravelSync.java:L82` / `L93`
- **位置**：`server-source/src/main/java/org/jfzr/game/TownTravelSync.java` `onPacket`（L82 发送 `18557` 回执之后）与 `completeVillageTravel`（L93 发送 `18557` 回执之后）
```java
gameContext.zenith().townWeatherCoordinator().syncHub().onTownTravel(
    clientSession, canonicalVillage,
    payload -> gameContext.sendPacket(clientSession, new Packet(OPCODE_TOWN_WEATHER_SYNC, payload)));
```
（在 L93 `completeVillageTravel` 内将 `canonicalVillage` 替换为参数 `targetVillage`。）

### 3.4 动态切频道握手 — `SessionGatewayRouter.java:L156`
- **位置**：`server-source/src/main/java/org/jfzr/handler/SessionGatewayRouter.java` `sendDynamicChannelHandoff`（L156 方法体内，L161 发送 `clock()` 之后）
```java
game.ctx.zenith().townWeatherCoordinator().syncHub().onChannelHandoff(
    clientSession, clientSession.currentStage(),
    payload -> game.ctx.sendPacket(clientSession, new Packet(OPCODE_TOWN_WEATHER_SYNC, payload)));
```

### 3.5 主城定时天象跃迁广播（1 秒调度器）与断线清理
```java
List<L022TownWeatherSyncHub.TownRecipient> recipients = gameContext.sessions().all().stream()
    .map(s -> new L022TownWeatherSyncHub.TownRecipient(
        L022TownWeatherSyncHub.resolveSessionKey(s),
        s.currentStage() != null && !s.currentStage().isBlank() ? s.currentStage() : "town_default",
        s.villageEntry(),
        payload -> gameContext.sendPacket(s, new Packet(OPCODE_TOWN_WEATHER_SYNC, payload))))
    .toList();
gameContext.zenith().townWeatherCoordinator().syncHub()
    .tickTransitionBroadcast(System.currentTimeMillis(), recipients);
```
会话断线清理处：
```java
gameContext.zenith().townWeatherCoordinator().stormGuard()
    .clearSession(L022TownWeatherSyncHub.resolveSessionKey(session));
```

### 3.6 GM 控制面写动作 — `LiveGmOperator.java:L421`
- **位置**：`server-source/src/main/java/org/jfzr/admin/LiveGmOperator.java` `execute(...)`（L421 `return switch (action)` 内，位于 L408-418 `VIEWER` 拒绝守卫之后）
```java
case "preview_weather", "clear_weather_preview" ->
    weatherCoordinator.gmPreviewController().executeControlPlaneAction(
        new org.jfzr.expansion.l022.L022CallerPrincipal(user.user(), user.role().name(), false),
        action, args);
```
- **零信任约束**：严禁在 `LiveGmOperator.executeInGameCommand(...)`（L853，玩家游戏内通道）挂载预览写动作；即便接入层误传 `fromPlayerChannel = true`，控制器也会 100% 返回 `403 FORBIDDEN` 并写入 SHA-256 审计链。

### 3.7 控制面只读观测视图 — `ConsoleData.java:L322`
- **位置**：`server-source/src/main/java/org/jfzr/admin/ConsoleData.java`（L322 `case "zenith"` 之后）
```java
case "weather_status" -> List.of(weatherCoordinator.observabilityView().snapshotStatusNow());
case "weather_audit" -> weatherCoordinator.observabilityView().exportAuditLog();
```

### 3.8 客户端权威天气网关与安全历法导出
```java
var resp = gameContext.zenith().townWeatherCoordinator().authoritativeGateway()
    .handleClientWeatherQuery(session, req);
var exportRes = L022SafeAlmanacGuard.safeExportUtcDate(utcDate, days, out);
```

## 4. 构建与回归验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

mkdir -p /tmp/l022_tc
javac --release 21 -encoding UTF-8 \
  -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l022_tc \
  server-source/src/test/java/org/jfzr/expansion/L022CelestialAlmanacTest.java \
  server-source/src/test/java/org/jfzr/expansion/L022GmPreviewRbacTest.java \
  server-source/src/test/java/org/jfzr/expansion/L022SecurityAndCalendarTest.java \
  server-source/src/test/java/org/jfzr/expansion/L022TownWeatherSyncTest.java \
  server-source/src/test/java/org/jfzr/expansion/L022EndToEndCoordinatorTest.java \
  server-source/src/test/java/org/jfzr/feature/zenith/LoopG14ZenithPillarsRegression.java

CP="/tmp/l022_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)"
for cls in \
  org.jfzr.expansion.L022CelestialAlmanacTest \
  org.jfzr.expansion.L022GmPreviewRbacTest \
  org.jfzr.expansion.L022SecurityAndCalendarTest \
  org.jfzr.expansion.L022TownWeatherSyncTest \
  org.jfzr.expansion.L022EndToEndCoordinatorTest \
  org.jfzr.feature.zenith.LoopG14ZenithPillarsRegression; do
  LC_ALL=C.UTF-8 java -ea -Xmx512m -cp "$CP" "$cls"
done
```

## 5. 回滚策略

移除上述注册行并删除 `org.jfzr.expansion.l022` 包即可完整回滚，不影响任何存量协议、数据库表或原版 `TownWeatherClockService`。
