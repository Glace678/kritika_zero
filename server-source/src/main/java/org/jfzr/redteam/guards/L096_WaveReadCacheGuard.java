/* 【模块职责】提供 L096 静态位置事件启动期预核验不可变缓存与按角色分片的任务态内存快照胶囊。
 * 【上游入口与下游输出】启动期由 StageInfoDao/GameContext 预热，运行期供 StageWaveRuntime 无锁零开库查询，QuestDao 写路径同步刷新。
 * 【线程模型与不变量】位置表启动期全量交叉核验后 volatile 原子发布；任务快照按角色 ID 分片写时复制，读路径零锁、零 Database.open()。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更核验规则或快照状态机后运行 L096_WaveReadCacheGuardTest 复测并发与零残留门禁。
 */

package org.jfzr.redteam.guards;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuestDao;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.WaveSpawner;
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.UniversalStageCatalog;

public final class L096_WaveReadCacheGuard {
  public static final int DEFAULT_SHARD_COUNT = 64;
  private static final double GEOMETRY_EPSILON = 1e-6;

  private static final String SQL_LOCATION_CONDITIONS =
      """
      SELECT e.Id, l.Position, l.Range
      FROM LocationConditionInfo l
      JOIN SectorSpecificEventInfo e
        ON l._parent_table='SectorSpecificEventInfo' AND CAST(l._parent_row_id AS INTEGER)=e.row_id
      JOIN Sector s
        ON e._parent_table='Sector' AND CAST(e._parent_row_id AS INTEGER)=s.row_id
      JOIN StageInfo t
        ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id
      WHERE t.Id=? AND s.Id=? AND e.Condition_SpecificConditionType='ENTER_LOCATION'
        AND CAST(l.UserCount AS INTEGER)=1
      ORDER BY e.row_id, l.row_id
      """;

  private static final String SQL_EVENT_ACTORS =
      """
      SELECT m._ordinal, m.NpcId, m.Position, m.Direction, coalesce(m.DefaultActionId,'')
      FROM CreateMonsterInfo m
      JOIN SectorSpecificEventInfo e
        ON m._parent_table='SectorSpecificEventInfo' AND CAST(m._parent_row_id AS INTEGER)=e.row_id
      WHERE e._parent_table='Sector' AND CAST(e._parent_row_id AS INTEGER)=? AND e.Id=?
      ORDER BY CAST(m._ordinal AS INTEGER), m.row_id
      """;

  private static final L096_WaveReadCacheGuard DEFAULT_INSTANCE = new L096_WaveReadCacheGuard();

  private record LocationKey(String stage, String sector, String eventId) {}

  private record SqlRect(double cx, double cz, double rx, double rz) {
    boolean matches(StageGraph.LocationEffect event) {
      return Math.abs(cx - event.center().x()) <= GEOMETRY_EPSILON
          && Math.abs(cz - event.center().z()) <= GEOMETRY_EPSILON
          && Math.abs(rx - event.range().x()) <= GEOMETRY_EPSILON
          && Math.abs(rz - event.range().z()) <= GEOMETRY_EPSILON;
    }
  }

  private record VerifiedEntry(StageGraph.LocationEffect event, List<WaveSpawner.WaveNpc> actors) {}

  private record LocationSnapshot(
      UniversalStageCatalog catalog, Map<LocationKey, VerifiedEntry> entries) {}

  public record ResidueAudit(
      int preloadedLocations,
      int activeCharacters,
      int totalActiveQuests,
      long locationLookups,
      long questLookups) {}

  private final int shardMask;
  private final ConcurrentHashMap<Long, Map<String, String>>[] questShards;
  private final LongAdder locationLookups = new LongAdder();
  private final LongAdder questLookups = new LongAdder();
  private volatile LocationSnapshot locationSnapshot;

  public L096_WaveReadCacheGuard() {
    this(DEFAULT_SHARD_COUNT);
  }

  @SuppressWarnings("unchecked")
  public L096_WaveReadCacheGuard(int shardCount) {
    if (shardCount <= 0 || (shardCount & (shardCount - 1)) != 0) {
      throw new IllegalArgumentException("shardCount must be a positive power of two: " + shardCount);
    }
    this.shardMask = shardCount - 1;
    this.questShards = new ConcurrentHashMap[shardCount];
    for (int i = 0; i < shardCount; i++) {
      this.questShards[i] = new ConcurrentHashMap<>();
    }
  }

