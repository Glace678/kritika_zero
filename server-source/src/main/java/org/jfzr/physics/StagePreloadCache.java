// 【模块职责】从数据库缓存关卡分区的预加载描述，并提供容量上限、路径校验与负查询保护。
// 【上游入口与下游输出】StageCombatLoadout/GameCatalogIndexes 按 Database 获取索引，按关卡与分区查询。
// 【线程模型与不变量】按 Database 粒度 Singleflight 去重且锁外加载；正缓存不可变，负查询缓存有界不驱逐热点。
// 【安全修改指南（供人类与轻量 AI 阅读）】改映射或上限后运行 StagePreloadRegression 与 L042StagePreloadCacheTest。

package org.jfzr.physics;

import java.sql.*;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.Function;
import org.jfzr.data.Database;

/** Immutable index from trusted SDB rows, shared by all rooms belonging to one Database. */
public final class StagePreloadCache {
  public static final int MAX_SECTORS = 16_384;
  public static final long MAX_ESTIMATED_BYTES = 16L * 1024L * 1024L;
  public static final int MAX_NEGATIVE_ENTRIES = 4_096;
  public static final int MAX_KEY_LENGTH = 128;
  public static final int MAX_PATH_LENGTH = 512;

  private static final long SECTOR_BASE_BYTES = 128L;
  private static final long FNV_OFFSET_BASIS = 0xcbf29ce484222325L;
  private static final long FNV_PRIME = 0x100000001b3L;

  public record Sector(
      String stage, String id, String map, boolean boss, int initialSpawns, int waves) {}

  public record Limits(int maxSectors, long maxEstimatedBytes, int maxNegativeEntries) {
    public static final Limits DEFAULT =
        new Limits(MAX_SECTORS, MAX_ESTIMATED_BYTES, MAX_NEGATIVE_ENTRIES);

    public Limits {
      if (maxSectors < 0 || maxEstimatedBytes < 0L || maxNegativeEntries < 0) {
        throw new IllegalArgumentException("preload cache limits must be non-negative");
      }
    }
  }

  public record Diagnostics(
      int loadedSectors, long estimatedBytes, long rejectedByLimit, long rejectedInvalid,
      long positiveHits, long negativeHits, long negativeMisses, long invalidQueries,
      int negativeCacheSize, int maxNegativeEntries) {}

  private static final Object INSTANCE_LOCK = new Object();
  private static final Map<Database, CompletableFuture<StagePreloadCache>> INSTANCES =
      new WeakHashMap<>();

  private final Map<String, Map<String, Sector>> stages;
  private final int loadedSectors;
  private final long estimatedBytes;
  private final long rejectedByLimit;
  private final long rejectedInvalid;
  private final int maxNegativeEntries;
  private final Object negativeLock = new Object();
  private final Map<Long, Boolean> negativeCache;
  private final LongAdder positiveHits = new LongAdder();
  private final LongAdder negativeHits = new LongAdder();
  private final LongAdder negativeMisses = new LongAdder();
  private final LongAdder invalidQueries = new LongAdder();

  private StagePreloadCache(
      Map<String, Map<String, Sector>> index, int loadedSectors, long estimatedBytes,
      long rejectedByLimit, long rejectedInvalid, int maxNegativeEntries) {
    this.stages = index;
    this.loadedSectors = loadedSectors;
    this.estimatedBytes = estimatedBytes;
    this.rejectedByLimit = rejectedByLimit;
    this.rejectedInvalid = rejectedInvalid;
    this.maxNegativeEntries = maxNegativeEntries;
    this.negativeCache = createNegativeCache(maxNegativeEntries);
  }

  private static Map<Long, Boolean> createNegativeCache(int capacity) {
    if (capacity <= 0) {
      return Map.of();
    }
    return new LinkedHashMap<>(16, 0.75f, true) {
      @Override
      protected boolean removeEldestEntry(Map.Entry<Long, Boolean> eldest) {
        return size() > capacity;
      }
    };
  }

  public static StagePreloadCache get(Database db) {
    return getOrLoad(db, StagePreloadCache::loadFromDatabase);
  }

