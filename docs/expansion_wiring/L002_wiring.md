# L002 DevEnvGuardRouter 接线说明

## 1. 模块范围

本模块严格收敛于独占扩展包 `org.jfzr.expansion.l002`，负责统一收口 `DevEnvSystem` 三条高危上行协议：

| C2S Opcode (Hex / Dec) | 协议名称 | 默认处置 |
| --- | --- | --- |
| `0x0C98` / `3224` | `ToServer::DevEnvSystem::Cheat` | 非 GM 零容忍硬拒 + `hard=true` FairPlay 取证与按策略封禁断连；GM 默认关闭 |
| `0x88D2` / `35026` | `ToServer::DevEnvSystem::CheatOptionList` | 非 GM 硬拒 + FairPlay 取证与按策略封禁断连；GM 仅在显式调试开关开启时返回只读 `0x39E5` |
| `0xB0DA` / `45274` | `ToServer::DevEnvSystem::CheatCommandList` | 非 GM 硬拒 + FairPlay 取证与按策略封禁断连；GM 仅在显式调试开关开启时返回只读 `0x82C5` |

## 2. 次日一键接线（2 行挂载）

### 方式 A：挂载到 `GameHandler.buildRoutes()`（推荐，1-2 行）

在 `server-source/src/main/java/org/jfzr/handler/GameHandler.java` 的 `buildRoutes()` 中新增：

```java
import org.jfzr.expansion.l002.DevEnvGuardRouter;
// 在 GameHandler.buildRoutes() 中 index.freeze(...) 之前追加 1 行：
DevEnvGuardRouter.register(index, h -> h.ctx);
```

### 方式 B：挂载到 `FeatureCommandRouter.bindFeatures(index)`（复用 `RequestGroup.Registrar` 风格）

在 `server-source/src/main/java/org/jfzr/handler/FeatureCommandRouter.java` 的 `bindFeatures(index)` 中新增：

```java
org.jfzr.expansion.l002.DevEnvGuardRouter.register((name, scope, request, codes) ->
    index.register(scope, name, Preparation.IMMEDIATE,
        (h, s, p) -> requireDispatch(h, s, request.handle(h.ctx, s, p), p), codes));
```

## 3. 运行时 JVM 开关

| JVM 属性 | 默认值 | 说明 |
| --- | --- | --- |
| `-Djfzr.l002.devEnvDebugEnabled` | `false` | 生产默认关闭；关闭时即便 `SUPER_ADMIN`/`GM_OPERATOR` 亦硬拒并记录脱敏审计日志。仅受控测试环境可设为 `true` 返回只读诊断回执（`0xB7C5`/`0x39E5`/`0x82C5`），绝不下发 `0x3BCE`。 |
| `-Djfzr.p9.fairplayEnforce` | `false` | 开启后且 `ServerTuning.factor(db, "enforce") >= 0.5` 时，非 GM 触碰立即写入封禁并触发 `session.revoke()` 与 `channel.close()`；关闭时仍写入 append-only `p9_fairplay_evidence` 证据链。 |
| `-Djfzr.l002.probeHard` | `true` | 控制 `0x88D2`/`0xB0DA` 是否上报 `hard=true`（`AUTO_SUSPEND`）；设为 `false` 时上报 `weight=90, hard=false`（`QUARANTINE`）。`0x0C98` 恒定 `hard=true`。 |

## 4. 构建与回归验证

```bash
# 1. 全仓编译
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py

# 2. 编译并运行 L002 确定性单测
mkdir -p /tmp/l002-test-classes
javac --release 21 -encoding UTF-8 \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  -d /tmp/l002-test-classes \
  server-source/src/test/java/org/jfzr/expansion/L002DevEnvCheatGuardTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l002-test-classes:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' ':')" \
  org.jfzr.expansion.L002DevEnvCheatGuardTest
```

## 5. 回滚方案

移除上述 2 行注册代码并重新运行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 即可完整回滚；本模块未改动任何数据库迁移或存量共享类。
