# L019 零阻塞全服广播总线最小接线清单

## 1. 组件清单（隔离扩展包）

- `server-source/src/main/java/org/jfzr/expansion/l019/ServerPushEventBroadcaster.java`
  - 独立无状态全服广播总线与单目标公告守卫；只读注入 `SessionManager`。
  - 双重过滤（`Stage.GAME`、`handshakeDone()`、非空 `account()`、`characterId() > 0`、`!isRevoked()`、`channel() != null && channel().isActive()`）。
  - 单次明文帧预编码（`FrameCodec.packetBuffer`）+ 每连接目标 EventLoop 独立克隆加密（`session.enc().encodeInPlace`）+ 零跨连接共享 `ByteBuf`。
  - 发送前与目标 EventLoop 侧双段 `channel.isWritable()` 非阻塞慢连接跳过，绝不在跳过时推进流密码状态。
- `server-source/src/main/java/org/jfzr/expansion/l019/BroadcastReceipt.java`
  - 单次全服广播同步扇出回执（Java 21 `record`）。
- `server-source/src/main/java/org/jfzr/expansion/l019/BroadcastMetricsSnapshot.java`
  - 基于 `LongAdder` 的无锁累计可观测指标快照（Java 21 `record`）。
- `server-source/src/test/java/org/jfzr/expansion/L019ServerPushEventBroadcasterTest.java`
  - 独立 `main` 入口定向回归测试（无 JUnit 依赖）。

---

## 2. 次日合入期最小 2 行接线

### 挂载点

`server-source/src/main/java/org/jfzr/Bootstrap.java:L322`（`installCoreServices(GameContext gameContext)` 内）

### 原代码（L322）

```java
org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(gameContext::sendPacket);
```

### 替换为以下 2 行

```java
var l019Broadcaster = new org.jfzr.expansion.l019.ServerPushEventBroadcaster(gameContext.sessions());
org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(l019Broadcaster::deliverNotice);
```

> 说明：`GmCommunityOperations.broadcastNotice` 在循环内自行累加 `delivered++`，挂载 `l019Broadcaster::deliverNotice` 后所有非 `Stage.GAME`、未握手、未登录、未选角、已撤销、空通道及不可写慢连接均会被安全拦截且零写包；真实落盘与跳过审计指标请从 `l019Broadcaster.metricsSnapshot()` 读取。

---

## 3. 可观测指标读取入口

若运维控制台或健康探针需要读取累计指标，可持有 `l019Broadcaster` 引用并调用：

```java
org.jfzr.expansion.l019.BroadcastMetricsSnapshot snap = l019Broadcaster.metricsSnapshot();
// 字段：attempted, enqueued, written, skippedIneligible, skippedOnLoopRecheck, droppedUnwritable, droppedRejected
```

---

## 4. 后续可选迁移：`ServerListenerRun.broadcast`

`server-source/src/main/java/org/jfzr/ServerListenerRun.java:L166-L175` 中的 `broadcast(Packet)` 当前逐会话调用 `context.sendPacket(session, packet)` 且缺少 `handshakeDone()` / `!isRevoked()` / `isWritable()` 预检。

后续解除文件锁后，可将 `ServerListenerRun.broadcast(Packet)` 迁移为单行委托：

```java
broadcaster.broadcastToAuthenticatedGame(packet);
```

从而同步消除 Buff/AI 调度广播路径上的 N 次 `Packet` 深拷贝与重写钩子空转。

---

## 5. 编译与回归验证命令

在 `server-source/` 目录下执行：

```bash
# 1. 全量编译与基线回归
JAVA_TOOL_OPTIONS=-Xmx2g python3 build.py
JAVA_TOOL_OPTIONS=-Xmx2g python3 test.py --skip-probes

# 2. 编译并运行 L019 定向回归测试
javac --release 21 -cp build/server.jar:../app/lib/* -d build/test-classes \
  src/test/java/org/jfzr/expansion/L019ServerPushEventBroadcasterTest.java
java -cp build/test-classes:build/server.jar:../app/lib/* \
  org.jfzr.expansion.L019ServerPushEventBroadcasterTest
```

---

## 6. 回滚方案

### 隔离阶段回滚（未接线前）

直接删除 L019 白名单新增文件即可零残留回退：

```bash
rm -rf server-source/src/main/java/org/jfzr/expansion/l019 \
       server-source/src/test/java/org/jfzr/expansion/L019ServerPushEventBroadcasterTest.java \
       docs/expansion_wiring/L019_wiring.md
```

### 接线后 1 行回滚

将 `server-source/src/main/java/org/jfzr/Bootstrap.java:L322` 恢复为：

```java
org.jfzr.admin.LiveGmOperator.setGlobalNoticeBroadcaster(gameContext::sendPacket);
```
