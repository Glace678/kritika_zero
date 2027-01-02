// 【模块职责】提供跨房不可变 NPC 韧性目录与战斗属性快照缓存，消除刷怪热路径同步 SQLite 开库与重复全量 SHA-256。
// 【上游入口与下游输出】ToughnessCatalog 与 NpcCombatStatsResolver 可单行接入；返回不可变状态映射与 Stats 快照，不改动公式数值。
// 【线程模型与不变量】无锁并发读；按数据库身份、资源根、关卡等级、难度、爬塔与平衡指纹隔离，文件 (mtime, size) 变更时重算 SHA-256。
// 【安全修改指南（供人类与轻量 AI 阅读）】保留路径越界校验与完整 SHA-256 语义；改动后运行 build.py 与 L096_SpawnCatalogSnapshotGuardTest。

package org.jfzr.redteam.guards;

import java.io.IOException;
import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.combat.FormulaTables;
import org.jfzr.combat.NpcCombatStatsResolver;
import org.jfzr.combat.ToughnessEngine;
import org.jfzr.data.Database;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

/** Process-wide immutable spawn catalog snapshot guard (L096). */
public final class L096_SpawnCatalogSnapshotGuard {
  public static final String ENABLED_PROPERTY = "jfzr.l096.spawnCatalogSnapshot.enabled";
  public static final int MAX_SCOPE_ENTRIES = 128;
  public static final int MAX_STATS_SNAPSHOT_KEYS = 2048;
  public static final long DEFAULT_STAT_CHECK_INTERVAL_NANOS = 250_000_000L;

  private static final String NPC_ROUTE_SQL =
      "SELECT Id,src_file,NULL AS variant,NULL AS overlay,0 AS priority"
          + " FROM Npc WHERE Id=? AND COALESCE(_parent_type,'')=''"
          + " UNION ALL"
          + " SELECT n.Id,n.src_file,a.Id,a.src_file,1"
          + " FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId"
          + " WHERE a.Id=? AND COALESCE(n._parent_type,'')='' ORDER BY priority LIMIT 1";

  private static volatile boolean enabled =
      Boolean.parseBoolean(System.getProperty(ENABLED_PROPERTY, "true"));
  private static volatile long statCheckIntervalNanos = DEFAULT_STAT_CHECK_INTERVAL_NANOS;

  private static final LongAdder TOUGHNESS_DB_QUERIES = new LongAdder();
  private static final LongAdder TOUGHNESS_CACHE_HITS = new LongAdder();
  private static final LongAdder XML_SHA256_COUNT = new LongAdder();
  private static final LongAdder XML_FINGERPRINT_HITS = new LongAdder();
  private static final LongAdder STATS_DB_QUERIES = new LongAdder();
  private static final LongAdder STATS_CACHE_HITS = new LongAdder();

  private static final ConcurrentHashMap<Path, Path> RESOLVED_DB_ROOTS = new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<CatalogScopeKey, ToughnessScopeCache> TOUGHNESS_SCOPES =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<Path, VerifiedXmlSnapshot> XML_SNAPSHOTS =
      new ConcurrentHashMap<>();
  private static final ConcurrentHashMap<
          StatsSnapshotKey, ConcurrentHashMap<String, Optional<NpcCombatStatsResolver.Stats>>>
      STATS_SNAPSHOTS = new ConcurrentHashMap<>();

  private L096_SpawnCatalogSnapshotGuard() {}

  public record Metrics(
      long toughnessDbQueries, long toughnessCacheHits, long xmlSha256Computations,
      long xmlFastFingerprintHits, long statsDbQueries, long statsCacheHits) {}

  public record VerifiedXmlSnapshot(
      Path realPath, FileTime modifiedTime, long size, String sha256,
      Map<String, Map<String, String>> statuses, AtomicLong lastStatNanos) {}

  private record CatalogScopeKey(Path dbFile, int dbIdentity, Path realDatabaseRoot) {}

  private record NpcRoute(String baseId, String sourceFile, String variantId, String overlayFile) {
    static final NpcRoute EMPTY = new NpcRoute(null, null, null, null);
    boolean isEmpty() { return baseId == null || sourceFile == null; }
  }

  private record MergedStatusEntry(
      VerifiedXmlSnapshot baseSnapshot, VerifiedXmlSnapshot overlaySnapshot,
      Map<String, String> statuses) {}

  private static final class ToughnessScopeCache {
    final ConcurrentHashMap<String, NpcRoute> routes = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, MergedStatusEntry> merged = new ConcurrentHashMap<>();
  }

