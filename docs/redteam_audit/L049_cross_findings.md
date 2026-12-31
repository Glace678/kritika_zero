# L049 跨边界红队审计记录（只读发现）

## 1. 审计范围与边界约束

- **本轮写入边界（L049 零冲突写入锁）**：仅允许修改 `server-source/src/main/java/org/jfzr/runtime/p18/ArenaPacketPool.java`、`server-source/src/main/java/org/jfzr/runtime/p18/RuntimeTelemetry.java`，并新增 `server-source/src/test/java/org/jfzr/zenith/L049P18ArenaPoolSafetyTest.java` 与本审计记录文件。
- **边界外只读对象**：`server-source/src/main/java/org/jfzr/feature/dojo/DojoReplayCapture.java`（严禁在本轮越界修改）。

## 2. 跨边界缺陷：DojoReplayCapture.abort() 清空队列时未归还已借出槽位

### 2.1 位置
- 文件：`server-source/src/main/java/org/jfzr/feature/dojo/DojoReplayCapture.java`
- 行号：`L130-L142`（关联生产/消费路径：`observe()` `L67-L93`、`drain()` `L43-L65`）

### 2.2 根因分析
1. 在 `observe(SparringRoom room)`（`L71-L92`）中，所有者线程调用 `framesPool.tryBorrow()` 借出 `int[][]` 帧缓冲，写入采样数据后通过 `queue.offer(a)` 放入有界阻塞队列 `queue`（容量 512），等待后台虚拟线程 `worker` 在 `drain(sink)` 中取出并在 `finally { framesPool.release(q); }` 中归还。
2. 当录制超时（`finish()` `L115-L117`）或调用线程被中断（`finish()` `L123-L125`）时，会进入 `abort()`（`L130-L142`）：
   ```java
   void abort() {
     cancel = true;
     queue.clear();
     queue.offer(END);
     ...
   }
   ```
3. `queue.clear()` 会直接丢弃队列中尚未被 `worker` 消费的 `int[][]` 引用，**没有对这些已借出的缓冲调用 `framesPool.release(...)`**。
4. 即使 `worker` 正在处理的那一帧会通过 `drain()` 的 `finally` 块归还，队列中其余所有排队帧均永久处于 `borrowed` 状态，导致：
   - 该 `ArenaPacketPool` 实例中的对应槽位被永久泄漏（无法再次借出）；
   - `RuntimeTelemetry.snapshot()` 中的全局 `pool_active_borrowed` 长期偏高，并在超过租借阈值后持续触发 `pool_lease_timeouts` 告警。

### 2.3 复现路径
1. 启动道场录制并连续调用 `observe(room)` 写入若干帧（例如 `N` 帧），同时使 `worker` 端压缩 I/O 阻塞或变慢，令 `queue` 中积压 `K > 0` 帧。
2. 触发 `finish()` 超时或中断，使其调用 `abort()`。
3. 观察 `framesPool` 槽位状态与 `RuntimeTelemetry.snapshot()`：
   - `queue.clear()` 清空队列后，积压的 `K` 个 `int[][]` 未执行 `framesPool.release(...)`；
   - `framesPool.activeLeases()` 与 `pool_active_borrowed` 残留 `K`，随后调用 `framesPool.scanExpiredLeases(...)` 会将这 `K` 个槽位记为租借超时泄漏。

### 2.4 影响评估
- **资源泄漏**：单次异常中止最多泄漏 512 个槽位（该实例全部缓冲）。
- **监控污染**：由于 `ArenaPacketPool.activeBorrowed()` 与 `leaseTimeouts()` 为进程级遥测指标，未归还的泄漏槽位会持续抬高 `pool_active_borrowed`，干扰线上池健康度判断。
- **数据安全**：本轮已在 `ArenaPacketPool` 层引入归还清零与代次戳租约，避免了释放后复用污染，但调用方遗忘归还导致的租借泄漏仍需在调用方修复。

### 2.5 建议修复补丁（供 Dojo 模块所有者后续单独合入）
将 `DojoReplayCapture.abort()` 中的 `queue.clear()` 替换为显式排空并归还所有非哨兵帧缓冲（并在 `worker.join(...)` 结束后二次排空，防止竞态残留）：

```java
  void abort() {
    cancel = true;
    drainAndReleasePending();
    queue.offer(END);
    if (worker.isAlive()) {
      worker.interrupt();
      try {
        worker.join(2_000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    drainAndReleasePending();
  }

  private void drainAndReleasePending() {
    int[][] pending;
    while ((pending = queue.poll()) != null) {
      if (pending != END) {
        framesPool.release(pending);
      }
    }
  }
```

> 注：若后续 `DojoReplayCapture` 升级为 `tryBorrowToken()` / `releaseToken(long)`，也可在队列或环形槽中传递原始 `long` 令牌以进一步消除 ABA 延迟双重释放风险。
