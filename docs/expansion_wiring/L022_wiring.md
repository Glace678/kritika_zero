# L022 确定性天象历、夜间门控与平滑氛围接线文档

## 1. 模块定位与隔离边界
L022 扩展模块位于 `org.jfzr.expansion.l022`，以零侵入装饰器方式叠加在现有 `org.jfzr.feature.zenith.TownWeatherClockService` 之上，不修改 `TownWeatherClockService` 原版 6 态马尔可夫矩阵与 `LoopG14ZenithPillarsRegression` 既定快照契约。

| 类名 | 职责 | 线程安全性 |
|---|---|---|
| `CelestialEvent` | 定义 9 态天象枚举（含 `nightOnly` 标记与 RGB/湿度微调系数） | 不可变枚举，线程安全 |
| `L022ClampedAtmosphere` | 不可变渲染值域契约：拒绝非有限值，钳制湿度与 RGB 至 `[0,1]`、`gameHour ∈ [0,24)`、`solarElevationDeg ∈ [-90,90]` | 不可变 `record`，线程安全 |
| `L022CelestialAlmanacEngine` | 纯 UTC 数学天象历判定（节气、朔望月满月/血月、流星雨、周年庆星空）与昼夜门控（`solarElevationDeg <= -6.0°`） | 无锁纯函数，跨频道 100% 确定性一致 |
| `L022SmoothAtmosphereBlender` | 在 900,000 ms 窗口切换后默认 60,000 ms 过渡带内仅读取 `windowIndex - 1` 与 `windowIndex` 门控后状态，按三次埃尔米特 `smoothstep` 插值 | 无锁纯函数，线程安全 |

## 2. 确定性规则与不变量
1. **昼夜门控**：
   - 当 `solarElevationDeg > -6.0°`（白昼及民用晨昏蒙影期）时，底层 `AURORA` 按 `Math.floorMod(windowIndex, 2L) == 0L ? OVERCAST : SUNNY` 确定性降级，且 `surfaceWetness` 与环境光 RGB 同步按降级天气重算。
   - 所有 `nightOnly = true` 的天象（`WINTER_SOLSTICE_AURORA`、`FULL_MOON`、`BLOOD_MOON`、`METEOR_SHOWER`、`ANNIVERSARY_STARFALL`）在 `solarElevationDeg > -6.0°` 时严格不触发。
2. **纯 UTC 天象历**：
   - 节气窗口：春分 `03/20–03/21`、夏至 `06/20–06/21`、秋分 `09/22–09/23`、冬至极光 `12/21–12/22`（夜间）。
   - 流星雨窗口：英仙座 `08/12–08/13`（夜间）、双子座 `12/13–12/14`（夜间）。
   - 周年庆星空：默认 `02/26–02/27`（夜间），可通过构造器指定自定义 `MonthDay` 区间。
   - 朔望月与血月：以 `2000-01-06T18:14:00Z` 为基准新月、周期 `29.530588853` 天纯数学推演月相 `phase ∈ [0, 1)`；满月区间 `[0.47, 0.53]`（夜间）；当朔望月序号满足 `Math.floorMod(lunationIndex, 6L) == 0L` 且处于核心满月 `[0.485, 0.515]` 时触发罕见 `BLOOD_MOON`（夜间）。
3. **900 秒窗口边界平滑**：
   - 在每个 900,000 ms 窗口起始后 `blendDurationMs`（默认 `60_000 ms`）内，令 `t = smoothstep(elapsedInWindow / blendDurationMs)`，对 `previous(windowIndex - 1)` 与 `current(windowIndex)` 的 `surfaceWetness` 和 `(ambientR, ambientG, ambientB)` 连续插值；跨窗口 1ms 跳变 `< 0.002`。

## 3. 建议接线入口（未来合入主线参考）
后续如需在主城广播或只读观测端启用 L022，仅需将以下只读采样点包装为 `L022SmoothAtmosphereBlender`：

- **`ZenithPillarHub` (`server-source/src/main/java/org/jfzr/feature/zenith/ZenithPillarHub.java`)**：
  ```java
  private final L022CelestialAlmanacEngine celestialAlmanac =
      new L022CelestialAlmanacEngine(townWeather);
  private final L022SmoothAtmosphereBlender smoothAtmosphere =
      new L022SmoothAtmosphereBlender(celestialAlmanac);
  ```
  在主城状态播报或客户端氛围同步处调用 `smoothAtmosphere.sampleAt(epochMillis)`，直接下发已门控、平滑且钳制在 `[0,1]` 的 `L022ClampedAtmosphere`（含 `celestialEvent()` 字段供客户端挂载天空盒/粒子彩蛋）。
