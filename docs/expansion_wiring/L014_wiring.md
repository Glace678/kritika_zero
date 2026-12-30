# L014 GM 工单/举报审理与玩家回执接线说明

## 1. 模块边界与零冲突锁

- 所有代码严格隔离于 `org.jfzr.expansion.l014`：
  - `L014InputSanitizer.java`：文本控制字符净化、结单备注校验（禁控制字符、最大 500 字符）、CSV 防公式注入（前置 `'` 逃逸 `= + - @`）与 JSON 转义导出。
  - `L014GmPetitionService.java`：只读分页筛选（`listPetitions` / `listReports`）与原子审理结单（`resolvePetition`）。
  - `L014PetitionReceiptNotifier.java`：角色登录/城镇刷新时拉取未投递回执，事务内标记 `delivered_at` 并以纯文本 S2C 系统公告帧（`S2C_ANNONCE_WORLD_NOTICE`）下发。
- **零修改禁区**：未修改 `AdminControlPlane.java`、`ConsoleData.java`、`LiveGmOperator.java`、`GmCommunityOperations.java`、`AdminDbConsole.java`、`AchievementAndPetitionService.java`、`MailService.java` 及 `MailEscrow.java`。

## 2. 数据库表结构（自动幂等建表，仅在写路径触发）

- `l014_gm_petition_audit`：记录每次 GM 审理操作的 `audit_id`、`ticket_id`、`gm_account_id`、`previous_status`、`new_status`、`resolution_note`、`resolved_at`。
- `l014_petition_receipt`：记录玩家待投递回执 `(ticket_id PRIMARY KEY, character_id, gm_note, resolved_at, delivered_at)`，配套索引 `idx_l014_receipt_char_pending(character_id, delivered_at)`。
- 历史存量兼容：`listPetitions` 与 `resolvePetition` 均对 `p9_tickets` 使用 `LEFT JOIN p9_petition_status`，缺失状态行的存量工单默认视为 `OPEN`。

## 3. 次日挂载到 `AdminControlPlane` 的 2 行路由注册

在解除零冲突锁后，可在 `AdminControlPlane.dispatch(HttpExchange)`（认证通过之后）补充以下 2 行路由转发：

```java
if (!post && path.equals("/api/l014/petitions")) { reply(httpExchange, 200, L014GmPetitionService.listPetitions(db, q.get("status"), parseOptLong(q.get("ownerId")), parseOptLong(q.get("accountId")), parseInt(q.get("limit"), 50), parseInt(q.get("offset"), 0))); return; }
if (post && path.equals("/api/l014/petitions/resolve")) { reply(httpExchange, 200, L014GmPetitionService.resolvePetition(db, user.accountId(), parseLong(body.get("ticketId")), body.get("newStatus"), body.get("resolutionNote"))); return; }
```

> 若需同时暴露举报列表，可按同样模式挂载 `GET /api/l014/reports -> L014GmPetitionService.listReports(...)`。

## 4. 玩家登录/城镇刷新回执挂载点

在角色进入城镇或刷新城镇快照时调用（不触碰 `MailService.java`）：

```java
L014PetitionReceiptNotifier.deliverPendingReceipts(
    db, characterId, frame -> gameContext.sendPacket(session, frame));
```

## 5. 本地验证命令

```bash
JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py
javac --release 21 -encoding UTF-8 -sourcepath server-source/src/test/java \
  -cp "server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  -d /tmp/l014_tc server-source/src/test/java/org/jfzr/expansion/L014GmPetitionWorkbenchTest.java
LC_ALL=C.UTF-8 java -Xmx512m \
  -cp "/tmp/l014_tc:server-source/build/server.jar:$(echo app/lib/*.jar | tr ' ' :)" \
  org.jfzr.expansion.L014GmPetitionWorkbenchTest
```