  public record StatsSnapshotKey(
      Path dbFile, int dbIdentity, int tablesIdentity, int stageLevel, String difficulty,
      boolean isTower, boolean balanceActive, long hpRateBits, long attackRateBits) {}

  public static boolean isEnabled() { return enabled; }
  public static void setEnabled(boolean value) { enabled = value; }

  public static void setStatCheckIntervalNanos(long nanos) {
    if (nanos < 0L) {
      throw new IllegalArgumentException("statCheckIntervalNanos must be >= 0");
    }
    statCheckIntervalNanos = nanos;
  }

  public static Metrics metrics() {
    return new Metrics(
        TOUGHNESS_DB_QUERIES.sum(), TOUGHNESS_CACHE_HITS.sum(), XML_SHA256_COUNT.sum(),
        XML_FINGERPRINT_HITS.sum(), STATS_DB_QUERIES.sum(), STATS_CACHE_HITS.sum());
  }

  public static void resetMetrics() {
    TOUGHNESS_DB_QUERIES.reset();
    TOUGHNESS_CACHE_HITS.reset();
    XML_SHA256_COUNT.reset();
    XML_FINGERPRINT_HITS.reset();
    STATS_DB_QUERIES.reset();
    STATS_CACHE_HITS.reset();
  }

  public static void invalidateAll() {
    RESOLVED_DB_ROOTS.clear();
    TOUGHNESS_SCOPES.clear();
    XML_SNAPSHOTS.clear();
    STATS_SNAPSHOTS.clear();
  }

  public static void invalidateDatabase(Database db) {
    if (db == null) {
      return;
    }
    Path file = db.file();
    int id = System.identityHashCode(db);
    TOUGHNESS_SCOPES.keySet().removeIf(k -> k.dbIdentity() == id && k.dbFile().equals(file));
    STATS_SNAPSHOTS.keySet().removeIf(k -> k.dbIdentity() == id && k.dbFile().equals(file));
  }

  public static String balanceFingerprint(
      SingleplayerBalanceProfile profile, String difficulty, boolean isTower) {
    Objects.requireNonNull(profile, "profile");
    String diffKey = isTower ? "TOWER" : difficulty;
    return profile.active() + ":" + diffKey + ":"
        + Double.doubleToLongBits(profile.difficultyHpRate(diffKey)) + ":"
        + Double.doubleToLongBits(profile.difficultyAttackRate(diffKey));
  }

  // --- Layer 1: NPC Toughness Source & Verified XML Status Snapshot ---

  public static Map<String, String> loadNpcStatuses(
      Database db, Path resourcesRoot, String npcId) {
    Objects.requireNonNull(resourcesRoot, "resourcesRoot");
    return loadNpcStatusesFromDatabaseRoot(db, resolveDatabaseRoot(resourcesRoot), npcId);
  }

