# L014 工单与玩家举报安全网关挂载说明

## 1. 背景与目标

`org.jfzr.expansion.l014` 提供了账号 + 角色双维度防洪与严格白名单输入净化服务：

- `L014InputSanitizer`：拒绝 `\0`、Unicode 双向控制符（`U+202A`–`U+202E`、`U+2066`–`U+2069`、`U+200E`、`U+200F`、`U+061C`）及非换行 ISO 控制字符；禁止 `title`/`targetName` 出现 `\r`/`\n` 并限制长度（`title<=128`、`targetName<=64`）；对 `content`/`reason` 归一化 `\r\n` 为 `\n`、限制连续换行、限制长度（`content<=2000`、`reason<=512`）并执行纯文本 HTML 实体转义，杜绝日志伪造与存储型 XSS。
- `L014PetitionGuardService`：在 `WriteTxn.withFiveSecondWait(conn)` 原子事务中只读关联 `game_character(id -> account_id)`，通过持久化限流表防止同账号换角、并发竞争及删角重建绕过。

## 2. 幂等表结构与索引（`L014PetitionGuardService.ensureSchema`）

- `p9_petition_status(ticket_id PRIMARY KEY, status, resolution, updated_at)`
- `idx_p9_tickets_owner_created ON p9_tickets(owner, created)`
- `l014_petition_account_quota(account_id PRIMARY KEY, last_submit_at, daily_window_start, daily_count, open_count)`
- `l014_report_rate_guard(account_id PRIMARY KEY, last_report_at, daily_window_start, daily_count)`
- `idx_e2_user_reports_reporter_created ON e2_user_reports(reporter_id, created_at)`

## 3. 次日挂载代码（2 行委托）

当前变更严禁触碰 `Phase9WireTown.java` 与 `PlayerSubmissionStore.java`。次日切流窗口时，仅需将 `Phase9WireTown.petition` 的 `0xC50F` 分支替换为以下 2 行委托（`Phase9Expansion` 已在外层持有 `WriteTxn`）：

```java
org.jfzr.expansion.l014.L014PetitionGuardService.submitPetitionInTxn(
    connection, ctx.owner, request.text(0), request.text(1), request.i(2), ctx.now);
return 1;
```

玩家举报切流时，可将 `PlayerSubmissionStore.report` 委托至 `L014PetitionGuardService.submitReport(db, reporter, target, category, reason, now)`。

## 4. 限流与配额规格

| 维度 | 工单 (`submitPetition`) | 玩家举报 (`submitReport`) |
| --- | --- | --- |
| 账号冷却 | 60 秒 | 30 秒 |
| 未结工单上限 | 单账号 `<= 20` 条 | 不适用（`UNIQUE(reporter_id, target_name, category)` 去重） |
| 24 小时配额 | 单账号 `<= 50` 条 | 单账号 `<= 30` 条 |
| 分类范围 | `[0, 100]` | `[1, 8]` |
| 字段上限 | `title <= 128`, `content <= 2000` | `targetName <= 64`, `reason <= 512` |

## 5. 本地验证入口

```bash
cd server-source
JAVA_TOOL_OPTIONS=-Xmx2g python3 build.py
javac --release 21 -encoding UTF-8 \
  -cp "build/server.jar:../app/lib/*" \
  -d build/test-classes \
  src/test/java/org/jfzr/expansion/L014PetitionFloodAndInjectionTest.java
java -Xmx256m -cp "build/test-classes:build/server.jar:../app/lib/*" \
  org.jfzr.expansion.L014PetitionFloodAndInjectionTest
```
