// 【模块职责】读取当前扇区及任务实际可见的固定 NPC。
// 【上游入口与下游输出】StageBusinessFrames 交入本房间的会话与业务输入，沿用原有返回顺序。
// 【线程模型与不变量】不跨房间取状态，不向其他会话发布未提交的数据。
// 【安全修改指南】调整字段后复跑原有普通地图、固定角色与目录回归。
package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;
import org.jfzr.data.dao.QuestSceneDao;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.NpcVitalSync;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.session.Session;

final class StageFixedRoster {
  static final String SECTOR_FIXED_SQL = "SELECT f.Id,f.Position,f.Direction,f.Scale FROM FixedNpc f WHERE"
      + " f._parent_table='Sector' AND CAST(f._parent_row_id AS INTEGER)=? ORDER BY"
      + " CAST(f._ordinal AS INTEGER),f.row_id";
  // Start with the requested sector's quest rows; both parent expressions use the catalog indexes.
  static final String QUEST_FIXED_SQL = "SELECT"
      + " f.Id,f.Position,f.Direction,f.Scale,q.Visible,q.QuestId,q.QuestType,q.MinimumDifficulty"
      + " FROM FixedNpcByQuest q CROSS JOIN FixedNpc f WHERE q._parent_table='Sector'"
      + " AND CAST(q._parent_row_id AS INTEGER)=? AND f._parent_table='FixedNpcByQuest'"
      + " AND CAST(f._parent_row_id AS INTEGER)=q.row_id ORDER BY CAST(q._ordinal AS INTEGER),f.row_id";

  private final GameContext context;

  StageFixedRoster(GameContext context) { this.context = context; }

  List<Packet> packets(Session clientSession, String currentStage, String currentSector) {
    var orderedLookup = new LinkedHashMap<String, Fixed>();

    try (Connection connection = this.context.database().open()) {
      long currentRequireSector = StageBusinessFrames.requireSector(connection, currentStage, currentSector);

      readSectorFixedNpcs(connection, currentRequireSector, orderedLookup);
      readQuestFixedNpcs(connection, currentRequireSector, clientSession, orderedLookup);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read fixed map NPC definitions failed", sqlFailure);
    }

    var entries = new ArrayList<Packet>();

    for (var fixed2 : orderedLookup.values()) {
      int nextWaveSerial = clientSession.stageRoom().combat().nextWaveSerial();
      clientSession.questNpc(nextWaveSerial, fixed2.id);
      entries.add(buildFixedPacket(clientSession, fixed2, nextWaveSerial));
    }
    appendQuestDynamicSpawns(clientSession, currentStage, currentSector, orderedLookup, entries);
    return List.copyOf(entries);
  }

  private void appendQuestDynamicSpawns(
      Session clientSession,
      String currentStage,
      String currentSector,
      Map<String, Fixed> orderedLookup,
      List<Packet> entries) {
    if (clientSession.villageEntry()
        || clientSession.characterId() <= 0
        || clientSession.clearedSectors().contains(currentStage + "/" + currentSector)) {
      return;
    }
    List<QuestSceneDao.DynamicSpawn> spawns =
        new QuestSceneDao(this.context.database())
            .dynamicSpawns(
                (long) clientSession.characterId(),
                currentStage,
                currentSector,
                clientSession.dungeonDifficulty());
    for (QuestSceneDao.DynamicSpawn spawn : spawns) {
      if (orderedLookup.containsKey(spawn.npcId())) {
        continue;
      }
      int serial = clientSession.stageRoom().combat().nextWaveSerial();
      clientSession.questNpc(serial, spawn.npcId());
      entries.add(buildDynamicPacket(clientSession, spawn, serial));
    }
  }

