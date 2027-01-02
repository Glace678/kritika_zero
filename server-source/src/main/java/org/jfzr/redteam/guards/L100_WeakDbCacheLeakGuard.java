// 【模块职责】提供零冲突防御胶囊，为 FairPlayReportBridge.CHARACTER_ECONOMY_STATES 与 P12CombatStageService.VILLAGE_DPS_PEAK_BY_DB 增加有界淘汰、空闲 TTL 回收与断线内存级清理。
// 【上游入口与下游输出】供解冻后的断线清理链、写入热点兜底及浸泡压测调用；下游通过零侵入反射读写两张 WeakHashMap<Database, ConcurrentHashMap<...>> 内层表，绝不修改 SQLite 持久化记录。
// 【线程模型与不变量】仅在获取内层 ConcurrentHashMap 引用时短暂持有外层锁，严禁持外层锁遍历、排序或嵌套获取 CharacterEconomyState 锁；断线清理严格幂等且只清内存缓存。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更后运行 JAVA_TOOL_OPTIONS=-Xmx2g python3 server-source/build.py、本类 main 自测与 org.jfzr.loadlab.L100_WeakDbCacheLeakSoakTest。

package org.jfzr.redteam.guards;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.fairplay.EconomyAndProtocolValidator;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.feature.StageLobbyStateStore;
import org.jfzr.session.Session;

/**
 * 零冲突防御胶囊：解决单实例 {@link Database} 强引用下
 * {@code FairPlayReportBridge.CHARACTER_ECONOMY_STATES} 与
 * {@code P12CombatStageService.VILLAGE_DPS_PEAK_BY_DB} 内层角色表无界增长与断线不清理问题。
 */
public final class L100_WeakDbCacheLeakGuard {
  public static final int DEFAULT_MAX_ECONOMY_ENTRIES = 16_384;
  public static final long DEFAULT_ECONOMY_IDLE_TTL_MS = 30L * 60L * 1000L;
  public static final int DEFAULT_MAX_VILLAGE_DPS_ENTRIES = 4_096;

  private static final Object CHAR_ECONOMY_LOCK =
      readStaticObject(resolveDeclaredField(FairPlayReportBridge.class, "CHAR_ECONOMY_LOCK"));
  private static final Map<Database, ConcurrentHashMap<Long, Object>> CHARACTER_ECONOMY_STATES =
      readStaticMap(
          resolveDeclaredField(FairPlayReportBridge.class, "CHARACTER_ECONOMY_STATES"));
  private static final Field FIELD_LAST_SERVER_MS =
      resolveDeclaredField(
          resolveClass(FairPlayReportBridge.class.getName() + "$CharacterEconomyState"),
          "lastServerMs");
  private static final Map<Database, ConcurrentHashMap<Integer, Long>> VILLAGE_DPS_PEAK_BY_DB =
      readStaticMap(
          resolveDeclaredField(P12CombatStageService.class, "VILLAGE_DPS_PEAK_BY_DB"));

  public record PurgeReport(boolean economyRemoved, boolean villageDpsRemoved) {
    public static final PurgeReport EMPTY = new PurgeReport(false, false);

    public int removedCount() {
      int count = 0;
      if (economyRemoved) {
        count++;
      }
      if (villageDpsRemoved) {
        count++;
      }
      return count;
    }
  }

  public record ResidualSnapshot(int economyEntries, int villageDpsEntries) {
    public static final ResidualSnapshot EMPTY = new ResidualSnapshot(0, 0);

    public int total() {
      return economyEntries + villageDpsEntries;
    }
  }

  private record EconomySnapshotEntry(Long characterId, Object state, long lastServerMs) {}

  private L100_WeakDbCacheLeakGuard() {}

