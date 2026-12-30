# L015 显隐上行限流拦截器与单快照幂等提交管线 — 次日挂载清单

## 1. 模块清单（零冲突新增文件）

- `server-source/src/main/java/org/jfzr/expansion/l015/L015VisibilityRateLimiter.java`：每会话/角色隔离的线程安全令牌桶限流器（默认容量 5、稳态 2 次/秒、最大 4096 桶有界驱逐）。
- `server-source/src/main/java/org/jfzr/expansion/l015/L015StrictVisibilityValidator.java`：`0x78A0` 严格上行校验器（验签后拒绝同包重复 `selector`、越界索引及非法布尔值）。
- `server-source/src/main/java/org/jfzr/expansion/l015/L015AppearanceBroadcastCoordinator.java`：显隐实质变更落盘后的可选 AOI 外观广播回调接口。
- `server-source/src/main/java/org/jfzr/expansion/l015/L015VisibilityCommitPipeline.java`：`0x78A0` 与 `0x3F91` 统一限流、脏位差分幂等抑制与单次 `RoleBusinessFrames.snapshot` 发布管线。
- `server-source/src/test/java/org/jfzr/expansion/L015VisibilityGuardTest.java`：可控时钟限流、重复键拒收、单快照与帧序列等价性回归测试。

## 2. 次日 2 行委托接入点

建议在 `GameContext` 或共享扩展持有者中维护一个单例 `L015VisibilityCommitPipeline` 实例（可按需注入城镇 AOI 广播器作为 `L015AppearanceBroadcastCoordinator`），并在以下两处入口委托：

### 2.1 `0x78A0` 装备显隐（`server-source/src/main/java/org/jfzr/feature/P4FeatureRouter.java`）

在 `P4FeatureRouter.visibility(GameContext context, Session session, Packet packet)` 中替换为：

```java
private static boolean visibility(GameContext context, Session session, Packet packet) {
  return VISIBILITY_PIPELINE.handleEquipmentVisibility(context, session, packet);
}
```

### 2.2 `0x3F91` 时装显隐（`server-source/src/main/java/org/jfzr/feature/FeatureHandler.java`）

在 `FeatureHandler.acceptWardrobeVisibility(Session clientSession, Packet packet)` 中替换为：

```java
private void acceptWardrobeVisibility(Session clientSession, Packet packet) {
  visibilityPipeline.handleAvatarVisibility(ctx, clientSession, packet);
}
```

### 2.3 会话断线清理（可选推荐）

在会话断线/通道关闭清理回调（如 `SessionManager.remove` 或 `GameHandler.channelInactive`）中追加 1 行：

```java
visibilityPipeline.onSessionDisconnect(session);
```

即使未接入断线清理，`L015VisibilityRateLimiter` 仍具备 `maxEntries=4096` 的最久未访问驱逐兜底，避免长运行内存增长。

## 3. 一键回退说明

若上线后需要立即回退至原版直写逻辑，只需撤销上述两处委托调用并恢复原实现即可，无需删除 `org.jfzr.expansion.l015` 包或做数据库迁移（本模块完全复用既有 `p4_hidden_equipment` 与 `p4_avatar_visibility` 表结构，无 Schema 变更）：

1. 恢复 `P4FeatureRouter.visibility` 调用 `WearPreferences.setHidden` + `RoleBusinessFrames` + `WearSync.publish`。
2. 恢复 `FeatureHandler.acceptWardrobeVisibility` 调用 `Phase3Gear.visibility` + `WearSync.publish`。
3. 重新执行 `JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py` 打包重启。

## 4. 协议与行为不变量

- `0x78A0` 合法变更下发帧序保持不变：`15724` → `56648` → `48117` → `16326` → `8730`（单次 `RoleBusinessFrames.snapshot` 聚合）。
- `0x3F91` 合法变更下发帧序保持不变：`56648` → `48117` → `16326` → `8730`。
- 非法包（CRC 错误、重复 `selector`、越界槽位/布尔值）与超限包均静默丢弃并计入指标，不踢断正常连接，不开启 SQLite 写事务。