  public static StagePreloadCache getOrLoad(
      Database db, Function<Database, StagePreloadCache> loader) {
    if (db == null) {
      throw new IllegalArgumentException("database must not be null");
    }
    if (loader == null) {
      throw new IllegalArgumentException("loader must not be null");
    }
    CompletableFuture<StagePreloadCache> flight;
    boolean owner = false;
    synchronized (INSTANCE_LOCK) {
      flight = INSTANCES.get(db);
      if (flight == null) {
        flight = new CompletableFuture<>();
        INSTANCES.put(db, flight);
        owner = true;
      }
    }
    return owner ? runFlight(db, loader, flight) : awaitFlight(flight);
  }

  private static StagePreloadCache loadFromDatabase(Database database) {
    try (var connection = database.open()) {
      return read(connection);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("P9 map index", sqlFailure);
    }
  }

  private static StagePreloadCache runFlight(
      Database db, Function<Database, StagePreloadCache> loader,
      CompletableFuture<StagePreloadCache> flight) {
    try {
      StagePreloadCache loaded = loader.apply(db);
      if (loaded == null) {
        throw new IllegalStateException("P9 map index returned null");
      }
      flight.complete(loaded);
      return loaded;
    } catch (Throwable failure) {
      synchronized (INSTANCE_LOCK) {
        INSTANCES.remove(db, flight);
      }
      flight.completeExceptionally(failure);
      throw rethrowUnchecked(failure);
    }
  }

  private static StagePreloadCache awaitFlight(CompletableFuture<StagePreloadCache> flight) {
    try {
      return flight.join();
    } catch (CompletionException completion) {
      throw rethrowUnchecked(completion.getCause());
    }
  }

  private static RuntimeException rethrowUnchecked(Throwable failure) {
    if (failure instanceof Error err) {
      throw err;
    }
    if (failure instanceof RuntimeException runtime) {
      return runtime;
    }
    return new IllegalStateException("P9 map index", failure);
  }

  private static final String SECTORS = """
      SELECT i.Id,s.Id,s.SectorPath,s.IsBossSector,s.row_id
        FROM Sector s JOIN StageInfo i ON i.row_id=CAST(s._parent_row_id AS INTEGER)
       WHERE s._parent_table='StageInfo' AND i.Id IS NOT NULL AND s.Id IS NOT NULL
       ORDER BY s.row_id
      """;
  private static final String INITIAL = """
      SELECT CAST(_parent_row_id AS INTEGER),COUNT(*) FROM PopInfo
       WHERE _parent_table='Sector' GROUP BY 1
      """;
  private static final String DIRECT_WAVES = """
      SELECT CAST(a._parent_row_id AS INTEGER),COUNT(*)
        FROM PopGroupInfo g JOIN AdditionalNpcPopInfo a ON a.row_id=CAST(g._parent_row_id AS INTEGER)
       WHERE g._parent_table='AdditionalNpcPopInfo' AND a._parent_table='Sector'
       GROUP BY 1
      """;
  private static final String WAVES = """
      SELECT CAST(CASE WHEN a._parent_table='Sector' THEN a._parent_row_id
                  ELSE t._parent_row_id END AS INTEGER),COUNT(*)
        FROM PopGroupInfo g JOIN AdditionalNpcPopInfo a ON a.row_id=CAST(g._parent_row_id AS INTEGER)
        LEFT JOIN AdditionalNpcPopInfosType t ON a._parent_table='AdditionalNpcPopInfosType'
          AND t.row_id=CAST(a._parent_row_id AS INTEGER) AND t._parent_table='Sector'
       WHERE g._parent_table='AdditionalNpcPopInfo' AND (a._parent_table='Sector' OR t.row_id IS NOT NULL)
       GROUP BY 1
      """;
  private static final String TABLES = """
      SELECT lower(name) FROM sqlite_schema
       WHERE type='table' AND name COLLATE NOCASE IN
         ('PopInfo','PopGroupInfo','Sector','StageInfo','AdditionalNpcPopInfo','AdditionalNpcPopInfosType')
      """;
  private static final String MAP_SUFFIX = ".exportedmap";
  private static final int[] NO_SPAWNS = new int[2];

  public static StagePreloadCache read(Connection connection) throws SQLException {
    return read(connection, Limits.DEFAULT);
  }

  public static StagePreloadCache read(Connection connection, Limits limits) throws SQLException {
    if (connection == null) {
      throw new IllegalArgumentException("connection must not be null");
    }
    if (limits == null) {
      throw new IllegalArgumentException("limits must not be null");
    }
    // A savepoint also works inside a caller's transaction; this read never commits its owner's writes.
    try (var snapshot = connection.createStatement()) {
      snapshot.execute("SAVEPOINT stage_preload_view");
      StagePreloadCache result;
      try {
        result = readTables(connection, limits);
      } catch (SQLException | RuntimeException failure) {
        releaseAfterFailure(snapshot, failure);
        throw failure;
      }
      snapshot.execute("RELEASE stage_preload_view");
      return result;
    }
  }