  /**
   * 淘汰指定 {@link Database} 离线经济状态表中的空闲过期与超额条目。
   * 仅短暂持有 {@code CHAR_ECONOMY_LOCK} 获取内层表引用，遍历与排序均在锁外执行。
   */
  public static int evictStaleEconomyStates(
      Database db, long nowMs, long idleTtlMs, int maxEntries) {
    if (db == null) {
      return 0;
    }
    ConcurrentHashMap<Long, Object> byChar = economyMapFor(db);
    if (byChar == null || byChar.isEmpty()) {
      return 0;
    }
    long effectiveNowMs = Math.max(0L, nowMs);
    long effectiveTtlMs = Math.max(0L, idleTtlMs);
    int effectiveMax = Math.max(0, maxEntries);

    int evicted = evictIdleEconomyEntries(byChar, effectiveNowMs, effectiveTtlMs);
    if (byChar.size() > effectiveMax) {
      evicted += evictOldestEconomyEntries(byChar, effectiveMax);
    }
    return evicted;
  }

  /**
   * 当指定 {@link Database} 的村庄战力峰值内存缓存超过 {@code maxEntries} 时，
   * 仅清理超额内存条目，绝不修改 SQLite {@code p12_progression_state} 持久化数据。
   */
  public static int evictVillageDpsCacheIfOverCap(Database db, int maxEntries) {
    if (db == null) {
      return 0;
    }
    ConcurrentHashMap<Integer, Long> cache = villageDpsMapFor(db);
    int effectiveMax = Math.max(0, maxEntries);
    if (cache == null || cache.size() <= effectiveMax) {
      return 0;
    }
    int evicted = 0;
    for (Map.Entry<Integer, Long> entry : cache.entrySet()) {
      if (cache.size() <= effectiveMax) {
        break;
      }
      if (cache.remove(entry.getKey(), entry.getValue())) {
        evicted++;
      }
    }
    return evicted;
  }

  /**
   * 玩家断线时幂等移除两张内层缓存表中该角色的内存条目。
   * 严格禁止调用 {@code P12CombatStageService.resetVillageDpsPeak}，确保 SQLite 历史峰值不被清零。
   */
  public static PurgeReport purgeCharacterOnDisconnect(Database db, long characterId) {
    if (db == null || characterId <= 0L) {
      return PurgeReport.EMPTY;
    }
    ConcurrentHashMap<Long, Object> byChar = economyMapFor(db);
    boolean economyRemoved = byChar != null && byChar.remove(characterId) != null;

    boolean villageDpsRemoved = false;
    if (characterId <= Integer.MAX_VALUE) {
      ConcurrentHashMap<Integer, Long> cache = villageDpsMapFor(db);
      villageDpsRemoved = cache != null && cache.remove((int) characterId) != null;
    }
    return new PurgeReport(economyRemoved, villageDpsRemoved);
  }

  /**
   * 面向 {@link Session} 的断线清理重载，对空会话或未选角会话幂等返回 {@link PurgeReport#EMPTY}。
   */
  public static PurgeReport purgeCharacterOnDisconnect(Database db, Session session) {
    if (db == null || session == null) {
      return PurgeReport.EMPTY;
    }
    return purgeCharacterOnDisconnect(db, session.characterId());
  }

  /**
   * 采集指定 {@link Database} 两张内层缓存表的当前残余条目快照。
   */
  public static ResidualSnapshot snapshotResidual(Database db) {
    if (db == null) {
      return ResidualSnapshot.EMPTY;
    }
    ConcurrentHashMap<Long, Object> byChar = economyMapFor(db);
    ConcurrentHashMap<Integer, Long> cache = villageDpsMapFor(db);
    int economySize = byChar == null ? 0 : byChar.size();
    int villageDpsSize = cache == null ? 0 : cache.size();
    return new ResidualSnapshot(economySize, villageDpsSize);
  }

  private static int evictIdleEconomyEntries(
      ConcurrentHashMap<Long, Object> byChar, long nowMs, long idleTtlMs) {
    int evicted = 0;
    for (Map.Entry<Long, Object> entry : byChar.entrySet()) {
      Object state = entry.getValue();
      long lastMs = readLastServerMs(state);
      if (nowMs - lastMs > idleTtlMs && byChar.remove(entry.getKey(), state)) {
        evicted++;
      }
    }
    return evicted;
  }

