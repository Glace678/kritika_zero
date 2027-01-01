# L046 跨模块安全审计发现（只读记录）

> 本文档记录在 `org/jfzr/net/` 独占边界修复预认证截止误断期间发现的跨模块协同建议。依据并发文件锁边界，`GatewayHandler.java` 未在本次变更中修改，仅保留只读证据与后续协同接线建议。

---

## 发现一：`GatewayHandler.completeAuthenticatedLogOn()` 异步写入账号后未显式通知 `ReadIdleHandler`

### 只读代码证据
- `server-source/src/main/java/org/jfzr/handler/GatewayHandler.java:L264-L284`（`submitAsyncLogOn`）
  - 网关登录将密码校验提交至 `authExecutor` 异步执行，入站 `onPacket()` 在认证完成前即返回，此时 `session.account()` 仍为空。
- `server-source/src/main/java/org/jfzr/handler/GatewayHandler.java:L359-L378`（`completeAuthenticatedLogOn`）
  - 认证成功回调在通道 EventLoop 上调用 `clientSession.account(canonicalAccount)` 与 `clientSession.accountId(accountId)`，随后直接回放登录响应批（或当 `loginbatch.replay.enabled=false` 时不回放），未显式调用 `ReadIdleHandler.markAuthenticated(clientSession.channel())`。

### 当前网络层兜底状态
- 本次已在 `org/jfzr/net/` 边界内完成三层防误断同步：
  1. `ReadIdleHandler` 在 `onPreAuthDeadline()` 触发强制断连前通过 `authProbe` 实时重检会话是否已持有非空账号（`Stage.WORLD_STATUS` 不绑定探针，保持 10s 硬截止与禁止续命契约）；
  2. `ConnectionHandler.handleHeartbeat()` 与 `channelRead()` 入口同步调用 `syncAuthenticationState()`；
  3. `ConnectionHandler` 升级为 `ChannelDuplexHandler` 并在 `write()` 热路径轻量化同步认证状态，且已将 `ReadIdleHandler.markAuthenticated(Channel)` 提升为 `public static`。

### 跨模块协同建议
- 后续由负责 `server-source/src/main/java/org/jfzr/handler/GatewayHandler.java` 的任务在 `completeAuthenticatedLogOn()` 写入 `clientSession.account(canonicalAccount)` 后，显式补充一行通知，使认证状态与网络层预认证定时器第一时间显式对齐（尤其覆盖 `loginbatch.replay.enabled=false` 且无立即出站写的静默模式）：

```java
clientSession.account(canonicalAccount);
clientSession.accountId(accountId);
org.jfzr.net.ReadIdleHandler.markAuthenticated(clientSession.channel());
```