  private static void releaseAfterFailure(Statement snapshot, Exception failure) {
    try {
      snapshot.execute("RELEASE stage_preload_view");
    } catch (SQLException cleanup) {
      failure.addSuppressed(cleanup);
    }
  }

  private static StagePreloadCache readTables(Connection connection, Limits limits)
      throws SQLException {
    Set<String> tables = sourceTables(connection);
    if (!tables.contains("sector") || !tables.contains("stageinfo")) {
      return new StagePreloadCache(Map.of(), 0, 0L, 0L, 0L, limits.maxNegativeEntries());
    }
    var counts = new HashMap<Long, int[]>();
    if (tables.contains("popinfo")) {
      tally(connection, INITIAL, counts, 0);
    }
    if (tables.contains("popgroupinfo") && tables.contains("additionalnpcpopinfo")) {
      String waves = tables.contains("additionalnpcpopinfostype") ? WAVES : DIRECT_WAVES;
      tally(connection, waves, counts, 1);
    }
    var index = new SectorIndex(limits);
    try (var query = connection.createStatement(); var rows = query.executeQuery(SECTORS)) {
      while (rows.next()) {
        index.add(rows, counts.getOrDefault(rows.getLong(5), NO_SPAWNS));
      }
    }
    return index.freeze();
  }

  private static Set<String> sourceTables(Connection connection) throws SQLException {
    var tables = new HashSet<String>();
    try (var query = connection.createStatement(); var rows = query.executeQuery(TABLES)) {
      while (rows.next()) {
        tables.add(rows.getString(1));
      }
    }
    return tables;
  }

  private static void tally(Connection connection, String query, Map<Long, int[]> counts, int column)
      throws SQLException {
    try (var sql = connection.createStatement(); var rows = sql.executeQuery(query)) {
      while (rows.next()) {
        counts.computeIfAbsent(rows.getLong(1), ignored -> new int[2])[column] = rows.getInt(2);
      }
    }
  }

  static boolean isValidKey(String key) {
    if (key == null || key.isBlank() || key.length() > MAX_KEY_LENGTH) {
      return false;
    }
    for (int i = 0; i < key.length(); i++) {
      char ch = key.charAt(i);
      if (ch < 0x20 || ch == 0x7F || ch == '/' || ch == '\\') {
        return false;
      }
    }
    return true;
  }

  static String extractValidMapName(String path) {
    if (path == null || path.isBlank() || path.length() > MAX_PATH_LENGTH) {
      return null;
    }
    if (!path.toLowerCase(Locale.ROOT).endsWith(MAP_SUFFIX) || hasUnsafePathSyntax(path)) {
      return null;
    }
    int slash = path.lastIndexOf('/');
    String name = path.substring(slash + 1, path.length() - MAP_SUFFIX.length());
    return (name.isBlank() || name.length() > MAX_KEY_LENGTH) ? null : name;
  }

  private static boolean hasUnsafePathSyntax(String path) {
    if (path.charAt(0) == '/' || path.indexOf('\\') >= 0 || path.indexOf(':') >= 0) {
      return true;
    }
    if (path.contains("..") || path.contains("//")) {
      return true;
    }
    for (int i = 0; i < path.length(); i++) {
      char ch = path.charAt(i);
      if (ch < 0x20 || ch == 0x7F) {
        return true;
      }
    }
    return false;
  }

  private static long estimateEntryBytes(String stage, String sector, String mapName) {
    return SECTOR_BASE_BYTES + (long) (stage.length() + sector.length() + mapName.length()) * 2L;
  }

  private static final class SectorIndex {
    private final Limits limits;
    private final Map<String, Map<String, Sector>> stages = new HashMap<>();
    private final Map<String, Set<String>> ambiguous = new HashMap<>();
    private final Map<String, String> names = new HashMap<>();
    private int sectorCount;
    private long estimatedBytes;
    private long rejectedByLimit;
    private long rejectedInvalid;

    SectorIndex(Limits limits) {
      this.limits = limits;
    }

    private String shared(String name) {
      return names.computeIfAbsent(name, same -> same);
    }