  private static int evictOldestEconomyEntries(
      ConcurrentHashMap<Long, Object> byChar, int maxEntries) {
    List<EconomySnapshotEntry> snapshot = new ArrayList<>(byChar.size());
    for (Map.Entry<Long, Object> entry : byChar.entrySet()) {
      Object state = entry.getValue();
      snapshot.add(new EconomySnapshotEntry(entry.getKey(), state, readLastServerMs(state)));
    }
    snapshot.sort(
        Comparator.comparingLong(EconomySnapshotEntry::lastServerMs)
            .thenComparingLong(EconomySnapshotEntry::characterId));
    int evicted = 0;
    for (EconomySnapshotEntry candidate : snapshot) {
      if (byChar.size() <= maxEntries) {
        break;
      }
      if (byChar.remove(candidate.characterId(), candidate.state())) {
        evicted++;
      }
    }
    return evicted;
  }

  private static ConcurrentHashMap<Long, Object> economyMapFor(Database db) {
    synchronized (CHAR_ECONOMY_LOCK) {
      return CHARACTER_ECONOMY_STATES.get(db);
    }
  }

  private static ConcurrentHashMap<Integer, Long> villageDpsMapFor(Database db) {
    synchronized (VILLAGE_DPS_PEAK_BY_DB) {
      return VILLAGE_DPS_PEAK_BY_DB.get(db);
    }
  }

  private static long readLastServerMs(Object state) {
    synchronized (state) {
      try {
        return FIELD_LAST_SERVER_MS.getLong(state);
      } catch (IllegalAccessException failure) {
        throw new IllegalStateException("读取 CharacterEconomyState.lastServerMs 失败", failure);
      }
    }
  }

  private static Class<?> resolveClass(String className) {
    try {
      return Class.forName(className);
    } catch (ClassNotFoundException failure) {
      throw new IllegalStateException("无法定位反射目标类: " + className, failure);
    }
  }

  private static Field resolveDeclaredField(Class<?> owner, String fieldName) {
    try {
      Field field = owner.getDeclaredField(fieldName);
      field.setAccessible(true);
      return field;
    } catch (ReflectiveOperationException failure) {
      throw new IllegalStateException(
          "无法定位字段 " + owner.getName() + "." + fieldName, failure);
    }
  }

  private static Object readStaticObject(Field field) {
    try {
      Object value = field.get(null);
      if (value == null) {
        throw new IllegalStateException("静态字段为空: " + field.getName());
      }
      return value;
    } catch (IllegalAccessException failure) {
      throw new IllegalStateException("读取静态字段失败: " + field.getName(), failure);
    }
  }

  @SuppressWarnings("unchecked")
  private static <K, V> Map<K, V> readStaticMap(Field field) {
    Object value = readStaticObject(field);
    if (value instanceof Map<?, ?> map) {
      return (Map<K, V>) map;
    }
    throw new IllegalStateException("静态字段不是 Map 类型: " + field.getName());
  }

  /**
   * 自包含单测：验证边界安全、TTL 与容量淘汰、断线精准清理及 SQLite 历史峰值保留。
   */
  public static void runSelfTest() {
    verifyBoundaryInputs();
    Path tempDir = null;
    try {
      tempDir = Files.createTempDirectory("l100-weak-db-guard-selftest-");
      Path dbPath = tempDir.resolve("selftest.db");
      Database db = new Database(dbPath.toString());
      P12WaveStateDao dao = new P12WaveStateDao(db);
      verifyEvictionAndDisconnect(db, dao);
    } catch (Exception failure) {
      throw new AssertionError("L100_WeakDbCacheLeakGuard 自测执行异常", failure);
    } finally {
      deleteTempDirQuietly(tempDir);
    }
    System.out.println("PASS L100_WeakDbCacheLeakGuard self-test: all assertions passed");
  }