  private Packet buildDynamicPacket(
      Session clientSession, QuestSceneDao.DynamicSpawn spawn, int serial) {
    NpcSpawnCodec.CreateNpc createNpc =
        NpcSpawnCodec.wave(
            spawn.npcId(),
            spawn.defaultActionId(),
            serial,
            clientSession.playerSerial(),
            spawn.x(),
            spawn.z(),
            spawn.dx(),
            spawn.dy(),
            spawn.dz(),
            0L,
            spawn.sx(),
            spawn.sy(),
            spawn.sz());
    createNpc =
        new NpcSpawnCodec.CreateNpc(
            createNpc.npcId(),
            spawn.teamId(),
            createNpc.defaultActionId(),
            spawn.locationId(),
            createNpc.serial(),
            createNpc.masterSerial(),
            createNpc.requestSerial(),
            createNpc.ownerSerial(),
            createNpc.hp(),
            createNpc.mp(),
            createNpc.maxHp(),
            createNpc.maxMp(),
            ThreadLocalRandom.current().nextInt(),
            createNpc.level(),
            createNpc.miscIndex(),
            createNpc.position(),
            createNpc.direction(),
            createNpc.scale(),
            createNpc.flags(),
            createNpc.statusBundle(),
            createNpc.buffs());
    return NpcVitalSync.rewrite(
        this.context, clientSession, new Packet(27988, NpcSpawnCodec.encode(createNpc)));
  }

  private static void readSectorFixedNpcs(
      Connection connection, long currentRequireSector, Map<String, Fixed> orderedLookup)
      throws SQLException {
    try (PreparedStatement findFixedNpc =
        connection.prepareStatement(SECTOR_FIXED_SQL)) {
      findFixedNpc.setLong(1, currentRequireSector);

      try (ResultSet rows = findFixedNpc.executeQuery()) {
        while (rows.next()) {
          Fixed currentFixed = fixed(rows);
          orderedLookup.put(currentFixed.id, currentFixed);
        }
      }
    }
  }

  private void readQuestFixedNpcs(
      Connection connection,
      long currentRequireSector,
      Session clientSession,
      Map<String, Fixed> orderedLookup)
      throws SQLException {
    try (PreparedStatement findFixedNpcByQuest =
        connection.prepareStatement(QUEST_FIXED_SQL)) {
      findFixedNpcByQuest.setLong(1, currentRequireSector);
      try (ResultSet currentRows = findFixedNpcByQuest.executeQuery()) {
        if (!currentRows.next()) {
          return;
        }
        FixedQuestSnapshot snapshot = fixedQuestSnapshot(connection, clientSession);
        do {
          applyFixedQuestRow(snapshot, clientSession, currentRows, orderedLookup);
        } while (currentRows.next());
      }
    }
  }

  private record FixedQuestSnapshot(
      Map<String, String> states, java.util.Set<String> history, Map<String, Integer> difficulty) {}

  private static FixedQuestSnapshot fixedQuestSnapshot(Connection connection, Session clientSession)
      throws SQLException {
    Map<String, String> cachedQuestStates = new java.util.HashMap<>();
    java.util.Set<String> cachedHistory = new java.util.HashSet<>();
    Map<String, Integer> cachedDiffWires = new java.util.HashMap<>();
    try (PreparedStatement qs =
        connection.prepareStatement(
            "SELECT quest_id, state FROM character_quest WHERE character_id=?")) {
      qs.setLong(1, (long) clientSession.characterId());
      try (ResultSet qrs = qs.executeQuery()) {
        while (qrs.next()) {
          cachedQuestStates.put(qrs.getString(1), qrs.getString(2));
        }
      }
    }
    try (PreparedStatement hs =
        connection.prepareStatement(
            "SELECT quest_id FROM character_quest_history WHERE character_id=?")) {
      hs.setLong(1, (long) clientSession.characterId());
      try (ResultSet hrs = hs.executeQuery()) {
        while (hrs.next()) {
          cachedHistory.add(hrs.getString(1));
        }
      }
    }
    try (PreparedStatement ds =
            connection.prepareStatement("SELECT name, wire_value FROM stage_difficulty_enum");
        ResultSet drs = ds.executeQuery()) {
      while (drs.next()) {
        cachedDiffWires.put(drs.getString(1), drs.getInt(2));
      }
    }
    return new FixedQuestSnapshot(cachedQuestStates, cachedHistory, cachedDiffWires);
  }

