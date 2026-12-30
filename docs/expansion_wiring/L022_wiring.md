# L022 主城天象同步中心次日一键接线清单

> **零冲突说明**：本 PR 严格遵守 200 路全并发零冲突硬文件锁，**未修改任何存量 `.java` 文件**。以下列出合并主干后，将 `L022TownWeatherSyncHub` 挂载到 5 条主城生命周期链路与可选 L022 扩展模块的最小 2 行接线代码。

## 1. 初始化单例（`GameContext` / `ZenithPillarHub`）

在 `ZenithPillarHub` 或 `GameContext` 持有单个 `L022TownWeatherSyncHub` 实例，复用已有 `TownWeatherClockService`：

```java
// 默认只读委托 TownWeatherClockService
private final L022TownWeatherSyncHub townWeatherSyncHub =
    new L022TownWeatherSyncHub(this.townWeather);
```

若后续合并了 `L022GmWeatherPreviewController`，可通过构造 `L022WeatherSnapshotCache` 时注入 `LongFunction<PreviewOverride>` 实现 GM 预览热切换：

```java
L022WeatherSnapshotCache cache = new L022WeatherSnapshotCache(
    this.townWeather,
    L022WeatherSnapshotCache.DEFAULT_TRANSITION_DURATION_MS,
    nowMs -> gmPreviewController.activeOverrideAt(nowMs));
```

## 2. 5 条主城同步链路最小 2 行注册代码

假设下行天象同步协议号常量为 `OPCODE_TOWN_WEATHER_SYNC`（按最终协议表分配）。

### 链路 1：进城加载完成（`StageLoadRouter.publishVillageEntryIfNeeded`）
- **位置**：`server-source/src/main/java/org/jfzr/handler/StageLoadRouter.java`（L138 `TownServiceRouter.sendActualOtherPlayers` 之后）
```java
game.ctx.zenith().townWeatherSyncHub().onTownEnter(
    clientSession, clientSession.currentStage(),
    payload -> game.ctx.sendPacket(clientSession, new Packet(OPCODE_TOWN_WEATHER_SYNC, payload)));
```

### 链路 2：出本回城（`TownServiceRouter.onReturnVillage` / `publishVillageTail`）
- **位置**：`server-source/src/main/java/org/jfzr/handler/TownServiceRouter.java`（L218 发送 `0x2B67` 之后，或 L306 `publishVillageTail` 尾部）
```java
game.ctx.zenith().townWeatherSyncHub().onVillageReturn(
    clientSession, text,
    payload -> game.ctx.sendPacket(clientSession, new Packet(OPCODE_TOWN_WEATHER_SYNC, payload)));
```

### 链路 3：城镇传送（`TownTravelSync.onPacket`）
- **位置**：`server-source/src/main/java/org/jfzr/game/TownTravelSync.java`（L48 发送 `18557` 回执之后）
```java
gameContext.zenith().townWeatherSyncHub().onTownTravel(
    clientSession, village,
    payload -> gameContext.sendPacket(clientSession, new Packet(OPCODE_TOWN_WEATHER_SYNC, payload)));
```

### 链路 4：动态切频道握手（`SessionGatewayRouter.sendDynamicChannelHandoff`）
- **位置**：`server-source/src/main/java/org/jfzr/handler/SessionGatewayRouter.java`（L120 发送时钟帧之后）
```java
game.ctx.zenith().townWeatherSyncHub().onChannelHandoff(
    clientSession, clientSession.currentStage(),
    payload -> game.ctx.sendPacket(clientSession, new Packet(OPCODE_TOWN_WEATHER_SYNC, payload)));
```

### 链路 5：主城定时天象跃迁广播（1 秒定时调度循环）
- **位置**：服务端定时任务调度器（每 1,000 ms 执行一次，覆盖 15 分钟窗口跃迁与 15 秒过渡平滑步进）
```java
List<L022TownWeatherSyncHub.TownRecipient> recipients = gameContext.sessions().all().stream()
    .map(s -> new L022TownWeatherSyncHub.TownRecipient(
        L022TownWeatherSyncHub.resolveSessionKey(s),
        s.currentStage() != null && !s.currentStage().isBlank() ? s.currentStage() : "town_default",
        s.villageEntry(),
        payload -> gameContext.sendPacket(s, new Packet(OPCODE_TOWN_WEATHER_SYNC, payload))))
    .toList();
gameContext.zenith().townWeatherSyncHub().tickTransitionBroadcast(System.currentTimeMillis(), recipients);
```

## 3. 会话下线清理（可选）

在 `SessionManager` 断开连接清理处调用：

```java
gameContext.zenith().townWeatherSyncHub().stormGuard()
    .clearSession(L022TownWeatherSyncHub.resolveSessionKey(session));
```

## 4. 验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -cp server-source/build/classes:app/lib/* \
  -d /tmp/l022-test-classes server-source/src/test/java/org/jfzr/expansion/L022TownWeatherSyncTest.java
java -cp /tmp/l022-test-classes:server-source/build/classes:app/lib/* \
  org.jfzr.expansion.L022TownWeatherSyncTest
```
