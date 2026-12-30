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