  private void applyFixedQuestRow(
      FixedQuestSnapshot snapshot,
      Session clientSession,
      ResultSet currentRows,
      Map<String, Fixed> orderedLookup)
      throws SQLException {
    if (this.fixedQuestAppliesCached(
        snapshot.difficulty(),
        snapshot.states(),
        snapshot.history(),
        clientSession,
        currentRows.getString("QuestId"),
        currentRows.getString("QuestType"),
        currentRows.getString("MinimumDifficulty"))) {
      Fixed localFixed = fixed(currentRows);
      String visible = currentRows.getString("Visible");
      if (visible != null && !visible.isBlank() && !Boolean.parseBoolean(visible)) {
        orderedLookup.remove(localFixed.id);
      } else {
        orderedLookup.put(localFixed.id, localFixed);
      }
    }
  }

  private Packet buildFixedPacket(Session clientSession, Fixed fixed2, int nextWaveSerial) {
    NpcSpawnCodec.CreateNpc createNpc =
        NpcSpawnCodec.wave(
            fixed2.id,
            "",
            nextWaveSerial,
            clientSession.playerSerial(),
            fixed2.position[0],
            fixed2.position[1],
            fixed2.direction[0],
            fixed2.direction[1],
            fixed2.direction[2],
            0L,
            fixed2.scale[0],
            fixed2.scale[1],
            fixed2.scale[2]);
    createNpc =
        new NpcSpawnCodec.CreateNpc(
            createNpc.npcId(),
            createNpc.teamId(),
            createNpc.defaultActionId(),
            createNpc.locationId(),
            createNpc.serial(),
            createNpc.masterSerial(),
            createNpc.requestSerial(),
            createNpc.ownerSerial(),
            createNpc.hp(),
            createNpc.mp(),
            createNpc.maxHp(),
            createNpc.maxMp(),
            ThreadLocalRandom.current().nextInt(),
            createNpc.level(),
            createNpc.miscIndex(),
            createNpc.position(),
            createNpc.direction(),
            createNpc.scale(),
            createNpc.flags(),
            createNpc.statusBundle(),
            createNpc.buffs());
    return NpcVitalSync.rewrite(
        this.context, clientSession, new Packet(27988, NpcSpawnCodec.encode(createNpc)));
  }

  private boolean fixedQuestAppliesCached(
      Map<String, Integer> diffWires,
      Map<String, String> states,
      java.util.Set<String> history,
      Session clientSession,
      String fixedQuestAppliesCachedKey,
      String inputFixedQuestAppliesCachedKey,
      String key) {
    if (key != null && !key.isBlank() && !key.equals("NONE")) {
      Integer wire = diffWires.get(key);
      if (wire == null) {
        throw new IllegalStateException("Unknown fixed-NPC difficulty");
      }

      if (clientSession.dungeonDifficulty() < wire) {
        return false;
      }
    }
    String text = states.getOrDefault(fixedQuestAppliesCachedKey, "");
    return switch (inputFixedQuestAppliesCachedKey) {
      case "QUEST_ACCEPT" -> "ACCEPTED".equals(text) || "COMPLETABLE".equals(text);
      case "QUEST_COMPLETE" -> history.contains(fixedQuestAppliesCachedKey);
      default ->
          throw new IllegalStateException(
              "Unproven fixed-NPC quest visibility rule: " + inputFixedQuestAppliesCachedKey);
    };
  }

  private static Fixed fixed(ResultSet rows) throws SQLException {
    return new Fixed(
        rows.getString("Id"),
        vector(rows.getString("Position"), 2),
        vector(rows.getString("Direction"), 3),
        vector(rows.getString("Scale"), 3));
  }

  private static float[] vector(String vectorKey, int vectorIndex) {
    double[] amounts = SdbSectorReader.parseVec(vectorKey);
    if (amounts != null && amounts.length == vectorIndex) {
      float[] floatArray = new float[vectorIndex];

      for (int index = 0; index < vectorIndex; index++) {
        floatArray[index] = (float) amounts[index];
        if (!Float.isFinite(floatArray[index])) {
          throw new IllegalArgumentException("Nonfinite map NPC vector");
        }
      }

      return floatArray;
    } else {
      throw new IllegalArgumentException("Invalid map NPC vector");
    }
  }

  private record Fixed(String id, float[] position, float[] direction, float[] scale) {}
}
