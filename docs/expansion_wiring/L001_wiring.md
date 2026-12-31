# L001 安全遥测统一流水线次日挂载清单

## 1. 背景与变更边界

- **独占实现包**：`org.jfzr.expansion.l001`（200 路零冲突写锁，不触碰 `Database.java`、`data/*Migration.java`、`Signal.java` 或 `FairPlay*.java`）
  - `SecurityTelemetryOpcodes`：声明 5 条 `SecuritySystem` C2S 协议（`0x35DF`、`0x38F0`、`0xA14C`、`0xD9D9`、`0xDCE6`），严格排除 `DevEnvSystem`（`0x0019`、`0x764E`、`0xA528`）。
  - `SecurityTelemetryCodec`：生产主路径唯一解码器（有界小端 + 严格 UTF-16LE，拒绝未消费尾字节、越界长度、非法代理项与缺失 NUL 终止符）。
  - `SecurityTelemetryPipeline`：包级统一流水线容器，按固定顺序串联全部 6 个核心防御组件：
    1. 唯一解码器 `SecurityTelemetryCodec`；
    2. 全零 32/64 位十六进制哈希拦截（复用 `TelemetryFloodGuard.isSpoofedHexHash`）与会话令牌桶/60 秒去重压制 `TelemetryFloodGuard`；
    3. 服务端权威白名单 `SecurityHashWhitelist`（配置非空时忽略客户端自报 `expectedHash`）；
    4. 发包漂移交叉校验 `PacketDriftCrossValidator`（`0x38F0`/`0xD9D9`）；
    5. 不可逆调试器锁存与重放防护 `DebuggerLatchAndReplayGuard`（`0xDCE6` 及遥测指纹）；
    6. 64 路条带锁幂等封禁、全维度踢线与写库失败兜底 `SecurityEnforcementCoordinator`。
  - `SecurityTelemetryRouter`：统一生产入口门面（`dispatch` / `dispatchDetailed`），按 `Database` 维度持有默认流水线并支持显式注入自定义 `SecurityTelemetryPipeline`。
  - `SecurityTelemetryAuditStore`：全包唯一的 16 列 `l001_security_telemetry_audit` 建表 DDL 与写入入口；`TelemetryFloodGuard` 统一委托至此 16 列结构，热路径 `Signal.OK` 默认零同步写库。
  - `SafeSecurityWireReader`：仅作为内部/历史批量线格式单测辅助类保留，**严禁接入生产主路由**（避免与 `SecurityTelemetryCodec` 线格式冲突）。

## 2. 挂载前必须满足的三项门控

在修改主干 `P12WaveRouter`、`GameHandler` 与 `OpcodeCatalog` 之前，必须逐项确认以下三项前置门控全部满足，严禁带病上线：

1. **门控 1 — 单一 16 列审计表与全链路单测全绿**
   - 静态确认 `org.jfzr.expansion.l001` 内仅存在一处 `CREATE TABLE IF NOT EXISTS l001_security_telemetry_audit`（位于 `SecurityTelemetryAuditStore.java`）。
   - 执行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 零报错，且 `L001SecurityTelemetryEnforcementTest`、`L001DriftAndWhitelistTest`、`L001RedTeamDefenseTest`、`L001ConcurrentEnforcementTest` 与 `L001PipelineIntegrationTest` 全部通过。
2. **门控 2 — `Signal.OK` 零同步写库压测验证**
   - 生产装配必须保持 `auditCleanSignals(false)`（默认值），确认连续正常遥测报文不触发 `WriteTxn.withFiveSecondWait` 同步写库，防止挂载 `index.immediate` 后阻塞 Netty EventLoop 与审计表无界膨胀。
   - 异常报文写入受 `TelemetryFloodGuard` 令牌桶（默认 10 秒 5 条）与 60 秒去重窗口约束。
3. **门控 3 — 真实客户端 5 条协议抓包与 `SecurityTelemetryCodec` 字段顺序核对**
   - 当前仓库 `p12_wire_schemas.tsv` 尚未补齐 `0x35DF`/`0x38F0`/`0xA14C`/`0xD9D9`/`0xDCE6` 的实机抓包定义。
   - 次日解除红线前，须使用真实客户端抓包样本逐字节核对 5 条协议的字段顺序、字符串编码与字节序，确认与 `SecurityTelemetryCodec` 完全一致后再放开主干挂载。

## 3. 白名单配置装配与断连清理钩子

### 3.1 启动期白名单装配示例

在服务启动初始化 `Database` 与 `SessionManager` 后，加载只读白名单并注册至 `SecurityTelemetryRouter`：

```java
Path whitelistPath = Path.of("config/l001_security_whitelist.conf");
SecurityHashWhitelist whitelist =
    SecurityHashWhitelist.loadFromFile(
        whitelistPath, SecurityHashWhitelist.UnknownDllPolicy.QUARANTINE);

SecurityTelemetryPipeline pipeline =
    SecurityTelemetryPipeline.builder(ctx.database(), ctx.sessions())
        .whitelist(whitelist)
        .auditCleanSignals(false) // 生产环境务必保持 false，避免 Signal.OK 同步写库
        .build();

SecurityTelemetryRouter.registerPipeline(ctx.database(), pipeline);
```

白名单配置文件行格式（`#` 为注释）：

```text
# category|normalized_path_or_module|comma_separated_md5_or_sha256_hashes
resource|Data/Table/SkillInfo.xml|0123456789abcdef0123456789abcdef
dll|Bin/Win32/GameCore.dll|0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
```

### 3.2 会话断连清理与停服钩子

在会话断连回调中调用清理钩子释放每会话漂移基线与防洪桶状态（注意：`DebuggerLatchAndReplayGuard` 的调试器锁存态按规范账号/IP 保留，不会被断连清零）：

```java
// 会话断开时释放临时基线与防洪桶
org.jfzr.expansion.l001.SecurityTelemetryRouter.onSessionDisconnected(ctx.database(), session);

// 停服释放 Database 对应流水线及后台重试线程
org.jfzr.expansion.l001.SecurityTelemetryRouter.clearPipeline(ctx.database());
```

## 4. 次日合入主干核心两行挂载

三项门控全部确认后，仅需执行以下核心改动，即可将 5 条 `SecuritySystem` C2S 协议从静默丢弃切换至全链路防御：

### 挂载点 A：`P12WaveRouter.REDLINE_LIST` 仅保留 `DevEnvSystem` 3 条红线

文件：`server-source/src/main/java/org/jfzr/feature/P12WaveRouter.java`（L49-53）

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

## 5. 伴随回归调整与验证命令

次日执行挂载后，同步将 `server-source/src/test/java/P12AllWavesRegression.java` L57-59 的 `REDLINE_OPCODES` 更新为 `{0x0019, 0x764E, 0xA528}`，并运行：

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
# 编译并运行 L001PipelineIntegrationTest、L001SecurityTelemetryEnforcementTest、
# L001DriftAndWhitelistTest、L001RedTeamDefenseTest、L001ConcurrentEnforcementTest、
# P12AllWavesRegression、LiveGmAndBanRegression
```

## 6. 一键回滚

若上线后需紧急回退至红线静默丢弃行为，只需还原挂载点 A 与挂载点 B 两处代码，即可恢复 `0x35DF/0x38F0/0xA14C/0xD9D9/0xDCE6` 落入 `Preparation.ISOLATED`，且已写入的 16 列 `l001_security_telemetry_audit` 表与 `p9_fairplay_bans` 账本互不破坏。
