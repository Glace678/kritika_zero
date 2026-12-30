# L012 持久化待定抽卡状态机挂载与回退指引

## 1. 模块概述
- 独立包路径：`org.jfzr.expansion.l012`
  - `L012CardExpirationCodec`：统一 `account_login_redraw_card.expiration_time` 的 UTC ISO-8601 `TEXT` 读写、过期判定（兼容 `NULL` 旧数据）与 `Apple::DateTime` 微秒编码。
  - `L012CardDrawStateMachine`：在单次 `WriteTxn` / `SqliteWriteBatchEngine` 即时写事务内接管 `0x135B`（`MakeRandomCard`）、`0xB5E2`（`RedrawCard`）、`0x9077`（`DecisionCard`）与 `0x1CDC`（`DecisionAllCard`），零新增 DDL。
  - `L012CardProtocolRouter`：协议入口与回包编码器，支持 JVM 开关 `-Djfzr.l012.cardDraw=false` 瞬时关闭。

## 2. 次日集成挂载（2 行注册代码）
目标文件：`server-source/src/main/java/org/jfzr/handler/FeatureCommandRouter.java`

1. 在 import 区域新增：
```java
import org.jfzr.expansion.l012.L012CardProtocolRouter;
```
2. 在 `endgameRequest(GameHandler game, Session session, Packet packet)` 方法首部插入以下 2 行注册代码（位于 `Phase9GameplayRouter.handle(...)` 之前）：
```java
    if (L012CardProtocolRouter.tryHandle(game.ctx, session, packet, game.endgameLane)) {
      return;
    }
```

挂载后完整方法形态参考：
```java
  static void endgameRequest(GameHandler game, Session session, Packet packet) throws Exception {
    if (L012CardProtocolRouter.tryHandle(game.ctx, session, packet, game.endgameLane)) {
      return;
    }
    requireDispatch(game, session, Phase9GameplayRouter.handle(game.ctx, session, packet, game.endgameLane), packet);
  }
```

## 3. 瞬时回退（2 行解除挂载步骤）
若线上需要回退至存量 `Phase9WireCardCollection` 路径：

- **热回退（无需重编译）**：启动参数追加 `-Djfzr.l012.cardDraw=false`，`L012CardProtocolRouter.tryHandle(...)` 立即返回 `false`，流量无损穿透回 `Phase9GameplayRouter`。
- **代码回退（2 行）**：
  1. 删除 `FeatureCommandRouter.endgameRequest(...)` 中的 2 行 `if (L012CardProtocolRouter.tryHandle(...)) { return; }`。
  2. 删除 `FeatureCommandRouter.java` 顶部的 `import org.jfzr.expansion.l012.L012CardProtocolRouter;`。

回退后数据兼容性说明：`account_login_redraw_card.expiration_time` 写入的标准 UTC ISO-8601 文本（如 `2026-12-31T07:00:00`）与存量登录视图 `LobbyAccountViews.redrawCards()`（`FeaturePackets.parseExpire`）原生兼容，无需数据迁移。