  public static L096_WaveReadCacheGuard defaultInstance() {
    return DEFAULT_INSTANCE;
  }

  /** 启动期一次性从只读数据库全量交叉核验所有单人可达位置事件，失败立即抛出异常且不发布半成品快照。 */
  public int preloadLocations(Database database, WaveSpawner.View waveView) throws Exception {
    Objects.requireNonNull(database, "database");
    Objects.requireNonNull(waveView, "waveView");
    try (Connection connection = database.open()) {
      return preloadLocations(connection, waveView);
    }
  }

  /** 启动期一次性使用调用方连接完成 XML 与只读 SQL 位置事件交叉核验，全量通过后原子发布不可变表。 */
  public int preloadLocations(Connection connection, WaveSpawner.View waveView) throws Exception {
    Objects.requireNonNull(connection, "connection");
    Objects.requireNonNull(waveView, "waveView");
    UniversalStageCatalog catalog = waveView.catalog();
    Map<LocationKey, VerifiedEntry> verified = new HashMap<>();
    for (StageGraph stage : catalog.activeStages()) {
      verifyStageLocations(connection, waveView, stage, verified);
    }
    this.locationSnapshot = new LocationSnapshot(catalog, Map.copyOf(verified));
    return verified.size();
  }

  /** 运行期纯内存无锁 O(1) 位置事件查询；严格保留 StageInfoDao.verifiedLocation 的过滤与失败语义。 */
  public List<WaveSpawner.WaveNpc> lookupVerifiedLocation(
      String stage, String sector, StageGraph.LocationEffect event, double x, double z) {
    locationLookups.increment();
    if (stage == null || sector == null || event == null || event.monsters() != 0 || !event.contains(x, z)) {
      return List.of();
    }
    LocationSnapshot snapshot = this.locationSnapshot;
    if (snapshot == null) {
      throw new IllegalStateException("Location read cache not preloaded: " + stage + "/" + sector);
    }
    VerifiedEntry entry = snapshot.entries().get(new LocationKey(stage, sector, event.id()));
    if (entry != null) {
      if (entry.event() == event || entry.event().equals(event)) {
        return entry.actors();
      }
      return List.of();
    }
    StageGraph.Sector area = snapshot.catalog().sector(stage, sector);
    if (area == null || !area.locations().contains(event)) {
      return List.of();
    }
    throw new IllegalStateException("Location registration mismatch: " + stage + "/" + sector);
  }

  public boolean isLocationsPreloaded() {
    return locationSnapshot != null;
  }

  public int preloadedLocationCount() {
    LocationSnapshot snapshot = this.locationSnapshot;
    return snapshot == null ? 0 : snapshot.entries().size();
  }

  /** 进房/切扇区前在非热路径一次性预热角色当前活跃任务快照。 */
  public int warmCharacterQuests(long characterId, QuestDao questDao) {
    Objects.requireNonNull(questDao, "questDao");
    if (characterId <= 0L) {
      return 0;
    }
    return warmCharacterQuests(characterId, questDao.statesOf(characterId));
  }

  public int warmCharacterQuests(long characterId, Collection<QuestDao.State> states) {
    if (characterId <= 0L) {
      return 0;
    }
    Map<String, String> active = new HashMap<>();
    if (states != null) {
      for (QuestDao.State entry : states) {
        if (entry != null && isActiveState(entry.state()) && isValidQuestId(entry.questId())) {
          active.put(entry.questId(), entry.state());
        }
      }
    }
    Map<String, String> immutable = Map.copyOf(active);
    shardFor(characterId).put(characterId, immutable);
    return immutable.size();
  }

  public int warmCharacterQuests(long characterId, Map<String, String> states) {
    if (characterId <= 0L) {
      return 0;
    }
    Map<String, String> active = new HashMap<>();
    if (states != null) {
      for (Map.Entry<String, String> entry : states.entrySet()) {
        if (isValidQuestId(entry.getKey()) && isActiveState(entry.getValue())) {
          active.put(entry.getKey(), entry.getValue());
        }
      }
    }
    Map<String, String> immutable = Map.copyOf(active);
    shardFor(characterId).put(characterId, immutable);
    return immutable.size();
  }

