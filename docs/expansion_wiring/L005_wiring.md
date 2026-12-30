# L005 公会远征查询与 0xAA6D 结算推送挂载指南

## 1. 模块范围与协议映射

独占包：`org.jfzr.expansion.l005`（零侵入存量源码）。

| 方向 | C2S Opcode | S2C Opcode（实机结构表） | 协议表别名（`opcodes.csv`） | 消息名 | 负责类 |
| :--- | :--- | :--- | :--- | :--- | :--- |
| 查询 | `0x7C2A` | `0xC2CC` (49868) | `0xFD95` | `GuildExpeditionClearInfoResult` | `L005ExpeditionQueryHandler` |
| 查询 | `0xD84B` | `0xC6F4` (50932) | `0x3987` | `GuildExpeditionTopRankList` | `L005ExpeditionQueryHandler` |
| 推送 | — | `0xAA6D` (43629) | `0xD24F` | `GuildExpedtionClearPointResult` | `L005ExpeditionClearPush` |

> 说明：`0xC2CC` / `0xC6F4` 对齐 `native_structured_schema.xml:L60,L108`，`0xAA6D` 对齐 `p12_s2c_catalog.tsv:L376`；`0xFD95` / `0x3987` / `0xD24F` 为 `opcodes.csv` 的 `hash16(md5(fullname))` 静态别名。

## 2. 次日一键挂载（2 行注册代码）

### 2.1 在 `P4ReadOnlyQueries.handle(...)` 优先委派（推荐）

在 `server-source/src/main/java/org/jfzr/feature/P4ReadOnlyQueries.java` 的 `handle(GameContext context, Session session, Packet packet)` 入口（`WearSync.selected(context, session)` 校验之后、`Packet response = response(...)` 之前）插入以下 **2 行代码**：

```java
if (org.jfzr.expansion.l005.L005ExpeditionRouter.tryHandle(context, session, packet)) {
  return true;
}
```

挂载后行为：
- `0x7C2A` 与 `0xD84B` 不再落入 `NativeStructuredCodec.absentState(...)` 静态空回包，而是由 `L005ExpeditionQueryHandler` 只读查询 `guild_expedition_run` 与 `guild_expedition_contrib` 真实已结算数据。
- `P4FeatureRouter.guarded(...)` 继续统一捕获非法 `guildScope`（如 `guildScope=2`）或非法 3 字节包尾抛出的 `IllegalArgumentException`，保持原有拒绝语义不变。
- 其他所有 `P4ReadOnlyQueries` 只读查询（如 `0xA135`、`0x2F1A`、WorldBoss 查询等）完全不受影响。

### 2.2 可选：`GameHandler` / 副本结算点挂载 0xAA6D 推送

若需要在单人/小公会通关远征后立即推送 S2C `0xAA6D`，在受信任的远征结算调用点追加：

```java
org.jfzr.expansion.l005.L005ExpeditionClearPush.settleSoloOrSmallGuildAndPush(
    context, session, stageHash, bossMaxHp, damageDealt, diamondPool);
```

或对已通过 `GuildHandler.settleExpedition(...)` 结算完成的 `runId`，仅以只读方式构造并下发推送：

```java
var push = org.jfzr.expansion.l005.L005ExpeditionClearPush.buildPushForSettledRun(
    context.database(), session.characterId(), runId);
if (push.ok()) {
  context.sendPacket(session, push.pushPacket());
}
```

## 3. 回滚拆除步骤

1. 删除 `server-source/src/main/java/org/jfzr/feature/P4ReadOnlyQueries.java` 中上述 2 行 `L005ExpeditionRouter.tryHandle(...)` 委派代码（以及若已挂载的 `L005ExpeditionClearPush` 结算调用）。
2. 重新执行构建与回归验证：
   ```bash
   JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
   ```
3. `0x7C2A` 与 `0xD84B` 即刻无损回退至 `P4ReadOnlyQueries` 原有的 `absentState` 静态行为；`org.jfzr.expansion.l005` 包不写入任何新表结构，无需数据库回滚迁移。
