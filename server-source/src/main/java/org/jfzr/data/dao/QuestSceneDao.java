/* 【模块职责】解析任务场景对象、位置条件与目标扇区。
 * 【上游入口与下游输出】QuestSceneSync 和 StageBusinessFrames 按任务、关卡、难度读 StageInfo 子表。
 * 【线程模型与不变量】只读查询使用当前连接，不发布实体或切换扇区；向量须有限。
 * 【安全修改指南（供人类与轻量 AI 阅读）】覆盖缺对象、非有限坐标和无匹配难度，候选不能绕过服务器入场。
 */

package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import org.jfzr.data.Database;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.world.quest.QuestNpcScope;

public final class QuestSceneDao {
  private final Database db;

  public QuestSceneDao(Database inputDb) {
    this.db = inputDb;
  }

  private static final String SCENERY = """
      SELECT p.NpcId,p.TeamId,COALESCE(NULLIF(p.DefaultActionId,''),n.DefaultActionId),
             p.LocationId,p.Position,p.Direction,n.Scale,CAST(p._ordinal AS INTEGER)
      FROM PopInfo p JOIN Sector s ON p._parent_table='Sector' AND CAST(p._parent_row_id AS INTEGER)=s.row_id
      JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id
      JOIN Npc n ON n.Id=p.NpcId
      WHERE t.Id=? AND s.Id=? AND p.TeamId='MISC' AND n.RaceId='Destructibleobject'
      """;
  private static final String SCENERY_ORDER = "t.row_id,s.row_id,p.row_id,n.row_id";

