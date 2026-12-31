# L029 跨模块回归离线时钟审计发现（Cross-Module Findings）

- **审计基线提交**：`7762519c`（`Glace678/kritika_zero`）
- **文件边界声明**：本任务仅修改 `server-source/src/main/java/org/jfzr/feature/zenith/ReturneeWishlistService.java`、新增 `server-source/src/test/java/org/jfzr/zenith/L029ReturneeIdentityTest.java` 与本记录文档；严格未触碰 `Database.java`、`AccountDao.java`、`ReturneeExitObserver.java`、`LoginProtocolMigration.java`、`WriteTxn.java` 等边界外文件。

## 1. 跨模块离线时钟缺口核验

### 1.1 `AccountDao.touchLogin` 未在生产登录路径调用
- **证据位置**：`server-source/src/main/java/org/jfzr/data/dao/AccountDao.java:L87-L100`
- **核验事实**：
  - `AccountDao.touchLogin(long)` 执行 `UPDATE account SET last_login_at = datetime('now') WHERE id = ?`，但在 `server-source/src/main/java/` 下无任何生产调用点。
  - `LoginBusinessFrames.java:L143` 仅在查询账号登录面板资料时读取 `a.last_login_at`。
  - 此外，`last_login_at` 语义为“最近一次登录时间”，即使补齐写入也不能等价于“最后一次有效会话的连续离线起始时间”。

### 1.2 `ReturneeExitObserver` 仅作可选诊断观测表
- **证据位置**：`server-source/src/main/java/org/jfzr/game/ReturneeExitObserver.java:L1-L68`
- **核验事实**：
  - 仅在单机 `FRAMED` 模式且显式开启 `-Djfzr.p14.observeReturneeExit=true` 时才创建并写入 `p14_returnee_exit_observation(account_id, run_id, disconnected_at_ms)`。
  - 模块契约明确声明其仅用于观测，“不授权、不发奖”，“不能把跨运行记录当作连续离线证明”，且异步队列满或异常时会主动停用观测。

### 1.3 `ReturneePolicyAudit` 明确报告 `verified_offline_clock=false`
- **证据位置**：
  - `server-source/src/main/java/org/jfzr/data/ReturneePolicyAudit.java:L222-L225`
  - `server-source/docs/ZENITH_RETURNEE_EVIDENCE.md:L18-L31`
- **核验事实**：
  - `ReturneePolicyAudit.inspect` 明确输出 `verified_offline_clock=false` 与 `eligibility_or_rewards_changed=false`。
  - 原版《疾风之刃》`ReturneeInfo.xml` 仅包含 1 档回归规则：`ReturneePeriod=28` 天离线、`ReturneePreferentialDate=14` 天优惠窗口（并非 7 天，亦不存在由原表推导的双倍疲劳）。

## 2. L029 边界内已建立的服务端防线

在 `ReturneeWishlistService.java` 内已完成以下零信任账号级防线，待上游权威离线时钟落地后可直接接入：

1. **账号级窗口持久化表**：`p14_returnee_account_window(account_id INTEGER PRIMARY KEY, grade_id INTEGER NOT NULL, last_offline_at_ms INTEGER NOT NULL, activated_at_ms INTEGER NOT NULL, expires_at_ms INTEGER NOT NULL)`，并为 `p14_returnee_wishlist` 向后兼容地补充可选 `account_id` 绑定校验。
2. **权威资格评估与激活入口**：`activateReturneeWindow(conn, accountId, authoritativeOfflineAtMs, nowMs)` 严格按 `(nowMs - authoritativeOfflineAtMs) / 86_400_000L` 与原版 `ReturneeInfo.xml` 28 天/14 天规则判定，拒绝负时差、拒绝同一离线周期重复激活及窗口期内重置延长。
3. **账号窗口权威记账入口**：`recordStageClearForAccount(conn, accountId, characterId, nowMs)` 在同一写事务内读取 `p14_returnee_account_window` 判断 `nowMs >= activated_at_ms && nowMs < expires_at_ms` 决定 `+2` 或 `+1`，并强制 `nowMs >= updated_at_ms` 防止时间戳回滚。
4. **向后兼容与零 DDL 契约**：保留 `@Deprecated` 旧签名 `recordStageClear(conn, characterId, isReturnee, nowMs)` 并补齐 `nowMs >= updated_at_ms` 校验；所有只读查询（`readAccountWindow`、`isReturneeWindowActive`、`readStatus`、`listClaimReceipts`）继续保持零 DDL。

## 3. 后续跨模块接入建议（边界外）

后续独立任务在审批允许修改账号/会话生命周期文件后，应：
1. 在网关/游戏会话认证与正常断线/停机刷新路径持久化经过多会话并发与停机一致性校验的账号级权威离线时间戳；
2. 登录态完成校验后由服务端调用 `ReturneeWishlistService.activateReturneeWindow(conn, accountId, authoritativeOfflineAtMs, nowMs)` 激活窗口；
3. 副本通关结算链路统一迁移至 `ReturneeWishlistService.recordStageClearForAccount(conn, accountId, characterId, nowMs)`，逐步下线 `@Deprecated` 布尔参数入口。
