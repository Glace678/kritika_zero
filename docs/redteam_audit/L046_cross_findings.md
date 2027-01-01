# L046 跨模块安全审计发现（只读记录）

> 本文档记录在 `org/jfzr/net/aoi/` 独占文件锁边界审计期间发现的跨模块边界外观察。依据并发文件锁约束，本次变更严禁修改 `GameHandler.java`、`SessionManager.java`、`TownServiceRouter.java` 或任何共享核心类，以下内容仅保留只读代码证据与协同修复建议。

---

## 发现一：`GameHandler.java:737-742` 未检查 `onMovementUplink` 拒收结果即上报 `P12CombatReports.recordVerifiedPositionSync`

### 只读代码证据
- `server-source/src/main/java/org/jfzr/handler/GameHandler.java:L737-L743`
  ```java
  if (villagePositions != null) {
    villagePositions.onMovementUplink(session, packet);
  }
  if (opcode == org.jfzr.net.aoi.VillagePositionStream.OP_POSITION_SYNC && validDecode) {
    org.jfzr.feature.P12CombatReports.recordVerifiedPositionSync(session, pos, clientTs);
  }
  return true;
  ```

### 风险分析
1. **拒收/回滚移动包被误记为已验证位置同步**：当 `villagePositions.onMovementUplink(session, packet)` 因越界、超速瞬移、时间戳倒退或会话无法广播而拒绝该 `OP_POSITION_SYNC` 包并触发 `rollbackToLastAccepted(...)` 时，`GameHandler` 未检查其是否被权威运动校验接受，直接以客户端原始 `pos` 与 `clientTs` 调用 `P12CombatReports.recordVerifiedPositionSync(session, pos, clientTs)`。
2. **反作弊/战报遥测污染**：被 AOI 运动边界拒绝的非法坐标仍可能进入 `P12CombatReports` 的“已验证位置同步”记录，造成战报/审计侧与权威服务端位置状态不一致。

### 跨模块协同建议
- 后续在跨模块整合窗口中，为 `VillagePositionStream.onMovementUplink(...)` 增加可区分“已接受（含零邻居/节流放行）”与“已拒收”的返回值或状态回调，并在 `GameHandler.java:737-742` 仅在运动校验接受该位置时（或以权威 `session.scenePosition()`）调用 `P12CombatReports.recordVerifiedPositionSync(...)`。
