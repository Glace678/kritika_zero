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

## 3. 伴随回归调整与验证命令

次日执行挂载后，同步将 `server-source/src/test/java/P12AllWavesRegression.java` L57-59 的 `REDLINE_OPCODES` 更新为 `{0x0019, 0x764E, 0xA528}`，并运行：

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
# 编译并运行 L001SecurityTelemetryEnforcementTest、P12AllWavesRegression、LiveGmAndBanRegression
```

## 4. 哈希白名单配置、空表安全模式与灰度切换

### 4.1 基线文件格式与加载路径

`SecurityHashWhitelist.loadFromFile(Path, UnknownDllPolicy)` / `loadFromLines(List<String>, UnknownDllPolicy)` 读取 UTF-8 文本配置（建议部署路径如 `config/l001_hash_whitelist.conf`，不随源码仓库提交生产二进制清单）：

```text
# 格式：<category>|<relative_path_or_module>|<hex_hash_1>,<hex_hash_2>
# category 支持 resource / res / dll / module；哈希支持 32 位 MD5 或 64 位 SHA-256（大小写不敏感）
resource|Data/Table/SkillInfo.xml|0123456789abcdef0123456789abcdef
dll|Bin/Win32/GameCore.dll|0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef
dll|d3d9.dll|0123456789abcdef0123456789abcdef
```

- **词法段栈规范化**：`SecurityHashWhitelist.normalizePath` 统一将 `\` 转为 `/`，按段栈折叠 `.` 与 `..`、剥离末尾 `/` 并转为 `Locale.ROOT` 小写（例如 `data/./skill.pak`、`data/x/../skill.pak`、`data/skill.pak/` 均统一为 `data/skill.pak`）。
- **非法路径硬拦截**：穿透根目录的越界遍历（如 `../skill.pak`、`data/../../skill.pak`）及包含 `\0` 或 ISO 控制字符的路径，在 `verifyResourceHash` 与 `verifyDllHash` 中均直接返回 `Kind.RESOURCE`（`hard = true`）高危信号，不受空表安全模式放行影响。

### 4.2 默认策略、空表安全模式与灰度切换步骤

- **未武装空表安全模式**：`SecurityHashWhitelist.emptyUnarmed()`（或未添加任何条目的 `builder().build()`）中 `isArmed() == false`。当 `dllHashes` 为空且未显式调用 `Builder.enforceEmptyDllTable(true)` 时，`verifyDllHash` 对合法路径返回 `Signal.OK`，避免灰度上线初期未导入官方 DLL 基线时误封全服正常玩家。
- **未知资源策略（`UnknownResourcePolicy`）**：
  - `ALLOW`（默认）：兼容既有行为，未登记资源返回 `Signal.OK`。
  - `OBSERVE`：已武装状态下对未登记资源产出权重 `35` 的非 `hard` 观测信号。
  - `QUARANTINE`：已武装状态下对未登记资源产出权重 `85` 的隔离信号。
- **灰度切换步骤**：
  1. 初始挂载阶段使用 `SecurityHashWhitelist.emptyUnarmed()`，通过 `l001_security_telemetry_audit` 审计表采集客户端全量资源与 DLL 哈希样本。
  2. 生成只读基线文件并通过 `loadFromFile` 加载，先配置 `UnknownResourcePolicy.OBSERVE` + `UnknownDllPolicy.QUARANTINE` 观测误报率。
  3. 确认零误报后按需切换至 `UnknownResourcePolicy.QUARANTINE` 或 `UnknownDllPolicy.AUTO_SUSPEND`。

## 5. 一键回滚

若上线后需紧急回退至红线静默丢弃行为，只需还原挂载点 A 与挂载点 B 两处代码，即可恢复 `0x35DF/0x38F0/0xA14C/0xD9D9/0xDCE6` 落入 `Preparation.ISOLATED`，且已写入的 `l001_security_telemetry_audit` 表与 `p9_fairplay_bans` 账本互不破坏；若仅需回退白名单强拦策略，可将白名单切换回 `SecurityHashWhitelist.emptyUnarmed()` 或 `UnknownResourcePolicy.ALLOW` / `OBSERVE`，无数据库结构变更。
