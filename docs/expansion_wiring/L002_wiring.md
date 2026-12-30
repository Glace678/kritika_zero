# L002 DevEnvSystem 零信任路由一键挂载清单

本文档声明 `org.jfzr.expansion.l002` 独占扩展模块对 `ClientUplinkTable.java:427-435` 中全部 **9 条 `DevEnvSystem` 上行协议** 的路由治理与一键挂载清单。

> **写锁边界说明**：本批次遵循 200 路并发独占写锁，未修改 `FeatureCommandRouter.java`、`FrameCodec.java` 或 `GameHandler.java` 等存量共享文件；合入阶段只需在 `FeatureCommandRouter.bindFeatures(...)` 中添加 1 行注册调用即可完成全量接管。

## 1. 全部 9 条 DevEnvSystem 上行路由清单

| 序号 | 十六进制 Opcode | 十进制 | 协议名称 (`ClientUplinkTable`) | 分组 | L002 处理器 / 治理策略 |
| --- | --- | --- | --- | --- | --- |
| 1 | `0x084B` | `2123` | `ToServer::DevEnvSystem::UiMemoryProfile` | MemoryProfile | `DevEnvGuardRouter` -> `L002MemoryProfileGuard`（2048B 硬上限 + 非 GM 零信任封锁 + 令牌桶限流 + 日志清洗） |
| 2 | `0x0BE1` | `3041` | `ToServer::DevEnvSystem::TotalMemoryProfile` | MemoryProfile | `DevEnvGuardRouter` -> `L002MemoryProfileGuard`（同上） |
| 3 | `0x1659` | `5721` | `ToServer::DevEnvSystem::LuaAndSoundMemoryProfile` | MemoryProfile | `DevEnvGuardRouter` -> `L002MemoryProfileGuard`（同上） |
| 4 | `0x1CDE` | `7390` | `ToServer::DevEnvSystem::FileBufferMemoryProfile` | MemoryProfile | `DevEnvGuardRouter` -> `L002MemoryProfileGuard`（同上） |
| 5 | `0xC323` | `49955` | `ToServer::DevEnvSystem::CacheMemoryProfile` | MemoryProfile | `DevEnvGuardRouter` -> `L002MemoryProfileGuard`（同上） |
| 6 | `0x0C98` | `3224` | `ToServer::DevEnvSystem::Cheat` | DevEnv / Cheat | 零信任 GM 守卫组（非 `SUPER_ADMIN`/`GM_OPERATOR` 100% 硬拒 + FairPlay 取证与断连） |
| 7 | `0x55C3` | `21955` | `ToServer::DevEnvSystem::RequestWatchMode` | DevEnv / Watch | 零信任 GM 守卫组（同上） |
| 8 | `0x88D2` | `35026` | `ToServer::DevEnvSystem::CheatOptionList` | DevEnv / Cheat | 零信任 GM 守卫组（同上） |
| 9 | `0xB0DA` | `45274` | `ToServer::DevEnvSystem::CheatCommandList` | DevEnv / Cheat | 零信任 GM 守卫组（同上） |

## 2. 一键挂载接入示例

在 `FeatureCommandRouter.bindFeatures(UnifiedOpcodeDispatcher.Builder<GameHandler> index)` 中挂载 `DevEnvGuardRouter`：

```java
org.jfzr.expansion.l002.DevEnvGuardRouter.register((name, scope, request, codes) ->
    index.register(scope, name, Preparation.IMMEDIATE,
        (h, s, p) -> requireDispatch(h, s, request.handle(h.ctx, s, p), p), codes));
```

挂载后：
1. 全部 5 条 `*MemoryProfile` 协议（`0x084B` / `0x0BE1` / `0x1659` / `0x1CDE` / `0xC323`）在落入 `noteUnroutedInput` 前即被 `DevEnvGuardRouter.tryHandle(...)` 截获并返回 `true`。
2. 执行严格四级短路流水线：
   - **Stage 1（长度硬闸门）**：零反序列化直接判断 `packet.bodyLength() > maxProfileBytes`（默认 `2048` 字节），超限立刻硬拒并上报高权 `Signal(Kind.RATE, 55, ...)`。
   - **Stage 2（零信任鉴权）**：通过 `L002GmRoleLookup` 只读查询 `p9_gm_roles`（仅放行 `SUPER_ADMIN` 与 `GM_OPERATOR`，显式拒绝普通玩家与 `VIEWER`）并校验会话有效性与 `FairPlayBanStore.isBanned`；非 GM 100% 硬拒、落库 `p9_fairplay_evidence` 并累进风险分，达阈值自动封禁并断连。
   - **Stage 3（会话级令牌桶限流）**：默认单会话每 `10000ms` 最多 `1` 次，突发超限上报 `Signal(Kind.RATE, 35, ...)` 并按策略升级断连。
   - **Stage 4（控制字符校验与日志清洗）**：默认生产配置下 `jfzr.l002.memoryProfile.enabled=false`（Fail-Closed 硬拒）；显式开启诊断窗口后，先原位扫描字节数组拒绝控制字符（`0x00-0x1F`/`0x7F`），再经 `L002LogSanitizer` 剥离 ANSI ESC 并截断至 `<= 96` 字符（取证元数据 `<= 64` 字符）输出结构化诊断摘要。

## 3. 系统属性配置（默认 Fail-Closed）

| 系统属性 | 默认值 | 说明 |
| --- | --- | --- |
| `jfzr.l002.memoryProfile.enabled` | `false` | 是否允许授权 GM 记录清洗后的内存剖析诊断摘要（生产默认关闭） |
| `jfzr.l002.memoryProfile.maxBytes` | `2048` | `*MemoryProfile` 单包体硬上限（字节） |
| `jfzr.l002.memoryProfile.rateWindowMs` | `10000` | 单会话令牌桶补充窗口（毫秒） |
| `jfzr.l002.memoryProfile.enforceDisconnect` | `true` | FairPlay 达到 `QUARANTINE`/`AUTO_SUSPEND` 时是否自动封禁并断连 |

## 4. 构建与回归验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/l002-test \
  server-source/src/test/java/org/jfzr/expansion/L002MemoryProfileGuardTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l002-test:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L002MemoryProfileGuardTest
```
