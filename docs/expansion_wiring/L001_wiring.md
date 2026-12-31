# L001 安全遥测全解码路由器次日挂载清单

## 1. 背景与变更边界

- **基线提交**：`7762519cf4b71769a47675f59cc31976ddbb3a4b`（`main`）
- **独占实现包**：`org.jfzr.expansion.l001`
  - `SecurityTelemetryOpcodes`：声明 5 条 `SecuritySystem` C2S 协议（`0x35DF`、`0x38F0`、`0xA14C`、`0xD9D9`、`0xDCE6`），严格排除 `DevEnvSystem`（`0x0019`、`0x764E`、`0xA528`）。
  - `SecurityTelemetryCodec`：有界小端 + 严格 UTF-16LE（拒绝未消费尾字节、越界长度、非法代理项与缺失 NUL 终止符）逐字节解码器。
  - `SecurityTelemetryRouter`：统一入口 `dispatch(Database, SessionManager, Session, Packet)`，支持选角前、加载期、常规游戏态，直接联动 `FairPlayRiskRegistry` / `FairPlayEnforcementEngine` / `FairPlayBanStore`。
  - `SecurityTelemetryAuditStore`：通过 `db.open()` + `WriteTxn.withFiveSecondWait` 惰性建表 `l001_security_telemetry_audit`，不触碰 `Database.java` 与 `data/*Migration.java`。

## 2. 次日合入主干核心两行挂载

合并时仅需执行以下核心改动，即可将 5 条 `SecuritySystem` C2S 协议从静默丢弃切换至全解码 + FairPlay 分层风控：

### 挂载点 A：`P12WaveRouter.REDLINE_LIST` 仅保留 `DevEnvSystem` 3 条红线

文件：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`（L49-51）

```java
// 修改前：
private static final int[] REDLINE_LIST = {
  0x0019, 0x764E, 0xA528, 0x35DF, 0x38F0, 0xA14C, 0xD9D9, 0xDCE6
};

// 修改后（仅保留 DevEnvSystem 3 条指令）：
private static final int[] REDLINE_LIST = {
  0x0019, 0x764E, 0xA528
};
```

### 挂载点 B：`GameHandler.buildRoutes()` 注册路由并放行预选角 / 加载期门控

1. 文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（`buildRoutes()` L291-305）

```java
index.immediate(
    "security.telemetry",
    (h, s, p) -> org.jfzr.expansion.l001.SecurityTelemetryRouter.dispatch(
        h.ctx.database(), h.ctx.sessions(), s, p),
    org.jfzr.expansion.l001.SecurityTelemetryOpcodes.allOpcodes());
```

2. 文件：`server-source/src/main/java/org/jfzr/handler/OpcodeCatalog.java`（`isPreCharacterAllowed` L132-157 与 `isAllowedDuringLoading` L159-177）

在两个 `switch` 之前（或 `default` 分支）放行安全遥测白名单：

```java
if (org.jfzr.expansion.l001.SecurityTelemetryOpcodes.supports(opcode)) {
  return true;
}
```

> **注意**：`DevEnvSystem`（`0x0019`、`0x764E`、`0xA528`）仍保留在 `P12WaveRouter.REDLINE_LIST` 且 `SecurityTelemetryOpcodes.supports(...)` 恒返回 `false`，不会被放行或注册。

### 挂载点 C：登录 / 重连网关入口校验 `SecurityEnforcementCoordinator.isBlocked(...)`

当 SQLite 写库短暂只读或超时时，`SecurityEnforcementCoordinator` 与 `SecurityTelemetryRouter` 均会立即执行 fail-closed 断链，并将作弊主体写入按 `Database` 共享的有界内存临时黑名单（`tempBlocklist`，默认 30 分钟 TTL）。为使该临时黑名单在进程内拦截即时重连，次日合入主干时需在登录 / 重连网关入口的封禁检查处（原调用 `FairPlayBanStore.isBanned(...)` 或 `FairPlayBanStore.activeBan(...)` 之前）接入：

```java
if (org.jfzr.expansion.l001.SecurityEnforcementCoordinator.isBlocked(
    db, account, characterId, remoteIp)) {
  // 拒绝登录 / 重连并关闭通道，同时覆盖 30 分钟临时黑名单与持久化 FairPlayBanStore 封禁
  session.revoke();
  if (session.channel() != null) {
    session.channel().close();
  }
  return;
}
```

若网关层持有 `SecurityEnforcementCoordinator` 实例，亦可直接调用实例方法 `coordinator.isBlocked(account, characterId, remoteIp)`，其底层共享同一按 `Database` 隔离的有界临时黑名单。

## 3. 伴随回归调整与验证命令

次日执行挂载后，同步将 `server-source/src/test/java/P12AllWavesRegression.java` L57-59 的 `REDLINE_OPCODES` 更新为 `{0x0019, 0x764E, 0xA528}`，并运行：

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
# 编译并运行 L001SecurityTelemetryEnforcementTest、P12AllWavesRegression、LiveGmAndBanRegression
```

## 4. 一键回滚

若上线后需紧急回退至红线静默丢弃行为，只需还原挂载点 A 与挂载点 B 两处代码，即可恢复 `0x35DF/0x38F0/0xA14C/0xD9D9/0xDCE6` 落入 `Preparation.ISOLATED`，且已写入的 `l001_security_telemetry_audit` 表与 `p9_fairplay_bans` 账本互不破坏。
