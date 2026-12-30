# L018 0x90A7 任务授权村庄传送守卫挂载说明

## 目标挂载点

- 文件：`server-source/src/main/java/org/jfzr/feature/QuestWave4AuxiliaryService.java`
- 方法：`handleTeleportToVillage(P12WaveStateDao stateDao, int characterId, Packet business, Map<String, Object> overrides)`（紧接在 `SocialBody.require(active, "quest not active for village teleport");` 之后、`upsertProgressionState(...)` 之前）

## 一键挂载代码片段（2 行）

```java
import org.jfzr.expansion.l018.L018VillageTeleportGuard;
// 在 handleTeleportToVillage 的 runAtomic 事务内、upsertProgressionState 之前插入：
L018VillageTeleportGuard.shared().requireAllowed(conn, characterId, parsed[0], parsed[1], nowMillis);
```

## 联动说明

1. **任务授权目的地白名单**：守卫通过只读 `QuestRulesDao.find(conn, questId)` 提取该任务声明的合法村庄集合，未配置或不在白名单内直接抛出 `BusinessRejectionException`。
2. **过场锁定态互斥**：守卫默认联动 `L018CutsceneLockManager.shared()`（等价于 `L018CutsceneLockManager.isLocked(characterId, nowMs)`），处于过场锁定态期间拒绝村庄瞬移且不消耗传送额度。
3. **重放与冷却限流**：按 `(characterId, questId)` 默认限制单次任务生命周期内最多 1 次传送；若任务配置了 `TeleportMaxCount` / `TeleportCooldownMs`，按配置生效。
