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

### 挂载点 C（推荐加速回收）：会话断连时调用 L001 统一清理入口

L001 内部三大状态表（`DebuggerLatchAndReplayGuard`、`PacketDriftCrossValidator`、`SecurityEnforcementCoordinator` 与 `TelemetryFloodGuard`）均已内置硬容量上限与空闲 TTL 自动淘汰，即使未接入断连回调也不会发生无界内存增长。为加速正常断线会话的即时内存释放，次日主干合入时建议在会话关闭/移除回调（如 `SessionManager` 断连清理路径）补充调用：

```java
packetDriftCrossValidator.clearSession(session);
securityEnforcementCoordinator.clearSession(session.id());
```

> **安全边界**：`DebuggerLatchAndReplayGuard` 的 `latchedIdentities` 与 `TelemetryFloodGuard` 的压制态会话不会因客户端主动断连而清零，防止攻击者通过短连接断线重连洗白锁存或限流状态。

## 3. 伴随回归调整与验证命令

次日执行挂载后，同步将 `server-source/src/test/java/P12AllWavesRegression.java` L57-59 的 `REDLINE_OPCODES` 更新为 `{0x0019, 0x764E, 0xA528}`，并运行：

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
# 编译并运行 L001SecurityTelemetryEnforcementTest、L001RedTeamDefenseTest、
# L001DriftAndWhitelistTest、L001ConcurrentEnforcementTest、L001StateBoundednessTest、
# P12AllWavesRegression、LiveGmAndBanRegression
```

## 4. 一键回滚

若上线后需紧急回退至红线静默丢弃行为，只需还原挂载点 A 与挂载点 B 两处代码，即可恢复 `0x35DF/0x38F0/0xA14C/0xD9D9/0xDCE6` 落入 `Preparation.ISOLATED`，且已写入的 `l001_security_telemetry_audit` 表与 `p9_fairplay_bans` 账本互不破坏。
