# L010 扩展模块次日一键挂载清单（0x4719 路由与同号方向隔离）

## 1. 背景与根因摘要

- `server-source/src/main/resources/opcodes.csv:L474-L475` 证实 `0x4719` 同时对应：
  - **S2C**: `Apple::Protocol::FromServer::ActorSystem::DpsStageInfosChange`（`p12_s2c_catalog.tsv:L72`，线格式 `StageId|wstring;DpsPoint|u64`，当前源码 0 处发送）
  - **C2S**: `Apple::Protocol::ToServer::DailyTodoSystem::RequestResetDailyTodo`（空载荷）
- 全表不存在 `0x27E2`。存量 `P4FeatureRouter.java:L37-L38` 与 `DailyMissionSync.java:L209,L229` 误绑幽灵号 `0x27E2`，导致真实客户端发送的 C2S `0x4719` 落入 `unregistered` 通道被丢弃。
- 本次变更在独占包 `org.jfzr.expansion.l010` 下实现完整 `0x4719` 上行闭环，零修改任何存量共享文件。

## 2. 次日一键挂载步骤

### 2.1 在 `P4FeatureRouter.register` 末尾挂载 L010 路由器

在 `server-source/src/main/java/org/jfzr/feature/P4FeatureRouter.java` 中导入 `org.jfzr.expansion.l010.L010ExpansionRouter`，并在 `register(RequestGroup.Registrar target)` 方法末尾追加 **1 行注册代码**：

```java
target.bind("progression.daily.l010", Scope.SOLO, guarded(L010ExpansionRouter::tryHandle), L010ExpansionRouter.p4Opcodes());
```

### 2.2 替换幽灵号 `0x27E2` 的核对要点

1. **`server-source/src/main/java/org/jfzr/feature/P4FeatureRouter.java:L37-L38`**
   - 将 `progression.daily` 的绑定列表从 `0xff4c, 0xd3da, 0x1537, 0x27e2` 精简为 `0xff4c, 0xd3da, 0x1537`，避免继续暴露不存在的幽灵号 `0x27e2`。
   - 保持既有 `0xFF4C`（接受一次性任务）、`0xD3DA`（领取任务/日宝箱）、`0x1537`（领取周奖励）行为完全不变。
2. **`server-source/src/main/java/org/jfzr/feature/DailyMissionSync.java:L209,L229-L233`**
   - 同步移除 `tryHandle` 中的 `0x27e2` 判定与分支（以及不再被引用的私有 `handleResetDailyTodo`），由 `L010ExpansionRouter` + `L010DailyTodoResetHandler` 独占承接 `0x4719`。
3. **`server-source/src/test/java/org/jfzr/handler/ZenithDispatchRegression.java:L34`**
   - 将冻结的 `SOLO` 集合中的 `0x27e2` 替换为 `0x4719`，确保 65536 全空间分派断言与真实路由表一致。
4. **C2S / S2C 同号方向隔离核对**
   - 确认 `0x4719` **仅**出现在 C2S 上行路由器 `L010ExpansionRouter` 中。
   - 确认 `server-source/src/main/resources/native_scalar_schema.tsv` 与任何 S2C 解码器中均未错误注册 `0x4719`，保证未来若启用 S2C `ActorSystem::DpsStageInfosChange (0x4719)` 出站推送时与 C2S 上行通道零串台。

## 3. 挂载后验证清单

挂载完成后按顺序执行以下构建与回归命令：

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
```

编译并运行核心分派与日常任务回归（确保 classpath 包含 `server-source/build/classes` 及 `app/lib/*`）：

- `org.jfzr.handler.ZenithDispatchRegression`
- `org.jfzr.expansion.L010DailyTodoResetTest`
- `org.jfzr.feature.DailyWeeklyMissionRewardsRegression`
- `org.jfzr.feature.DailyTimerResetPushRegression`

## 4. 回滚方案

- 若挂载后需要立即回滚，仅需删除 `P4FeatureRouter.register` 中新增的 1 行 `progression.daily.l010` 绑定（并恢复 `0x27e2` 或移除独占目录 `server-source/src/main/java/org/jfzr/expansion/l010/`）。
- 本扩展模块不引入任何新数据库表或结构变更，回滚零数据副作用。