  /** 任务写路径同步刷新已进房角色的不可变快照；未进房角色不写入，防止离线内存泄露。 */
  public void onQuestStateChanged(long characterId, String questId, String newState) {
    if (characterId <= 0L || !isValidQuestId(questId)) {
      return;
    }
    boolean active = isActiveState(newState);
    shardFor(characterId).computeIfPresent(characterId, (ignored, current) -> {
      if (active) {
        if (newState.equals(current.get(questId))) {
          return current;
        }
        Map<String, String> next = new HashMap<>(current);
        next.put(questId, newState);
        return Map.copyOf(next);
      }
      if (!current.containsKey(questId)) {
        return current;
      }
      Map<String, String> next = new HashMap<>(current);
      next.remove(questId);
      return Map.copyOf(next);
    });
  }

  public void onQuestAccepted(long characterId, String questId) {
    onQuestStateChanged(characterId, questId, QuestDao.ACCEPTED);
  }

  public void onQuestCompletable(long characterId, String questId) {
    onQuestStateChanged(characterId, questId, QuestDao.COMPLETABLE);
  }

  public void onQuestCompleted(long characterId, String questId) {
    onQuestStateChanged(characterId, questId, QuestDao.COMPLETED);
  }

  public void onQuestGivenUp(long characterId, String questId) {
    onQuestStateChanged(characterId, questId, QuestDao.GIVEN_UP);
  }

  /** 纯内存无锁判定任务是否处于 ACCEPTED 或 COMPLETABLE；空 questId 按原版语义返回 true。 */
  public boolean isQuestActive(long characterId, String questId) {
    questLookups.increment();
    if (questId == null || questId.isEmpty()) {
      return true;
    }
    if (characterId <= 0L) {
      return false;
    }
    Map<String, String> snapshot = shardFor(characterId).get(characterId);
    if (snapshot == null) {
      return false;
    }
    return isActiveState(snapshot.get(questId));
  }

  public String stateOfCached(long characterId, String questId) {
    if (characterId <= 0L || !isValidQuestId(questId)) {
      return null;
    }
    Map<String, String> snapshot = shardFor(characterId).get(characterId);
    return snapshot == null ? null : snapshot.get(questId);
  }

  public boolean isCharacterWarmed(long characterId) {
    return characterId > 0L && shardFor(characterId).containsKey(characterId);
  }

  /** 离房、回城、切角色或断线时显式清理角色任务快照，保证活跃残留归零。 */
  public void evictCharacter(long characterId) {
    if (characterId <= 0L) {
      return;
    }
    shardFor(characterId).remove(characterId);
  }

  public void clearAllCharacters() {
    for (ConcurrentHashMap<Long, Map<String, String>> shard : questShards) {
      shard.clear();
    }
  }

  public int activeCharacterCount() {
    int total = 0;
    for (ConcurrentHashMap<Long, Map<String, String>> shard : questShards) {
      total += shard.size();
    }
    return total;
  }

  public ResidueAudit auditResidue() {
    int characters = 0;
    int quests = 0;
    for (ConcurrentHashMap<Long, Map<String, String>> shard : questShards) {
      for (Map<String, String> snapshot : shard.values()) {
        characters++;
        quests += snapshot.size();
      }
    }
    return new ResidueAudit(
        preloadedLocationCount(),
        characters,
        quests,
        locationLookups.sum(),
        questLookups.sum());
  }

  private void verifyStageLocations(
      Connection connection,
      WaveSpawner.View waveView,
      StageGraph stage,
      Map<LocationKey, VerifiedEntry> verified)
      throws SQLException {
    for (StageGraph.Sector sector : stage.sectors().values()) {
      List<StageGraph.LocationEffect> reachable = reachableLocations(sector);
      if (reachable.isEmpty()) {
        continue;
      }
      verifySectorLocations(connection, waveView, stage.id(), sector.id(), reachable, verified);
    }
  }

  private static List<StageGraph.LocationEffect> reachableLocations(StageGraph.Sector sector) {
    List<StageGraph.LocationEffect> result = new ArrayList<>();
    for (StageGraph.LocationEffect event : sector.locations()) {
      if (event.users() == 1 && event.monsters() == 0) {
        result.add(event);
      }
    }
    return result;
  }