    void add(ResultSet row, int[] counts) throws SQLException {
      String rawStage = row.getString(1);
      String rawSector = row.getString(2);
      String mapName = extractValidMapName(row.getString(3));
      if (!isValidKey(rawStage) || !isValidKey(rawSector) || mapName == null) {
        rejectedInvalid++;
        return;
      }
      if (ambiguous.getOrDefault(rawStage, Set.of()).contains(rawSector)) {
        return;
      }
      var room = stages.get(rawStage);
      Sector earlier = room == null ? null : room.get(rawSector);
      if (earlier != null) {
        handleDuplicate(room, earlier, rawStage, rawSector, mapName);
        return;
      }
      insertSector(rawStage, rawSector, mapName, row, counts);
    }

    private void handleDuplicate(
        Map<String, Sector> room, Sector earlier, String stage, String sector, String mapName) {
      if (mapName.equals(earlier.map())) {
        return;
      }
      room.remove(sector);
      ambiguous.computeIfAbsent(stage, ignored -> new HashSet<>()).add(sector);
      sectorCount = Math.max(0, sectorCount - 1);
      long released = estimateEntryBytes(earlier.stage(), earlier.id(), earlier.map());
      estimatedBytes = Math.max(0L, estimatedBytes - released);
    }

    private void insertSector(
        String rawStage, String rawSector, String rawMap, ResultSet row, int[] counts)
        throws SQLException {
      long entryBytes = estimateEntryBytes(rawStage, rawSector, rawMap);
      if (sectorCount >= limits.maxSectors()
          || estimatedBytes + entryBytes > limits.maxEstimatedBytes()) {
        rejectedByLimit++;
        return;
      }
      String stage = shared(rawStage);
      String sector = shared(rawSector);
      String name = shared(rawMap);
      boolean boss = row.getBoolean(4) || Boolean.parseBoolean(row.getString(4));
      var room = stages.computeIfAbsent(stage, ignored -> new HashMap<>());
      room.put(sector, new Sector(stage, sector, name, boss, counts[0], counts[1]));
      sectorCount++;
      estimatedBytes += entryBytes;
    }

    StagePreloadCache freeze() {
      stages.entrySet().removeIf(entry -> entry.getValue().isEmpty());
      stages.replaceAll((stage, sectors) -> Map.copyOf(sectors));
      return new StagePreloadCache(
          Map.copyOf(stages), sectorCount, estimatedBytes,
          rejectedByLimit, rejectedInvalid, limits.maxNegativeEntries());
    }
  }

  public Sector get(String stage, String sector) {
    if (!isValidKey(stage) || !isValidKey(sector)) {
      invalidQueries.increment();
      return null;
    }
    var sectorByKey = stages.get(stage);
    Sector hit = sectorByKey == null ? null : sectorByKey.get(sector);
    if (hit != null) {
      positiveHits.increment();
      return hit;
    }
    recordNegativeLookup(stage, sector);
    return null;
  }

  private void recordNegativeLookup(String stage, String sector) {
    if (maxNegativeEntries <= 0) {
      negativeMisses.increment();
      return;
    }
    long keyHash = fingerprint(stage, sector);
    boolean seen;
    synchronized (negativeLock) {
      seen = negativeCache.get(keyHash) != null;
      if (!seen) {
        negativeCache.put(keyHash, Boolean.TRUE);
      }
    }
    if (seen) {
      negativeHits.increment();
    } else {
      negativeMisses.increment();
    }
  }

  private static long fingerprint(String stage, String sector) {
    long hash = FNV_OFFSET_BASIS;
    for (int i = 0; i < stage.length(); i++) {
      hash = (hash ^ stage.charAt(i)) * FNV_PRIME;
    }
    hash = (hash ^ 0xFFFFL) * FNV_PRIME;
    for (int i = 0; i < sector.length(); i++) {
      hash = (hash ^ sector.charAt(i)) * FNV_PRIME;
    }
    return hash;
  }

  public Diagnostics diagnostics() {
    int negSize;
    synchronized (negativeLock) {
      negSize = negativeCache.size();
    }
    return new Diagnostics(
        loadedSectors, estimatedBytes, rejectedByLimit, rejectedInvalid,
        positiveHits.sum(), negativeHits.sum(), negativeMisses.sum(), invalidQueries.sum(),
        negSize, maxNegativeEntries);
  }

  public List<Sector> all() {
    return stages.values().stream().flatMap(sectorByKey -> sectorByKey.values().stream()).toList();
  }
}
