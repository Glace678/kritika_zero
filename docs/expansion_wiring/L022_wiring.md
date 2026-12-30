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
