// 【模块职责】维护并核验角色探索词缀解锁态，阻断未解锁探索效果的越权激活。
// 【上游入口与下游输出】可从 ExplorationEffectCatalogService 只读同步解锁记录，供 L024ExplorationBuffGate_PR1064 鉴权调用。
// 【线程模型与不变量】内部采用并发哈希表与并发集合；对无效角色或未知条目默认失败关闭（返回 false）。
// 【修改后的验证入口】执行 python3 server-source/build.py 并运行 org.jfzr.expansion.L024ExplorationBuffGuardTest。

package org.jfzr.expansion.l024;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.feature.zenith.ExplorationEffectCatalogService;

/** Thread-safe fail-closed unlock guard for L024 exploration effects. */
public final class L024ExplorationEffectGuard_PR1064 {
  private final ConcurrentHashMap<Long, Set<String>> unlockedByCharacter =
      new ConcurrentHashMap<>();

  public L024ExplorationEffectGuard_PR1064() {}

  public boolean isUnlocked(long characterId, String entryKey) {
    if (characterId <= 0L || entryKey == null || entryKey.isBlank()) {
      return false;
    }
    Set<String> entries = unlockedByCharacter.get(characterId);
    return entries != null && entries.contains(entryKey.strip());
  }

  public void grantUnlock(long characterId, String entryKey) {
    if (characterId <= 0L || entryKey == null || entryKey.isBlank()) {
      throw new IllegalArgumentException("characterId must be > 0 and entryKey non-blank");
    }
    unlockedByCharacter
        .computeIfAbsent(characterId, ignored -> ConcurrentHashMap.newKeySet())
        .add(entryKey.strip());
  }

  public void revokeUnlock(long characterId, String entryKey) {
    if (characterId <= 0L || entryKey == null || entryKey.isBlank()) {
      return;
    }
    Set<String> entries = unlockedByCharacter.get(characterId);
    if (entries != null) {
      entries.remove(entryKey.strip());
    }
  }

  public void clearCharacter(long characterId) {
    if (characterId > 0L) {
      unlockedByCharacter.remove(characterId);
    }
  }

  public int syncFromCatalog(
      Connection conn, long characterId, ExplorationEffectCatalogService catalog)
      throws SQLException {
    if (conn == null || catalog == null || characterId <= 0L) {
      throw new IllegalArgumentException("conn, catalog, and positive characterId required");
    }
    List<ExplorationEffectCatalogService.UnlockProgress> progressList =
        catalog.loadUnlockProgress(conn, characterId);
    Set<String> refreshed = ConcurrentHashMap.newKeySet();
    for (ExplorationEffectCatalogService.UnlockProgress entry : progressList) {
      if (entry.unlocked() && entry.entryKey() != null && !entry.entryKey().isBlank()) {
        refreshed.add(entry.entryKey().strip());
      }
    }
    if (refreshed.isEmpty()) {
      unlockedByCharacter.remove(characterId);
      return 0;
    }
    unlockedByCharacter.put(characterId, refreshed);
    return refreshed.size();
  }
}
