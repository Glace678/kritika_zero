# L050 跨边界审计记录（Cross-Boundary Findings）

## 1. `LauncherApi.java:233` 的 `/api/shutdown` 直调 `System.exit(0)`

- **位置**：`server-source/src/main/java/org/jfzr/launcher/LauncherApi.java:223-235`（关键调用位于第 233 行）
- **现状代码摘要**：
  ```java
  case "/api/shutdown":
    reply(httpExchange, 200, "message", "服务端正在关闭");
    Thread.ofPlatform()
        .start(
            () -> {
              try {
                Thread.sleep(250L);
              } catch (InterruptedException interruptedException) {
              }

              System.exit(0);
            });
    return;
  ```
- **风险说明**：
  1. `/api/shutdown` 绕过 `ServerListenerRun` 的 `shutdownSignal` / `LocalControl` 协调退出通道，直接发起 `System.exit(0)`，强依赖 JVM `server-shutdown` 钩子兜底，且会绕开宿主进程内任何有序收尾或生命周期编排。
  2. 第 230-231 行存在空吞 `InterruptedException` 且未恢复线程中断标志的问题。
- **未在本任务修改的原因**：
  - 按 L050 独占修改边界，本任务仅修改 `ServerListenerRun.java` 与 `Bootstrap.java`，不越界修改 `LauncherApi.java`。
- **后续整改建议**：
  - 为 `LauncherApi` 注入停机回调（如 `ServerListenerRun` 传入 `shutdownSignal::countDown`），令 `/api/shutdown` 复用与 `LocalControl` 一致的四阶段优雅停机链路，移除 `System.exit(0)` 直调并正确处理 `InterruptedException`。