  private static void verifyBoundaryInputs() {
    require(snapshotResidual(null).total() == 0, "null db snapshot must be 0");
    require(purgeCharacterOnDisconnect(null, 1L).removedCount() == 0, "null db purge must be empty");
    require(purgeCharacterOnDisconnect(null, (Session) null).removedCount() == 0, "null session purge");
    require(evictStaleEconomyStates(null, 1000L, 100L, 10) == 0, "null db economy evict must be 0");
    require(evictVillageDpsCacheIfOverCap(null, 10) == 0, "null db village dps evict must be 0");
  }

  private static void verifyEvictionAndDisconnect(Database db, P12WaveStateDao dao) {
    for (int id = 1; id <= 32; id++) {
      FairPlayReportBridge.auditCurrencyDelta(
          db, id, EconomyAndProtocolValidator.Source.MARKET, 1000L, 50L, 1050L);
      dao.upsertProgressionState(
          id, StageLobbyStateStore.KEY_VILLAGE_DPS_PEAK, Long.toString(10_000L + id), 10_000 + id);
      P12CombatStageService.peakVillageDps(dao, id);
    }
    ResidualSnapshot before = snapshotResidual(db);
    require(before.economyEntries() == 32 && before.villageDpsEntries() == 32,
        "expected 32 entries before eviction, got " + before);

    int evictedEcon = evictStaleEconomyStates(db, System.currentTimeMillis(), DEFAULT_ECONOMY_IDLE_TTL_MS, 10);
    int evictedDps = evictVillageDpsCacheIfOverCap(db, 8);
    require(evictedEcon == 22 && snapshotResidual(db).economyEntries() == 10,
        "economy cap eviction mismatch: evicted=" + evictedEcon);
    require(evictedDps == 24 && snapshotResidual(db).villageDpsEntries() == 8,
        "village dps cap eviction mismatch: evicted=" + evictedDps);

    int targetChar = 7;
    FairPlayReportBridge.auditCurrencyDelta(
        db, targetChar, EconomyAndProtocolValidator.Source.LOOT, 2000L, 100L, 2100L);
    long persisted = P12CombatStageService.peakVillageDps(dao, targetChar);
    require(persisted == 10_007L, "expected persisted peak 10007, got " + persisted);

    PurgeReport first = purgeCharacterOnDisconnect(db, targetChar);
    PurgeReport second = purgeCharacterOnDisconnect(db, targetChar);
    require(first.economyRemoved() && first.villageDpsRemoved(), "first purge must remove both");
    require(second.removedCount() == 0, "second purge must be idempotent");
    require(P12CombatStageService.peakVillageDps(dao, targetChar) == 10_007L,
        "SQLite persisted peak must survive disconnect memory purge");

    require(purgeCharacterOnDisconnect(db, 0L).removedCount() == 0, "charId 0 must be no-op");
    require(evictStaleEconomyStates(db, System.currentTimeMillis() + 10_000L, 0L, 0) >= 0,
        "zero-cap eviction must succeed");
    require(evictVillageDpsCacheIfOverCap(db, 0) >= 0, "zero-cap dps eviction must succeed");
    require(snapshotResidual(db).total() == 0, "all entries must be evicted under zero cap");
  }

  private static void deleteTempDirQuietly(Path tempDir) {
    if (tempDir == null) {
      return;
    }
    try (var stream = Files.list(tempDir)) {
      for (Path child : stream.toList()) {
        Files.deleteIfExists(child);
      }
      Files.deleteIfExists(tempDir);
    } catch (Exception failure) {
      System.err.println("[L100_WeakDbCacheLeakGuard] temp cleanup warning: " + failure.getMessage());
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L100_WeakDbCacheLeakGuard self-test failed: " + message);
    }
  }

  public static void main(String[] args) {
    runSelfTest();
  }
}