- **`TownSkyAlmanac` (`server-source/src/main/java/org/jfzr/feature/zenith/TownSkyAlmanac.java`)**：
  可在独立扩展导出命令中调用 `L022SmoothAtmosphereBlender.sampleAt(epoch)` 输出带 `celestialEvent` 列的新版 TSV，不影响既有 `P18_TOWN_ALMANAC_V1` 格式。

## 4. 构建与验证命令
```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

javac --release 21 -encoding UTF-8 \
  -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l022_tc \
  server-source/src/test/java/org/jfzr/expansion/L022CelestialAlmanacTest.java \
  server-source/src/test/java/org/jfzr/feature/zenith/LoopG14ZenithPillarsRegression.java

LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l022_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L022CelestialAlmanacTest

LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l022_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.feature.zenith.LoopG14ZenithPillarsRegression
```

---

<!-- Merged from PR #1053 -->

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

---

<!-- Merged from PR #1100 -->

# L022 安全历法包装器与服务端权威防伪造天象网关挂载说明

## 1. 模块边界（L022 独占写锁）

本模块严格隔离在 `org.jfzr.expansion.l022` 命名空间内，**不修改**任何存量共享文件（`TownSkyAlmanac.java`、`TownWeatherClockService.java`、`Session.java`、`TownServiceRouter.java`）：

- `server-source/src/main/java/org/jfzr/expansion/l022/L022SafeAlmanacGuard.java`
  - 封堵红队攻击面②：提供无溢出 UTC 日期/Instant/毫秒采样与天象年鉴导出，限定安全年份域 `[-9999, 9999]` 与最大导出跨度 `32` 游戏日（`<= 3,072` 步），拦截 `LocalDate.MIN/MAX`、`Instant.MIN/MAX`、`Long.MAX_VALUE` 及超大跨度 DoS，且不向外泄漏 `ArithmeticException` / `DateTimeException`。
- `server-source/src/main/java/org/jfzr/expansion/l022/L022AuthoritativeWeatherGateway.java`
  - 封堵红队攻击面①：面向客户端的天气与主城增益查询网关，强制以服务端 `Clock.systemUTC()` 与 `Session.currentStage()` 白名单校验结果为唯一权威来源，彻底忽略客户端请求中的时间戳、城镇 ID 与天气提示。
- `server-source/src/test/java/org/jfzr/expansion/L022SecurityAndCalendarTest.java`
  - 覆盖红队边界拦截（耗时 `< 50ms`）、公元前/1969/闰日/非闰年/Y2038 确定性、防伪造时钟与城镇告警计数及关键词注入归一化回归测试。

## 2. 安全网关挂载方式

### 2.1 客户端天气与增益查询入口

在扩展路由或主城协议处理器中持有单例 `L022AuthoritativeWeatherGateway`（默认绑定 `Clock.systemUTC()` 与内置合法主城白名单），将客户端请求直接交由网关处理：

```java
L022AuthoritativeWeatherGateway weatherGateway = new L022AuthoritativeWeatherGateway();

var req = new L022AuthoritativeWeatherGateway.ClientWeatherQueryReq(
    clientPayloadEpochMs, clientPayloadZoneId, clientPayloadWeatherHint);
var response = weatherGateway.handleClientWeatherQuery(session, req);
```

- **时钟权威**：忽略 `clientEpochMs`，若与服务端 UTC 偏差超过 `±60,000 ms` 则递增 `weatherGateway.spoofAttemptCount()`。
- **城镇权威与防词元注入**：忽略 `clientZoneId`，从 `session.currentStage()` 查主城白名单；若玩家上报主城与权威主城不一致则递增 `spoofAttemptCount()`。未登记或含 `citadel`/`sanctum`/`harbor`/`port` 注入词元的未知主城统一归一化为 `town_default`（严格 `1.00` 倍率）。
- **无客户端载荷场景**：服务端内部结算/同步主城增益时直接调用 `weatherGateway.resolveAuthoritativeZoneBuff(session)`。

### 2.2 控制台/导出工具安全历法入口

对外部输入日期、Instant 或导出跨度的查询与导出调用，统一替换为 `L022SafeAlmanacGuard`：

```java
var sample = L022SafeAlmanacGuard.safeSampleUtcDateTime(clock, utcDate, hour, minute, second);
var instantSample = L022SafeAlmanacGuard.safeSampleInstant(clock, instant);
var exportResult = L022SafeAlmanacGuard.safeExportUtcDate(utcDate, days, out);
```

所有方法均返回 `ValidationResult<T>`，调用方通过 `result.accepted()` / `result.rejectionReason()` 处理合法与拒绝分支。

## 3. 本地验证入口

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

mkdir -p /tmp/l022-tc
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l022-tc \
  server-source/src/test/java/org/jfzr/expansion/L022SecurityAndCalendarTest.java

LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l022-tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L022SecurityAndCalendarTest
```