  public Scenery scenery(long character, String stage, String sector, int ordinal, int difficulty) {
    Set<String> members = sceneryMembers(character, stage, difficulty);
    if (members.isEmpty()) {
      return null;
    }
    String sql = SCENERY + " AND CAST(p._ordinal AS INTEGER)=? ORDER BY " + SCENERY_ORDER + " LIMIT 1";
    try (Connection connection = db.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, stage);
      statement.setString(2, sector);
      statement.setInt(3, ordinal);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() && members.contains(rows.getString(1)) ? readScenery(rows) : null;
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Read configured quest scenery failed", failure);
    }
  }

  public Map<Integer, Scenery> sceneryForSector(long character, String stage, String sector,
      int difficulty, int popCount) {
    if (popCount <= 0) {
      return Map.of();
    }
    Set<String> members = sceneryMembers(character, stage, difficulty);
    if (members.isEmpty()) {
      return Map.of();
    }
    String sql = SCENERY + " AND CAST(p._ordinal AS INTEGER)>=0 AND CAST(p._ordinal AS INTEGER)<?"
        + " ORDER BY CAST(p._ordinal AS INTEGER)," + SCENERY_ORDER;
    try (Connection connection = db.open(); PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setString(1, stage);
      statement.setString(2, sector);
      statement.setInt(3, popCount);
      try (ResultSet rows = statement.executeQuery()) {
        return collectSectorScenery(rows, members);
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Read configured quest scenery failed", failure);
    }
  }

  private Set<String> sceneryMembers(long character, String stage, int difficulty) {
    QuestDao.Snapshot snapshot = new QuestDao(db).snapshot(character);
    QuestRuntimeDao questRuntimeDao = new QuestRuntimeDao(db);
    QuestRulesDao questRulesDao = new QuestRulesDao(db);
    Set<String> members = new HashSet<>();
    for (QuestDao.Active active : snapshot.active()) {
      if (!"ACCEPTED".equals(active.state()) || !questRuntimeDao.allowsDifficulty(active.questId(), difficulty)) {
        continue;
      }
      collectApprovedSceneryMembers(members, active, questRulesDao, stage);
    }
    return members;
  }

  private static Map<Integer, Scenery> collectSectorScenery(ResultSet rows, Set<String> members)
      throws java.sql.SQLException {
    var result = new LinkedHashMap<Integer, Scenery>();
    int previous = -1;
    while (rows.next()) {
      int ordinal = rows.getInt(8);
      if (ordinal == previous) {
        continue;
      }
      // Preserve the old LIMIT 1 for each ordinal even if that first row is not a quest member.
      previous = ordinal;
      if (members.contains(rows.getString(1))) {
        result.put(ordinal, readScenery(rows));
      }
    }
    return java.util.Collections.unmodifiableMap(result);
  }

  private static Scenery readScenery(ResultSet rows) throws java.sql.SQLException {
    double[] position = vector(rows.getString(5), 2);
    double[] direction = vector(rows.getString(6), 3);
    double[] scale = vector(rows.getString(7), 3);
    return new Scenery(rows.getString(1), rows.getString(2),
        Objects.requireNonNullElse(rows.getString(3), ""),
        Objects.requireNonNullElse(rows.getString(4), ""),
        (float) position[0], (float) position[1],
        (float) direction[0], (float) direction[1], (float) direction[2],
        (float) scale[0], (float) scale[1], (float) scale[2]);
  }

  private static double[] vector(String vectorKey, int vectorIndex) {
    double[] amounts = SdbSectorReader.parseVec(vectorKey);
    if (amounts != null && amounts.length == vectorIndex) {
      for (double amount : amounts) {
        if (!Double.isFinite(amount)) {
          throw new IllegalArgumentException("Nonfinite quest scenery vector");
        }
      }

      return amounts;
    }
    throw new IllegalArgumentException("Missing quest scenery vector");
  }

  /**
   * Server-side geometry only. A sector ENTER_LOCATION is not itself an authored quest. Never turn
   * a client event ID into a completed quest without a proven binding.
   */
  public static List<String> locationsAt(
      Connection connection, String stage, String sector, double x, double z) throws Exception {
    if (!Double.isFinite(x) || !Double.isFinite(z)) {
      return List.of();
    }

    var events = new java.util.TreeSet<String>();
    try (var findLocationConditionInfo =
        connection.prepareStatement(
            """
      SELECT e.Id,l.Position,l.Range FROM LocationConditionInfo l
      JOIN SectorSpecificEventInfo e ON l._parent_table='SectorSpecificEventInfo' AND CAST(l._parent_row_id AS INTEGER)=e.row_id
      JOIN Sector s ON e._parent_table='Sector' AND CAST(e._parent_row_id AS INTEGER)=s.row_id
      JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id
      WHERE t.Id=? AND s.Id=? AND e.Condition_SpecificConditionType='ENTER_LOCATION'
      AND CAST(l.UserCount AS INTEGER)=1 ORDER BY e.row_id,l.row_id
      """)) {
      findLocationConditionInfo.setString(1, stage);
      findLocationConditionInfo.setString(2, sector);
      try (var rows = findLocationConditionInfo.executeQuery()) {
        addLocations(rows, x, z, events);
      }
    }
    return List.copyOf(events);
  }

  private static void addLocations(ResultSet rows, double x, double z, Set<String> events)
      throws java.sql.SQLException {
    while (rows.next()) {
      if (withinConfiguredLocation(rows.getString(2), rows.getString(3), x, z)) {
        events.add(rows.getString(1));
      }
    }
  }

  // A single user must be inside the conservative inner rectangle in both dimensions.
  private static boolean withinConfiguredLocation(String position, String extent, double x, double z) {
    var center = vector(position, 2);
    var range = vector(extent, 2);
    return range[0] > 0 && range[1] > 0
        && Math.abs(x - center[0]) <= range[0] / 2
        && Math.abs(z - center[1]) <= range[1] / 2;
  }

  public List<String> targetSectors(
      long targetSectorsId, String targetSectorsKey, int targetSectorsIndex) {
    if (!(targetSectorsId > 0L && targetSectorsKey != null && !targetSectorsKey.isBlank())) {
      return List.of();
    }

    QuestDao.Snapshot snapshot = new QuestDao(this.db).snapshot(targetSectorsId);
    QuestRulesDao questRulesDao = new QuestRulesDao(this.db);
    QuestRuntimeDao questRuntimeDao = new QuestRuntimeDao(this.db);

    try (Connection connection = this.db.open()) {
      List<String> currentEntries = sectorOrder(connection, targetSectorsKey);
      if (currentEntries.isEmpty()) {
        return List.of();
      }

      List<Placement> localEntries = placements(connection, targetSectorsKey);
      Set<String> members = new HashSet<>();

      for (QuestDao.Active active : snapshot.active()) {
        QuestRulesDao.Rule rule = questRulesDao.find(active.questId());
        if (rule == null
            || !questRuntimeDao.allowsDifficulty(active.questId(), targetSectorsIndex)) {
          continue;
        }
        if ("COMPLETABLE".equals(active.state())) {
          markNpc(members, localEntries, rule.root().value("CompleteNpc"));
        } else if ("ACCEPTED".equals(active.state())) {
          markOutstandingObjectives(
              connection,
              members,
              localEntries,
              rule,
              active,
              targetSectorsKey,
              targetSectorsIndex);
        }
      }

      return currentEntries.stream().filter(members::contains).toList();
    } catch (Exception failure) {
      throw new IllegalStateException("Resolve quest scene targets failed", failure);
    }
  }

  static boolean approved(String approvedKey, String inputApprovedKey) {
    return QuestNpcScope.containsStage(approvedKey, inputApprovedKey);
  }

  private static void collectApprovedSceneryMembers(
      Set<String> members,
      QuestDao.Active active,
      QuestRulesDao questRulesDao,
      String stage) {
    QuestRulesDao.Rule rule = null;
    boolean ruleLoaded = false;
    for (QuestDao.Objective objective : active.objectives()) {
      if (!"ID".equals(objective.type()) || objective.remaining() <= 0) {
        continue;
      }
      if (isBlank(objective.approvedStages()) && !ruleLoaded) {
        rule = questRulesDao.find(active.questId());
        ruleLoaded = true;
      }
      if (objectiveApproved(objective, rule, stage)) {
        members.add(objective.key());
      }
    }
  }

  private static boolean objectiveApproved(
      QuestDao.Objective objective, QuestRulesDao.Rule rule, String stage) {
    if (!isBlank(objective.approvedStages())) {
      return approved(objective.approvedStages(), stage);
    }
    String authoritative =
        QuestNpcScope.authoritativeStages(rule, objective.key(), objective.required(), stage);
    return approved(authoritative, stage);
  }

  private static boolean isBlank(String value) {
    return value == null || value.isBlank();
  }

  private static void markNpc(
      Set<String> members, List<QuestSceneDao.Placement> placementList, String markNpcKey) {
    if (markNpcKey != null && !markNpcKey.isBlank()) {
      for (QuestSceneDao.Placement placement : placementList) {
        if (markNpcKey.equals(placement.npc())) {
          members.add(placement.sector());
        }
      }
    }
  }

  private static boolean allowsDifficulty(
      Connection connection, String key, int allowsDifficultyIndex) throws Exception {
    if (key != null && !key.isBlank() && !key.equals("NONE")) {
      boolean enabled;
      try (PreparedStatement findStageDifficultyEnum =
          connection.prepareStatement(
              "SELECT wire_value FROM stage_difficulty_enum WHERE name=?")) {
        findStageDifficultyEnum.setString(1, key);

        try (ResultSet rows = findStageDifficultyEnum.executeQuery()) {
          enabled = rows.next() && allowsDifficultyIndex >= rows.getInt(1);
        }
      }

      return enabled;
    }
    return true;
  }

  private static List<String> sectorOrder(Connection connection, String sectorOrderKey)
      throws Exception {
    var entries = new LinkedHashSet<String>();

    try (PreparedStatement findSector =
        connection.prepareStatement(
            "SELECT s.Id FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id WHERE t.Id=? ORDER BY t.row_id,CAST(s._ordinal AS INTEGER),s.row_id")) {
      findSector.setString(1, sectorOrderKey);

      try (ResultSet rows = findSector.executeQuery()) {
        while (rows.next()) {
          entries.add(rows.getString(1));
        }
      }
    }

    return new ArrayList<>(entries);
  }

  private static List<QuestSceneDao.Placement> placements(
      Connection connection, String placementsKey) throws Exception {
    String text =
        "WITH sectors AS (SELECT s.row_id,s.Id FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND CAST(s._parent_row_id AS INTEGER)=t.row_id WHERE t.Id=?) SELECT p.NpcId,s.Id FROM sectors s JOIN PopInfo p ON p._parent_table='Sector' AND CAST(p._parent_row_id AS INTEGER)=s.row_id UNION SELECT p.NpcId,s.Id FROM sectors s JOIN AdditionalNpcPopInfosType t ON t._parent_table='Sector' AND CAST(t._parent_row_id AS INTEGER)=s.row_id JOIN AdditionalNpcPopInfo i ON i._parent_table='AdditionalNpcPopInfosType' AND CAST(i._parent_row_id AS INTEGER)=t.row_id JOIN PopGroupInfo g ON g._parent_table='AdditionalNpcPopInfo' AND CAST(g._parent_row_id AS INTEGER)=i.row_id JOIN PopInfo p ON p._parent_table='PopGroupInfo' AND CAST(p._parent_row_id AS INTEGER)=g.row_id UNION SELECT f.Id,s.Id FROM sectors s JOIN FixedNpc f ON f._parent_table='Sector' AND CAST(f._parent_row_id AS INTEGER)=s.row_id UNION SELECT f.Id,s.Id FROM sectors s JOIN FixedNpcByQuest q ON q._parent_table='Sector' AND CAST(q._parent_row_id AS INTEGER)=s.row_id JOIN FixedNpc f ON f._parent_table='FixedNpcByQuest' AND CAST(f._parent_row_id AS INTEGER)=q.row_id WHERE LOWER(COALESCE(q.Visible,'true'))='true'";
    var entries = new ArrayList<Placement>();

    try (PreparedStatement statement = connection.prepareStatement(text)) {
      statement.setString(1, placementsKey);

      try (ResultSet rows = statement.executeQuery()) {
        while (rows.next()) {
          entries.add(new QuestSceneDao.Placement(rows.getString(1), rows.getString(2)));
        }
      }
    }

    return entries;
  }

  private static record Placement(String npc, String sector) {}

  public List<QuestSceneDao.DynamicSpawn> dynamicSpawns(
      long characterId, String stageId, String sectorId, int difficulty) {
    return QuestDynamicSpawns.read(this.db, characterId, stageId, sectorId, difficulty);
  }

  public static record Scenery(
      String npc,
      String team,
      String action,
      String location,
      float x,
      float z,
      float dx,
      float dy,
      float dz,
      float sx,
      float sy,
      float sz) {}

  public static record DynamicSpawn(
      String npcId,
      String teamId,
      String defaultActionId,
      String locationId,
      float x,
      float z,
      float dx,
      float dy,
      float dz,
      float sx,
      float sy,
      float sz,
      boolean misc) {}

  private static void markConfiguredSectors(
      Connection connection,
      Set<String> members,
      QuestRulesDao.Rule rule,
      QuestDao.Objective objective,
      String targetSectorsKey,
      int targetSectorsIndex)
      throws Exception {
    for (QuestRulesDao.Value value : rule.root().child("CreateNpcInfos").children()) {
      QuestRulesDao.Value currentValue = value.child("SectorInfo");
      if (!targetSectorsKey.equals(currentValue.value("StageId"))
          || !allowsDifficulty(connection, currentValue.value("Difficulty"), targetSectorsIndex)) {
        continue;
      }
      if (hasNpc(value.child("CreateNpcs"), objective.key())
          || hasNpc(value.child("CreateMiscs"), objective.key())) {
        members.add(currentValue.value("SectorId"));
      }
    }
  }

  private static boolean hasNpc(QuestRulesDao.Value group, String id) {
    for (var row : group.children()) {
      if (id.equals(row.value("NpcId"))) {
        return true;
      }
    }
    return false;
  }

  private static void markOutstandingObjectives(
      Connection connection,
      Set<String> members,
      List<QuestSceneDao.Placement> localEntries,
      QuestRulesDao.Rule rule,
      QuestDao.Active active,
      String targetSectorsKey,
      int targetSectorsIndex)
      throws Exception {
    for (QuestDao.Objective objective : active.objectives()) {
      if (objective.remaining() > 0
          && "ID".equals(objective.type())
          && objectiveApproved(objective, rule, targetSectorsKey)) {
        markNpc(members, localEntries, objective.key());

        markConfiguredSectors(
            connection, members, rule, objective, targetSectorsKey, targetSectorsIndex);
      }
    }
  }
}