  private static void verifySectorLocations(
      Connection connection,
      WaveSpawner.View waveView,
      String stageId,
      String sectorId,
      List<StageGraph.LocationEffect> reachable,
      Map<LocationKey, VerifiedEntry> verified)
      throws SQLException {
    Map<String, List<SqlRect>> sqlRects = loadSqlLocationRects(connection, stageId, sectorId);
    long sectorRowId = SdbSectorReader.sectorRowId(connection, stageId, sectorId);
    if (sectorRowId < 0L) {
      throw new IllegalStateException("Missing sector registration: " + stageId + "/" + sectorId);
    }
    for (StageGraph.LocationEffect event : reachable) {
      verifyGeometryMatch(stageId, sectorId, event, sqlRects.get(event.id()));
      verifyActorsMatch(connection, sectorRowId, event);
      List<WaveSpawner.WaveNpc> compiled = waveView.location(stageId, sectorId, event.id());
      if (compiled.size() != event.actors().size()) {
        throw new IllegalStateException("Missing compiled event actor: " + event.id());
      }
      verified.put(new LocationKey(stageId, sectorId, event.id()),
          new VerifiedEntry(event, List.copyOf(compiled)));
    }
  }

  private static Map<String, List<SqlRect>> loadSqlLocationRects(
      Connection connection, String stageId, String sectorId) throws SQLException {
    Map<String, List<SqlRect>> rects = new HashMap<>();
    try (PreparedStatement query = connection.prepareStatement(SQL_LOCATION_CONDITIONS)) {
      query.setString(1, stageId);
      query.setString(2, sectorId);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          String eventId = rows.getString(1);
          double[] center = parseVector2(rows.getString(2));
          double[] range = parseVector2(rows.getString(3));
          if (range[0] <= 0.0 || range[1] <= 0.0) {
            throw new IllegalStateException("Invalid SQL location range: " + stageId + "/" + sectorId + "/" + eventId);
          }
          rects.computeIfAbsent(eventId, ignored -> new ArrayList<>())
              .add(new SqlRect(center[0], center[1], range[0], range[1]));
        }
      }
    }
    return rects;
  }

  private static void verifyGeometryMatch(
      String stageId, String sectorId, StageGraph.LocationEffect event, List<SqlRect> candidates) {
    if (candidates == null || candidates.isEmpty()) {
      throw new IllegalStateException("Location registration mismatch: " + stageId + "/" + sectorId);
    }
    for (SqlRect rect : candidates) {
      if (rect.matches(event)) {
        return;
      }
    }
    throw new IllegalStateException("Location geometry mismatch: " + stageId + "/" + sectorId + "/" + event.id());
  }

  private static void verifyActorsMatch(
      Connection connection, long sectorRowId, StageGraph.LocationEffect event) throws SQLException {
    try (PreparedStatement query = connection.prepareStatement(SQL_EVENT_ACTORS)) {
      query.setLong(1, sectorRowId);
      query.setString(2, event.id());
      try (ResultSet rows = query.executeQuery()) {
        for (StageGraph.Population actor : event.actors()) {
          if (!rows.next() || !matchesActorRow(rows, actor)) {
            throw new IllegalStateException("Location actor registration mismatch: " + event.id());
          }
        }
        if (rows.next()) {
          throw new IllegalStateException("Unexpected location actor: " + event.id());
        }
      }
    }
  }

  private static boolean matchesActorRow(ResultSet rows, StageGraph.Population actor)
      throws SQLException {
    return Integer.toString(actor.ordinal()).equals(rows.getString(1))
        && actor.npc().equals(rows.getString(2))
        && actor.sourcePosition().equals(rows.getString(3))
        && actor.sourceDirection().equals(rows.getString(4))
        && actor.action().equals(rows.getString(5));
  }

  private static double[] parseVector2(String text) {
    double[] values = SdbSectorReader.parseVec(text);
    if (values == null || values.length != 2
        || !Double.isFinite(values[0]) || !Double.isFinite(values[1])) {
      throw new IllegalStateException("Invalid SQL location vector: " + text);
    }
    return values;
  }

  private ConcurrentHashMap<Long, Map<String, String>> shardFor(long characterId) {
    long mixed = characterId ^ (characterId >>> 32);
    int index = (int) (mixed ^ (mixed >>> 16)) & shardMask;
    return questShards[index];
  }

  private static boolean isActiveState(String state) {
    return QuestDao.ACCEPTED.equals(state) || QuestDao.COMPLETABLE.equals(state);
  }

  private static boolean isValidQuestId(String questId) {
    return questId != null && !questId.isBlank();
  }
}
