# L009 次日挂载清单：好友三查接管、社交推送装配与 0x3BF5 分片

## 1. 模块范围与前置开关

- 所属模块：`server-source/src/main/java/org/jfzr/expansion/l009/`
  - `L009FriendQueryHandler`：接管 `0xA6B6` (`42678`)、`0x1803` (`6147`)、`0x2427` (`9255`) 只读查询
  - `L009FriendQueryCodec`：原生数组 `ContainerPayload` 编码、Apple 微秒换算、`MyRankInfo` 与在线态字段补全
  - `L009SocialPushBootstrap`：装配 `P12SocialService` 推送器、在线态查询与上线通知钩子
  - `L009BlockListPartialPusher`：`0x3BF5` (`15349` `PartialListBlockRequestInfo`) 黑名单分片推送（默认 50 条/片）
- 运行期回滚开关：`-Djfzr.l009.enabled=true`（默认开启；置为 `false` 立即一键回退，零数据库 schema 变更）

## 2. 路由挂载（`GameHandler.buildRoutes()`）

> **冲突规避提示**：`UnifiedOpcodeDispatcher.Builder.bind()` 禁止同一作用域内重复注册同一 opcode（冲突会抛出 `IllegalStateException("duplicate owner ...")`）。当前 `P4FeatureRouter.register(...)` 通过 `P4ReadOnlyQueries.verifiedOpcodes()` 在 `Scope.SOLO`（覆盖 `SOLO` 与 `ENDGAME`）注册了三条空壳查询 `0xA6B6`、`0x2427`、`0x1803`。

次日串行挂载时二选一（推荐方案 A）：

- **方案 A（移除空壳键后直接注册，推荐）**：
  1. 从 `P4ReadOnlyQueries.SHAPES` 移除 `0xa6b6`、`0x2427`、`0x1803` 三条空壳键。
  2. 在 `GameHandler.buildRoutes()` 中先于 `FeatureCommandRouter.bindFeatures(index)` 挂载 `L009ExtensionRegistrar.registerRoutes(index)`（或直接注册 `L009FriendQueryHandler`）：

```java
// GameHandler.buildRoutes() — 挂载第 1 行：抢先接管 0xA6B6 / 0x1803 / 0x2427
index.register(
    Scope.ALL,
    "l009.friend.queries",
    Preparation.SESSION,
    (h, s, p) -> org.jfzr.expansion.l009.L009FriendQueryHandler.handle(h.ctx, s, p),
    org.jfzr.expansion.l009.L009FriendQueryHandler.supportedOpcodes());
```

- **方案 B（保留 `P4ReadOnlyQueries` 键位、入口抢先拦截）**：
  - 在 `P4ReadOnlyQueries.handle(context, session, packet)` 入口第一行优先委托 `if (L009FriendQueryHandler.handle(context, session, packet)) return true;`，实现当 `-Djfzr.l009.enabled=false` 时自动回退至原 `absentState`。

## 3. 启动与上线钩子挂载（`L009ExtensionRegistrar.bootstrapHooks(ctx)`）

1. **服务启动装配**（在 `GameHandler` 构造完成或 `GameContext.create` 后调用，第 2 行挂载）：

```java
// 启动期装配 P12SocialService 推送器与在线态查询，使 0x6F0E、0x11B4 与 SessionGatewayRouter:L367 下线通知生效
org.jfzr.expansion.l009.L009SocialPushBootstrap.install(ctx);
```

2. **角色上线回调**（在角色选择/进城完成、会话绑定 `characterId` 与 `account` 后调用）：

```java
// 触发 0x9E66 InitFriend、0x5538 BestFriendList、0x11B4 ChangeFriendInfo(OnLine=true)、0xFE6F UpdateBestFriendOnLine
org.jfzr.expansion.l009.L009SocialPushBootstrap.onCharacterOnline(
    new org.jfzr.data.dao.P12WaveStateDao(ctx.database()), session);
// 登录初始化按默认 50 条/片分片下发 0x3BF5 PartialListBlockRequestInfo
org.jfzr.expansion.l009.L009BlockListPartialPusher.pushAllForCharacter(
    new org.jfzr.data.dao.P12WaveStateDao(ctx.database()), session);
```

## 4. 回滚方案

- **不停机/配置回滚**：启动参数加 `-Djfzr.l009.enabled=false`，三查处理器、社交推送与 `0x3BF5` 分片推送立即旁路。
- **代码回滚**：撤回上述 2 行挂载并调用 `L009SocialPushBootstrap.uninstall()` 即可恢复 `NOOP_PUSHER` 与 `NOOP_PRESENCE`，无任何数据库迁移或数据残留。