  public static Map<String, String> loadNpcStatusesFromDatabaseRoot(
      Database db, Path databaseRoot, String npcId) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(databaseRoot, "databaseRoot");
    if (npcId == null || npcId.isBlank()) {
      return Map.of();
    }
    Path realRoot = resolveRealPathCached(databaseRoot);
    if (!enabled) {
      return loadUncachedNpcStatuses(db, realRoot, npcId);
    }
    ToughnessScopeCache scope = scopeFor(db, realRoot);
    MergedStatusEntry fast = scope.merged.get(npcId);
    if (fast != null && isMergedFresh(fast)) {
      TOUGHNESS_CACHE_HITS.increment();
      return fast.statuses();
    }
    NpcRoute route = scope.routes.computeIfAbsent(npcId, key -> queryNpcRoute(db, key));
    if (route.isEmpty()) {
      scope.merged.put(npcId, new MergedStatusEntry(null, null, Map.of()));
      return Map.of();
    }
    MergedStatusEntry built = buildMergedEntry(realRoot, route);
    scope.merged.put(npcId, built);
    return built.statuses();
  }

  private static Map<String, String> loadUncachedNpcStatuses(
      Database db, Path realRoot, String npcId) {
    NpcRoute route = queryNpcRoute(db, npcId);
    if (route.isEmpty()) {
      return Map.of();
    }
    var base = refreshXmlSnapshot(resolveConfinedFile(realRoot, route.sourceFile()), null);
    Map<String, String> merged = new LinkedHashMap<>(base.statuses().getOrDefault(route.baseId(), Map.of()));
    if (route.variantId() != null && route.overlayFile() != null) {
      var overlay = refreshXmlSnapshot(resolveConfinedFile(realRoot, route.overlayFile()), null);
      merged.putAll(overlay.statuses().getOrDefault(route.variantId(), Map.of()));
    }
    return Map.copyOf(merged);
  }

  private static ToughnessScopeCache scopeFor(Database db, Path realRoot) {
    CatalogScopeKey key = new CatalogScopeKey(db.file(), System.identityHashCode(db), realRoot);
    if (TOUGHNESS_SCOPES.size() >= MAX_SCOPE_ENTRIES) {
      TOUGHNESS_SCOPES.clear();
    }
    return TOUGHNESS_SCOPES.computeIfAbsent(key, ignored -> new ToughnessScopeCache());
  }

  private static NpcRoute queryNpcRoute(Database db, String npcId) {
    TOUGHNESS_DB_QUERIES.increment();
    try (Connection conn = db.open();
        PreparedStatement stmt = conn.prepareStatement(NPC_ROUTE_SQL)) {
      stmt.setString(1, npcId);
      stmt.setString(2, npcId);
      try (ResultSet rows = stmt.executeQuery()) {
        return rows.next()
            ? new NpcRoute(rows.getString(1), rows.getString(2), rows.getString(3), rows.getString(4))
            : NpcRoute.EMPTY;
      }
    } catch (SQLException ex) {
      throw new IllegalStateException("Cannot read authoritative NPC identity", ex);
    }
  }

  private static boolean isMergedFresh(MergedStatusEntry entry) {
    if (entry.baseSnapshot() == null) {
      return true;
    }
    return isSnapshotUnchanged(entry.baseSnapshot())
        && (entry.overlaySnapshot() == null || isSnapshotUnchanged(entry.overlaySnapshot()));
  }

  private static boolean isSnapshotUnchanged(VerifiedXmlSnapshot snapshot) {
    long interval = statCheckIntervalNanos;
    long now = interval > 0L ? System.nanoTime() : 0L;
    if (interval > 0L && now - snapshot.lastStatNanos().get() < interval) {
      XML_FINGERPRINT_HITS.increment();
      return true;
    }
    try {
      BasicFileAttributes attrs = Files.readAttributes(snapshot.realPath(), BasicFileAttributes.class);
      if (attrs.size() == snapshot.size() && attrs.lastModifiedTime().equals(snapshot.modifiedTime())) {
        if (interval > 0L) {
          snapshot.lastStatNanos().lazySet(now);
        }
        XML_FINGERPRINT_HITS.increment();
        return true;
      }
      return false;
    } catch (IOException ex) {
      return false;
    }
  }

  private static MergedStatusEntry buildMergedEntry(Path realRoot, NpcRoute route) {
    VerifiedXmlSnapshot base = verifiedXml(realRoot, route.sourceFile());
    Map<String, String> baseStatuses = base.statuses().getOrDefault(route.baseId(), Map.of());
    if (route.variantId() == null || route.overlayFile() == null) {
      return new MergedStatusEntry(base, null, baseStatuses);
    }
    VerifiedXmlSnapshot overlay = verifiedXml(realRoot, route.overlayFile());
    Map<String, String> merged = new LinkedHashMap<>(baseStatuses);
    merged.putAll(overlay.statuses().getOrDefault(route.variantId(), Map.of()));
    return new MergedStatusEntry(base, overlay, Map.copyOf(merged));
  }

  public static VerifiedXmlSnapshot verifiedXml(Path realDatabaseRoot, String relativeFile) {
    Path realFile = resolveConfinedFile(realDatabaseRoot, relativeFile);
    VerifiedXmlSnapshot cached = XML_SNAPSHOTS.get(realFile);
    if (cached != null && isSnapshotUnchanged(cached)) {
      return cached;
    }
    return XML_SNAPSHOTS.compute(realFile, L096_SpawnCatalogSnapshotGuard::refreshXmlSnapshot);
  }

  private static VerifiedXmlSnapshot refreshXmlSnapshot(Path realFile, VerifiedXmlSnapshot previous) {
    try {
      BasicFileAttributes attrs = Files.readAttributes(realFile, BasicFileAttributes.class);
      FileTime mtime = attrs.lastModifiedTime();
      long size = attrs.size();
      long now = System.nanoTime();
      if (previous != null && previous.size() == size && previous.modifiedTime().equals(mtime)) {
        previous.lastStatNanos().lazySet(now);
        XML_FINGERPRINT_HITS.increment();
        return previous;
      }
      byte[] raw = Files.readAllBytes(realFile);
      String sha256 = sha256Hex(raw);
      Map<String, Map<String, String>> statuses = (previous != null && sha256.equals(previous.sha256()))
          ? previous.statuses() : parseNpcStatuses(raw);
      return new VerifiedXmlSnapshot(realFile, mtime, size, sha256, statuses, new AtomicLong(now));
    } catch (IOException ex) {
      throw new IllegalStateException("Cannot resolve NPC definition: " + realFile, ex);
    }
  }

  private static Path resolveDatabaseRoot(Path resourcesRoot) {
    Path cached = RESOLVED_DB_ROOTS.get(resourcesRoot);
    if (cached != null) {
      return cached;
    }
    Path base = toRealPath(resourcesRoot);
    Path dbRoot = toRealPath(base.resolve("Common/Database"));
    if (!dbRoot.startsWith(base)) {
      throw new IllegalArgumentException("Toughness definitions escape resource root");
    }
    if (RESOLVED_DB_ROOTS.size() >= MAX_SCOPE_ENTRIES) {
      RESOLVED_DB_ROOTS.clear();
    }
    RESOLVED_DB_ROOTS.put(resourcesRoot, dbRoot);
    RESOLVED_DB_ROOTS.put(dbRoot, dbRoot);
    return dbRoot;
  }

  private static Path resolveRealPathCached(Path path) {
    if (RESOLVED_DB_ROOTS.size() >= MAX_SCOPE_ENTRIES) {
      RESOLVED_DB_ROOTS.clear();
    }
    return RESOLVED_DB_ROOTS.computeIfAbsent(path, L096_SpawnCatalogSnapshotGuard::toRealPath);
  }

  private static Path resolveConfinedFile(Path realDatabaseRoot, String relativeFile) {
    Path candidate = realDatabaseRoot.resolve(relativeFile).normalize();
    if (!candidate.startsWith(realDatabaseRoot)) {
      throw new IllegalArgumentException("NPC path escapes Resource");
    }
    Path realFile = toRealPath(candidate);
    if (!realFile.startsWith(realDatabaseRoot)) {
      throw new IllegalArgumentException("Resolved NPC definition escapes resource root");
    }
    return realFile;
  }

  private static Path toRealPath(Path path) {
    try {
      return path.toRealPath();
    } catch (IOException ex) {
      throw new IllegalStateException("Cannot resolve path: " + path, ex);
    }
  }

  private static String sha256Hex(byte[] bytes) {
    XML_SHA256_COUNT.increment();
    try {
      return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
    } catch (NoSuchAlgorithmException ex) {
      throw new IllegalStateException("SHA-256 unavailable", ex);
    }
  }

  private static Map<String, Map<String, String>> parseNpcStatuses(byte[] raw) {
    try {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
      factory.setXIncludeAware(false);
      var root = factory.newDocumentBuilder()
          .parse(new InputSource(new StringReader(decodeBom(raw)))).getDocumentElement();
      var nodes = root.getElementsByTagName("item");
      Map<String, Map<String, String>> definitions = new HashMap<>();
      for (int i = 0; i < nodes.getLength(); i++) {
        Element element = (Element) nodes.item(i);
        String id = xmlVal(element, "Id");
        String type = element.getAttribute("type");
        if (!id.isEmpty() && (type.endsWith("::Npc") || type.endsWith("::NamedNpc"))) {
          definitions.put(id, readDefaultStatusMap(element));
        }
      }
      return Map.copyOf(definitions);
    } catch (Exception ex) {
      throw new IllegalStateException("Cannot read NPC default statuses", ex);
    }
  }

  private static Map<String, String> readDefaultStatusMap(Element npcElement) {
    Element parent = xmlChild(npcElement, "DefaultStatus");
    if (parent == null) {
      return Map.of();
    }
    Map<String, String> values = new LinkedHashMap<>();
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element pair && pair.getTagName().equals("item")) {
        String key = xmlVal(pair, "key");
        if (!key.isBlank()) {
          values.put(key, xmlVal(pair, "value"));
        }
      }
    }
    return Map.copyOf(values);
  }

  private static String decodeBom(byte[] raw) throws CharacterCodingException {
    var charset = StandardCharsets.UTF_8;
    int skip = 0;
    if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
      charset = StandardCharsets.UTF_16LE;
      skip = 2;
    } else if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF) {
      charset = StandardCharsets.UTF_16BE;
      skip = 2;
    } else if (raw.length >= 3 && (raw[0] & 0xFF) == 0xEF && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF) {
      skip = 3;
    }
    return charset.newDecoder().decode(ByteBuffer.wrap(raw, skip, raw.length - skip)).toString();
  }

  private static Element xmlChild(Element parent, String tag) {
    for (Node n = parent == null ? null : parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element el && el.getTagName().equals(tag)) {
        return el;
      }
    }
    return null;
  }

  private static String xmlVal(Element parent, String tag) {
    Element child = xmlChild(parent, tag);
    return child == null ? "" : child.getAttribute("value");
  }

  public static double computeToughnessMax(
      Map<String, String> values, NpcCombatStatsResolver.Stats stats,
      String difficulty, ToughnessEngine.Policy policy) {
    if ("false".equalsIgnoreCase(values.get("UseThoughnessGauge"))) {
      return 0.0;
    }
    boolean nativeGauge = "true".equalsIgnoreCase(values.get("UseThoughnessGauge"));
    double maximum = parseStatusNumber(values, "MaxToughnessGauge", 0.0);
    if (!nativeGauge || maximum <= 0.0) {
      String rank = stats.actor().rank();
      double share = policy.namedHpShare();
      if ("BOSS".equals(rank)) {
        share = policy.bossHpShare();
      } else if ("NORMAL".equals(rank)) {
        share = policy.normalHpShare();
      }
      maximum = stats.maxHp() * share;
    }
    if (!Double.isFinite(maximum) || maximum <= 0.0) {
      return 0.0;
    }
    double factor = parseStatusNumber(values, "Difficult_" + difficulty + "_Tg_MaxGaugeRate", 1.0);
    double scaled = maximum * factor;
    return (factor <= 0.0 || !Double.isFinite(scaled) || scaled <= 0.0) ? 0.0 : scaled;
  }

  private static double parseStatusNumber(Map<String, String> values, String key, double fallback) {
    String raw = values.get(key);
    if (raw == null || raw.isBlank()) {
      return fallback;
    }
    double parsed = Double.parseDouble(raw);
    if (!Double.isFinite(parsed)) {
      throw new IllegalArgumentException("Non-finite NPC value " + key);
    }
    return parsed;
  }

  // --- Layer 2: NPC Combat Stats Resolution Snapshot ---

  public static Optional<NpcCombatStatsResolver.Stats> resolveNpcStats(
      Database db, FormulaTables tables, int stageLevel, String difficulty,
      boolean isTower, SingleplayerBalanceProfile profile, String npcId) {
    return resolveNpcStats(
        db, tables, stageLevel, difficulty, isTower, profile, npcId,
        id -> new NpcCombatStatsResolver(db, tables, stageLevel, difficulty, isTower, profile).get(id));
  }

  public static Optional<NpcCombatStatsResolver.Stats> resolveNpcStats(
      Database db, FormulaTables tables, int stageLevel, String difficulty,
      boolean isTower, SingleplayerBalanceProfile profile, String npcId,
      Function<String, Optional<NpcCombatStatsResolver.Stats>> loader) {
    Objects.requireNonNull(db, "db");
    Objects.requireNonNull(tables, "tables");
    Objects.requireNonNull(profile, "profile");
    Objects.requireNonNull(loader, "loader");
    if (npcId == null || npcId.isBlank()) {
      return Optional.empty();
    }
    if (!enabled) {
      STATS_DB_QUERIES.increment();
      return loader.apply(npcId);
    }
    String diffKey = isTower ? "TOWER" : difficulty;
    StatsSnapshotKey key = new StatsSnapshotKey(
        db.file(), System.identityHashCode(db), System.identityHashCode(tables),
        stageLevel, difficulty, isTower, profile.active(),
        Double.doubleToLongBits(profile.difficultyHpRate(diffKey)),
        Double.doubleToLongBits(profile.difficultyAttackRate(diffKey)));
    if (STATS_SNAPSHOTS.size() >= MAX_STATS_SNAPSHOT_KEYS) {
      STATS_SNAPSHOTS.clear();
    }
    var table = STATS_SNAPSHOTS.computeIfAbsent(key, ignored -> new ConcurrentHashMap<>());
    Optional<NpcCombatStatsResolver.Stats> cached = table.get(npcId);
    if (cached != null) {
      STATS_CACHE_HITS.increment();
      return cached;
    }
    return table.computeIfAbsent(npcId, id -> {
      STATS_DB_QUERIES.increment();
      return loader.apply(id);
    });
  }
}
