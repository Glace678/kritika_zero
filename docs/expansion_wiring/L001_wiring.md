# L001 安全遥测全生命周期次日挂载清单

## 1. 背景与变更边界

- **基线提交**：`c76e293b7c4418ee9f28afb345869eede2877633`（`main @ c76e293b7`）
- **独占实现包**：`org.jfzr.expansion.l001`
  - `SecurityTelemetryOpcodes`：声明 5 条 `SecuritySystem` C2S 协议（`0x35DF`、`0x38F0`、`0xA14C`、`0xD9D9`、`0xDCE6`），严格排除 `DevEnvSystem`（`0x0019`、`0x764E`、`0xA528`）。
  - `SecurityTelemetryCodec`：有界小端 + 严格 UTF-16LE（拒绝未消费尾字节、越界长度、非法代理项与缺失 NUL 终止符）逐字节解码器。
  - `SecurityTelemetryRouter`：统一入口 `dispatch(Database, SessionManager, Session, Packet)`，支持二次密码前、选角前、加载期与常规游戏态，无角色/二次密码前置依赖，直接联动 `FairPlayRiskRegistry` / `FairPlayEnforcementEngine` / `FairPlayBanStore`。
  - `SecurityTelemetryAuditStore`：通过 `db.open()` + `WriteTxn.withFiveSecondWait` 惰性建表 `l001_security_telemetry_audit`，不触碰 `Database.java` 与 `data/*Migration.java`。
  - `L001WiringContractVerifier`：只读门控与红线契约自检器（不修改全局单例、不写入 SQLite），提供 `PRE_WIRING` 与 `POST_WIRING` 两种校验模式，一键核验 5 条 `SecuritySystem` 放行矩阵与 3 条 `DevEnvSystem` 红线隔离矩阵。

## 2. 次日合入主干四处核心挂载点

合并时按以下 4 个精确挂点执行改动，即可使 5 条 `SecuritySystem` C2S 协议在全生命周期（二次密码前、选角前、加载期、常规游戏态）贯通，且预登录与已登录断连均精确回收会话态：

### 挂载点 A：`P12WaveRouter.REDLINE_LIST` 仅保留 `DevEnvSystem` 3 条红线

文件：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`（`L51-53`）

```java
// 修改前（L51-53）：
private static final int[] REDLINE_LIST = {
  0x0019, 0x764E, 0xA528, 0x35DF, 0x38F0, 0xA14C, 0xD9D9, 0xDCE6
};

// 修改后（仅保留 DevEnvSystem 3 条红线）：
private static final int[] REDLINE_LIST = {
  0x0019, 0x764E, 0xA528
};
```

### 挂载点 B：`GameHandler.buildRoutes()` 注册安全遥测路由

文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（`buildRoutes()` `L604-619`）

在 `index.freeze(...)` 之前插入：

```java
index.immediate(
    "security.telemetry",
    (h, s, p) -> org.jfzr.expansion.l001.SecurityTelemetryRouter.dispatch(
        h.ctx.database(), h.ctx.sessions(), s, p),
    org.jfzr.expansion.l001.SecurityTelemetryOpcodes.allOpcodes());
```

### 挂载点 C：`OpcodeCatalog` 三重生命周期门控统一放行

文件：`server-source/src/main/java/org/jfzr/handler/OpcodeCatalog.java`

`GameHandler.dispatchTarget`（`L899-908`）在进入目标路由前会先执行 `!OpcodeCatalog.isAllowedBeforeSecondPassword(op) && rejectIfSecondPasswordRequired(...)`（`L1046-1060`）。因此必须在以下**全部三处**门控方法的 `switch` 之前统一插入放行语句，缺一不可：

1. `isAllowedBeforeSecondPassword(int opcode)`（`L161-182`）：确保开启二次密码账号在通过二次密码前上报的 `0xDCE6` / `0xA14C` / `0x35DF` / `0x38F0` / `0xD9D9` 不被拦截吞没。
2. `isPreCharacterAllowed(int opcode)`（`L184-210`）：确保选角前阶段安全遥测正常抵达路由器。
3. `isAllowedDuringLoading(int opcode)`（`L212-224`）：确保切图与副本加载期安全遥测不被加载门控丢弃。

三处均在 `return switch (opcode) {` 之前插入：

```java
if (org.jfzr.expansion.l001.SecurityTelemetryOpcodes.supports(opcode)) {
  return true;
}
```

> **红线约束**：`DevEnvSystem`（`0x0019`、`0x764E`、`0xA528`）必须继续保留在 `P12WaveRouter.REDLINE_LIST`，且 `SecurityTelemetryOpcodes.supports(...)` 与上述三重门控对这 3 条 Opcode 恒返回 `false`。

### 挂载点 D：`GameHandler.onDisconnect` 入口清理（空账号早退之前）

文件：`server-source/src/main/java/org/jfzr/handler/GameHandler.java`（`onDisconnect(Session session)` `L1287-1299`）

`GameHandler.onDisconnect` 在 `L1295-1299` 对 `accountKey.isEmpty()` 的预登录短连接会提前 `return`，不会进入 `cleanupOnlineModesOnDisconnect`（`L1309`）。因此 L001 会话态（如 `PacketDriftCrossValidator` 漂移基线与会话防洪状态）的断连清理钩子**必须置于 `L1287-1290`**——紧随 `org.jfzr.fairplay.FairPlayBanStore.clearSessionRecheck(session)`（`L1289`），且位于 `if (accountKey.isEmpty())`（`L1295`）提前返回之前：

```java
  @Override
  public void onDisconnect(Session session) {
    clearConsecutiveRouteFailures(session);
    org.jfzr.fairplay.FairPlayBanStore.clearSessionRecheck(session);
    // L001 挂载点 D：在 accountKey.isEmpty() 早退之前回收预登录与已登录会话的 L001 状态
    // 例如：l001DriftValidator.clearSession(session);
    if (session == null) {
      SessionGatewayRouter.onDisconnect(this, null, false);
      return;
    }
    String accountKey = SessionManager.accountKey(session.account());
    if (accountKey.isEmpty()) {
      boolean owned = this.ctx.sessions().releaseAccountOwnership(session);
      SessionGatewayRouter.onDisconnect(this, session, owned);
      return;
    }
```

## 3. 伴随回归调整与验证命令

次日执行上述 4 处挂载后：

1. 同步将 `server-source/src/test/java/P12AllWavesRegression.java`（`L59-61`）中的 `REDLINE_OPCODES` 更新为 `{0x0019, 0x764E, 0xA528}`。
2. 执行编译与契约自检回归：

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
# 运行 L001 全部 5 套回归与主干回归：
# - org.jfzr.expansion.L001WiringGateContractTest（上线后可进一步断言 L001WiringContractVerifier.verifyPostWiring().requirePassed()）
# - org.jfzr.expansion.L001SecurityTelemetryEnforcementTest
# - org.jfzr.expansion.L001ConcurrentEnforcementTest
# - org.jfzr.expansion.L001DriftAndWhitelistTest
# - org.jfzr.expansion.L001RedTeamDefenseTest
# - P12AllWavesRegression / LiveGmAndBanRegression
```

## 4. 一键回滚

若上线后需紧急回退至红线静默丢弃行为，还原挂载点 A、B、C、D 四处代码（并将 `P12AllWavesRegression.REDLINE_OPCODES` 恢复为 8 条红线），即可恢复 `0x35DF/0x38F0/0xA14C/0xD9D9/0xDCE6` 落入 `Preparation.ISOLATED`，且已写入的 `l001_security_telemetry_audit` 表与 `p9_fairplay_bans` 账本互不破坏。
