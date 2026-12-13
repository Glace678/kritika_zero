package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.protocol.WaveSpawner;

public final class StageInfoDao {
  private final Database db;

  public String stageByRowId(long inputDb) {
    try {
      String text;
      try (Connection connection = this.db.open();
          PreparedStatement findStageInfo =
              connection.prepareStatement("SELECT Id FROM StageInfo WHERE row_id=?"); ) {
        findStageInfo.setLong(1, inputDb);

        try (ResultSet rows = findStageInfo.executeQuery()) {
          text = rows.next() ? rows.getString(1) : null;
        }
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u67e5 StageInfo.row_id=" + inputDb + " \u5931\u8d25", failure);
    }
  }

  public StageInfoDao(Database inputDb) {
    this.db = inputDb;
  }

  public int stageLevel(String stageLevelKey) {
    if (!(stageLevelKey != null && !stageLevelKey.isBlank())) {
      return 0;
    }

    try (Connection connection = this.db.open();
        PreparedStatement findStageInfo =
            connection.prepareStatement("SELECT Level FROM StageInfo WHERE Id=?"); ) {
      int number;

      findStageInfo.setString(1, stageLevelKey);

      try (ResultSet rows = findStageInfo.executeQuery()) {
        if (!rows.next()) {
          return 0;
        }

        String text = rows.getString(1);
        if (text == null) {
          return 0;
        }

        text = text.trim();
        if (text.isEmpty()) {
          return 0;
        }

        try {
          number = (int) Double.parseDouble(text);
        } catch (NumberFormatException numberFormatException) {
          return 0;
        }
      }

      return number;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u67e5 StageInfo.Level \u5931\u8d25: " + stageLevelKey, failure);
    }
  }

  public int effectiveStageLevel(String stage, long character) {
    String sql =
        "SELECT Level,IsStageLevelByPlayer,(SELECT level FROM game_character WHERE id=?)"
            + " FROM StageInfo WHERE Id=? ORDER BY row_id LIMIT 1";
    try (var connection = db.open();
        var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, character);
      statement.setString(2, stage);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return 0;
        }

        if (Boolean.parseBoolean(rows.getString(2))) {
          int actual = rows.getInt(3);
          if (rows.wasNull() || actual < 1) {
            throw new IllegalStateException("Stage level requires a selected character");
          }

          return actual;
        }
        String fixed = rows.getString(1);
        if (fixed == null || fixed.isBlank()) {
          return 0;
        }

        try {
          return (int) Double.parseDouble(fixed.trim());
        } catch (NumberFormatException invalid) {
          return 0;
        }
      }
    } catch (SQLException error) {
      throw new IllegalStateException("Read effective stage level failed", error);
    }
  }

  public String setting(String key) {
    String result = optionalSetting(key);
    if (result == null) {
      throw new IllegalStateException("Missing gameplay setting: " + key);
    }

    return result;
  }

  public String optionalSetting(String optionalSettingKey) {
    try (Connection connection = this.db.open();
        PreparedStatement findGameplaySetting =
            connection.prepareStatement("SELECT value FROM gameplay_setting WHERE key=?"); ) {
      findGameplaySetting.setString(1, optionalSettingKey);

      try (ResultSet rows = findGameplaySetting.executeQuery()) {
        if (rows.next()) {
          return rows.getString(1);
        }
      }

      return null;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read gameplay setting failed", sqlFailure);
    }
  }

  public int frameIndex(String frameIndexKey) {
    try (Connection connection = this.db.open();
        PreparedStatement findProtocolFrameBinding =
            connection.prepareStatement(
                "SELECT frame_index FROM protocol_frame_binding WHERE key=?"); ) {
      findProtocolFrameBinding.setString(1, frameIndexKey);

      try (ResultSet rows = findProtocolFrameBinding.executeQuery()) {
        if (rows.next()) {
          return rows.getInt(1);
        }
      }

      throw new IllegalStateException("Missing protocol frame binding: " + frameIndexKey);
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read protocol frame binding failed", sqlFailure);
    }
  }

  public int[] sequence(String sequenceKey) {
    ArrayList<Integer> entries = new ArrayList<>();

    try {
      int[] numbers;
      try (Connection connection = this.db.open();
          PreparedStatement findProtocolFrameSequence =
              connection.prepareStatement(
                  "SELECT frame_index FROM protocol_frame_sequence WHERE name=? ORDER BY ordinal"); ) {
        findProtocolFrameSequence.setString(1, sequenceKey);

        try (ResultSet rows = findProtocolFrameSequence.executeQuery()) {
          while (rows.next()) {
            entries.add(rows.getInt(1));
          }
        }

        if (entries.isEmpty()) {
          throw new IllegalStateException("Missing frame sequence: " + sequenceKey);
        }

        numbers = entries.stream().mapToInt(Integer::intValue).toArray();
      }

      return numbers;
    } catch (Exception failure) {
      throw new IllegalStateException("Read frame sequence failed", failure);
    }
  }

  public StageInfoDao.Destination destination(
      String destinationKey, String inputDestinationKey, String localDestinationKey) {
    try {
      StageInfoDao.Destination currentDestination;
      try (Connection connection = this.db.open();
          PreparedStatement findWarpGate =
              connection.prepareStatement(
                  "SELECT target.StageId,target.SectorId,target.WarpGateId FROM WarpGate origin JOIN WarpGateLinkInfo link ON origin._parent_table='WarpGateLinkInfo' AND origin._parent_row_id=CAST(link.row_id AS TEXT) JOIN StageInfo owner ON link._parent_table='StageInfo' AND link._parent_row_id=CAST(owner.row_id AS TEXT) JOIN WarpGate target ON target._parent_table='WarpGateLinkInfo' AND target._parent_row_id=origin._parent_row_id AND target.row_id<>origin.row_id WHERE owner.Id=? AND origin.StageId=? AND origin.SectorId=? AND origin.WarpGateId=? ORDER BY link.row_id,target.row_id"); ) {
        findWarpGate.setString(1, destinationKey);
        findWarpGate.setString(2, destinationKey);
        findWarpGate.setString(3, inputDestinationKey);
        findWarpGate.setString(4, localDestinationKey);

        try (ResultSet rows = findWarpGate.executeQuery()) {
          if (!rows.next()) {
            return null;
          }

          StageInfoDao.Destination localDestination =
              new StageInfoDao.Destination(rows.getString(1), rows.getString(2), rows.getString(3));
          if (rows.next()) {
            throw new IllegalStateException(
                "Ambiguous portal link: "
                    + destinationKey
                    + "/"
                    + inputDestinationKey
                    + "/"
                    + localDestinationKey);
          }

          currentDestination = localDestination;
        }
      }

      return currentDestination;
    } catch (Exception failure) {
      throw new IllegalStateException("Read portal link failed", failure);
    }
  }

  public float[] startingPosition(String startingPositionKey) {
    try (Connection connection = this.db.open();
        PreparedStatement findStageInfo =
            connection.prepareStatement(
                "SELECT t.StartingPosition,t.StartingRectangle,s.SectorCenterPosition FROM StageInfo t LEFT JOIN Sector s ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) AND s.Id=t.StartingSectorId WHERE t.Id=? ORDER BY t.row_id,s.row_id LIMIT 1"); ) {
      float[] floatArray;

      findStageInfo.setString(1, startingPositionKey);

      try (ResultSet rows = findStageInfo.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown stage spawn: " + startingPositionKey);
        }

        double[] amounts = SdbSectorReader.parseVec(rows.getString(1));
        if (amounts == null) {
          double[] currentAmounts = SdbSectorReader.parseVec(rows.getString(2));
          if (currentAmounts == null || currentAmounts.length != 4) {
            throw new IllegalStateException(
                "Missing configured stage spawn: " + startingPositionKey);
          }

          amounts =
              new double[] {
                (currentAmounts[0] + currentAmounts[2]) / 2.0,
                (currentAmounts[1] + currentAmounts[3]) / 2.0
              };
        }

        double[] localAmounts = SdbSectorReader.parseVec(rows.getString(3));
        if (amounts.length != 2 || localAmounts == null || localAmounts.length != 3) {
          throw new IllegalStateException("Invalid configured stage spawn: " + startingPositionKey);
        }

        float[] currentFloatArray =
            new float[] {(float) amounts[0], (float) localAmounts[1], (float) amounts[1]};

        for (float amount : currentFloatArray) {
          if (!Float.isFinite(amount)) {
            throw new IllegalStateException("Nonfinite stage spawn: " + startingPositionKey);
          }
        }

        floatArray = currentFloatArray;
      }

      return floatArray;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException(
          "Read configured stage spawn failed: " + startingPositionKey, sqlFailure);
    }
  }

  public float[] spawn(StageInfoDao.Destination inputDestination) {
    try {
      float[] floatArray;
      try (Connection connection = this.db.open();
          PreparedStatement findWarpGate =
              connection.prepareStatement(
                  "SELECT g.Position,g.Direction,s.SectorCenterPosition FROM WarpGate g JOIN Sector s ON g._parent_table='Sector' AND g._parent_row_id=CAST(s.row_id AS TEXT) JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND s.Id=? AND g.Id=? ORDER BY t.row_id,s.row_id,g.row_id LIMIT 1"); ) {
        findWarpGate.setString(1, inputDestination.stageId());
        findWarpGate.setString(2, inputDestination.sectorId());
        findWarpGate.setString(3, inputDestination.gateId());

        try (ResultSet rows = findWarpGate.executeQuery()) {
          if (!rows.next()) {
            throw new IllegalStateException("Missing portal spawn: " + inputDestination);
          }

          double[] amounts = SdbSectorReader.parseVec(rows.getString(1));
          double[] currentAmounts = SdbSectorReader.parseVec(rows.getString(2));
          double[] localAmounts = SdbSectorReader.parseVec(rows.getString(3));
          if (amounts == null
              || amounts.length != 2
              || currentAmounts == null
              || currentAmounts.length != 3
              || localAmounts == null
              || localAmounts.length != 3) {
            throw new IllegalStateException("Invalid portal geometry: " + inputDestination);
          }

          double doubleValue = Double.parseDouble(this.setting("warp_spawn_margin"));
          floatArray =
              new float[] {
                (float) (amounts[0] + currentAmounts[0] * doubleValue),
                (float) localAmounts[1],
                (float) (amounts[1] + currentAmounts[2] * doubleValue),
                (float) currentAmounts[0],
                (float) currentAmounts[2]
              };
        }
      }

      return floatArray;
    } catch (Exception failure) {
      throw new IllegalStateException("Read portal geometry failed", failure);
    }
  }

  public StageInfoDao.Segment sectorSegment(
      String sectorSegmentKey, String inputSectorSegmentKey, String localSectorSegmentKey) {
    try {
      StageInfoDao.Segment segment;
      try (Connection connection = this.db.open();
          PreparedStatement findSectorFrameSegment =
              connection.prepareStatement(
                  "SELECT frame_lo,frame_hi FROM sector_frame_segment WHERE stage_id=? AND sector_id=? AND kind=?"); ) {
        findSectorFrameSegment.setString(1, sectorSegmentKey);
        findSectorFrameSegment.setString(2, inputSectorSegmentKey);
        findSectorFrameSegment.setString(3, localSectorSegmentKey);

        try (ResultSet rows = findSectorFrameSegment.executeQuery()) {
          segment = rows.next() ? new StageInfoDao.Segment(rows.getInt(1), rows.getInt(2)) : null;
        }
      }

      return segment;
    } catch (Exception failure) {
      throw new IllegalStateException("Read sector frames failed", failure);
    }
  }

  public List<String> baseNpcs(String baseNpcsKey, String inputBaseNpcsKey) {
    try {
      List entries;
      try (Connection connection = this.db.open()) {
        long sectorRowId = SdbSectorReader.sectorRowId(connection, baseNpcsKey, inputBaseNpcsKey);
        entries =
            SdbSectorReader.popInfos(connection, sectorRowId).stream()
                .map(SdbSectorReader.Pop::npcId)
                .toList();
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException("Read stage NPCs failed", failure);
    }
  }

  public boolean bossSector(String bossSectorKey, String inputBossSectorKey) {
    try {
      boolean enabled;
      try (Connection connection = this.db.open();
          PreparedStatement findSector =
              connection.prepareStatement(
                  "SELECT s.IsBossSector FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND s.Id=? ORDER BY t.row_id,s.row_id LIMIT 1"); ) {
        findSector.setString(1, bossSectorKey);
        findSector.setString(2, inputBossSectorKey);

        try (ResultSet rows = findSector.executeQuery()) {
          enabled = rows.next() && "true".equalsIgnoreCase(rows.getString(1));
        }
      }

      return enabled;
    } catch (Exception failure) {
      throw new IllegalStateException("Read sector type failed", failure);
    }
  }

  // SDB data is imported offline. Per-DAO immutable publication, not a cache of mutable
  // room/character state. Each Database instance gets its own view; failures are not cached.
  private volatile java.util.Set<String> bossIds;

  public boolean bossNpc(String id) {
    if (id == null) {
      return false;
    }

    var ids = bossIds;
    if (ids == null) {
      synchronized (this) {
        if ((ids = bossIds) == null) {
          var loaded = new java.util.HashSet<String>();
          try (Connection connection = db.open();
              PreparedStatement findNpc =
                  connection.prepareStatement(
                      "SELECT Id FROM Npc WHERE upper(Rank)='BOSS' AND Id IS NOT NULL UNION ALL SELECT Id FROM NamedNpc WHERE upper(Rank)='BOSS' AND Id IS NOT NULL");
              ResultSet rows = findNpc.executeQuery()) {
            while (rows.next()) {
              loaded.add(rows.getString(1));
            }

          } catch (SQLException sqlFailure) {
            throw new IllegalStateException("Read NPC ranks failed", sqlFailure);
          }
          bossIds = ids = java.util.Set.copyOf(loaded);
        }
      }
    }

    return ids.contains(id);
  }

  public boolean bossNpc(String bossNpcKey, String inputBossNpcKey, String localBossNpcKey) {
    if (!this.bossNpc(localBossNpcKey)) {
      return false;
    } else {
      try {
        boolean enabled;
        try (Connection connection = this.db.open();
            PreparedStatement findAdditionalNpcPopInfo =
                connection.prepareStatement(
                    "SELECT 1 FROM AdditionalNpcPopInfo i JOIN AdditionalNpcPopInfosType t ON i._parent_table='AdditionalNpcPopInfosType' AND i._parent_row_id=CAST(t.row_id AS TEXT) JOIN Sector s ON t._parent_table='Sector' AND t._parent_row_id=CAST(s.row_id AS TEXT) JOIN StageInfo stage ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(stage.row_id AS TEXT) JOIN PopGroupInfo g ON g._parent_table='AdditionalNpcPopInfo' AND g._parent_row_id=CAST(i.row_id AS TEXT) JOIN PopInfo p ON p._parent_table='PopGroupInfo' AND p._parent_row_id=CAST(g.row_id AS TEXT) WHERE stage.Id=? AND s.Id=? AND i.Condition_DestroyedNpcId=? AND (EXISTS(SELECT 1 FROM Npc n WHERE n.Id=p.NpcId AND upper(n.Rank)='BOSS') OR EXISTS(SELECT 1 FROM NamedNpc n WHERE n.Id=p.NpcId AND upper(n.Rank)='BOSS')) LIMIT 1"); ) {
          findAdditionalNpcPopInfo.setString(1, bossNpcKey);
          findAdditionalNpcPopInfo.setString(2, inputBossNpcKey);
          findAdditionalNpcPopInfo.setString(3, localBossNpcKey);

          try (ResultSet rows = findAdditionalNpcPopInfo.executeQuery()) {
            enabled = !rows.next();
          }
        }

        return enabled;
      } catch (Exception failure) {
        throw new IllegalStateException("Read boss phase graph failed", failure);
      }
    }
  }

  public WaveSpawner.WaveGroup waveGroup(
      String waveGroupKey, String inputWaveGroupKey, int waveGroupIndex) {
    try (Connection connection = this.db.open()) {
      WaveSpawner.WaveGroup currentWaveGroup;

      long sectorRowId = SdbSectorReader.sectorRowId(connection, waveGroupKey, inputWaveGroupKey);

      try (PreparedStatement findAdditionalNpcPopInfosType =
          connection.prepareStatement(
              "SELECT i.row_id,i.Repeat_Count,i.Repeat_Interval,i.Condition_DestroyedNpcId FROM AdditionalNpcPopInfosType t JOIN AdditionalNpcPopInfo i ON i._parent_table='AdditionalNpcPopInfosType' AND i._parent_row_id=CAST(t.row_id AS TEXT) WHERE t._parent_table='Sector' AND t._parent_row_id=? AND CAST(t._ordinal AS INTEGER)=? ORDER BY CAST(i._ordinal AS INTEGER),i.row_id LIMIT 1")) {
        findAdditionalNpcPopInfosType.setString(1, Long.toString(sectorRowId));
        findAdditionalNpcPopInfosType.setInt(2, waveGroupIndex);

        try (ResultSet rows = findAdditionalNpcPopInfosType.executeQuery()) {
          if (!rows.next()) {
            return null;
          }

          long identifier = rows.getLong(1);
          WaveSpawner.WaveGroup localWaveGroup =
              new WaveSpawner.WaveGroup(
                  waveGroupIndex, rows.getInt(2), rows.getDouble(3), rows.getString(4));

          appendWavePools(connection, identifier, localWaveGroup);

          currentWaveGroup = localWaveGroup.pools.isEmpty() ? null : localWaveGroup;
        }
      }

      return currentWaveGroup;
    } catch (Exception failure) {
      throw new IllegalStateException("Read wave definition failed", failure);
    }
  }

  private static float[] npcScale(Connection conn, String npcId) {
    float[] configuredScale = configuredNpcScale(conn, npcId);
    if (configuredScale != null) {
      return configuredScale;
    }
    return WaveSpawner.scaleOf(npcId);
  }

  public String nextStage(String nextStageKey) {
    if (!(nextStageKey != null && !nextStageKey.isBlank())) {
      return null;
    }

    try {
      String text;
      try (Connection connection = this.db.open();
          PreparedStatement findStageInfo =
              connection.prepareStatement(
                  "SELECT LinkedStageId FROM StageInfo WHERE Id = ? LIMIT 1"); ) {
        findStageInfo.setString(1, nextStageKey);

        try (ResultSet rows = findStageInfo.executeQuery()) {
          if (!rows.next()) {
            return null;
          }

          String currentText = rows.getString(1);
          text = currentText != null && !currentText.isBlank() ? currentText : null;
        }
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb StageInfo.LinkedStageId \u5931\u8d25: " + nextStageKey, failure);
    }
  }

  public List<String> sectors(String sectorsKey) {
    ArrayList<String> entries = new ArrayList<>();
    if (!(sectorsKey != null && !sectorsKey.isBlank())) {
      return entries;
    }

    try {
      try (Connection connection = this.db.open();
          PreparedStatement findSector =
              connection.prepareStatement(
                  "SELECT s.Id FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? ORDER BY CAST(s._ordinal AS INTEGER), s.row_id"); ) {
        findSector.setString(1, sectorsKey);

        try (ResultSet rows = findSector.executeQuery()) {
          while (rows.next()) {
            entries.add(rows.getString(1));
          }
        }
      }

      return entries;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "\u8bfb\u5173\u5361\u6247\u533a\u5931\u8d25: " + sectorsKey, failure);
    }
  }

  public String startingSector(String startingSectorKey) {
    if (startingSectorKey != null && !startingSectorKey.isBlank()) {
      try {
        String text;
        try (Connection connection = this.db.open();
            PreparedStatement findStageInfo =
                connection.prepareStatement(
                    "SELECT StartingSectorId FROM StageInfo WHERE Id = ? LIMIT 1"); ) {
          findStageInfo.setString(1, startingSectorKey);

          try (ResultSet rows = findStageInfo.executeQuery()) {
            text = rows.next() ? rows.getString(1) : null;
          }
        }

        return text;
      } catch (Exception failure) {
        throw new IllegalStateException(
            "\u8bfb StageInfo.StartingSectorId \u5931\u8d25: " + startingSectorKey, failure);
      }
    } else {
      return null;
    }
  }

  public String firstPlayableStage() {
    try {
      String text;
      try (Connection connection = this.db.open();
          PreparedStatement findStageInfo =
              connection.prepareStatement(
                  "SELECT Id FROM StageInfo WHERE Id LIKE 'Ep%Stage%' ORDER BY row_id LIMIT 1");
          ResultSet rows = findStageInfo.executeQuery(); ) {
        text = rows.next() ? rows.getString(1) : null;
      }

      return text;
    } catch (Exception failure) {
      throw new IllegalStateException("\u8bfb\u9996\u4e2a\u5173\u5361\u5931\u8d25", failure);
    }
  }

  public StageInfoDao.Segment frameSegment(String frameSegmentKey, String inputFrameSegmentKey) {
    if (frameSegmentKey != null && !frameSegmentKey.isBlank() && inputFrameSegmentKey != null) {
      try {
        StageInfoDao.Segment segment;
        try (Connection connection = this.db.open();
            PreparedStatement findStageFrameSegment =
                connection.prepareStatement(
                    "SELECT frame_lo, frame_hi, op_override FROM stage_frame_segment WHERE stage_id = ? AND kind = ?"); ) {
          findStageFrameSegment.setString(1, frameSegmentKey);
          findStageFrameSegment.setString(2, inputFrameSegmentKey);

          try (ResultSet rows = findStageFrameSegment.executeQuery()) {
            segment =
                rows.next()
                    ? new StageInfoDao.Segment(
                        rows.getInt(1), rows.getInt(2), (Integer) rows.getObject(3))
                    : null;
          }
        }

        return segment;
      } catch (Exception failure) {
        throw new IllegalStateException(
            "\u8bfb stage_frame_segment \u5931\u8d25: "
                + frameSegmentKey
                + "/"
                + inputFrameSegmentKey,
            failure);
      }
    } else {
      return null;
    }
  }

  public static record Destination(String stageId, String sectorId, String gateId) {}

  public static record Segment(int lo, int hi, Integer opOverride) {
    public Segment(int number, int inputNumber) {
      this(number, inputNumber, null);
    }
  }

  private static float[] parseNpcScale(String scaleText) {
    double[] vec = SdbSectorReader.parseVec(scaleText);
    if (vec != null
        && vec.length == 3
        && Double.isFinite(vec[0])
        && Double.isFinite(vec[1])
        && Double.isFinite(vec[2])
        && vec[0] > 0.0
        && vec[1] > 0.0
        && vec[2] > 0.0) {
      return new float[] {(float) vec[0], (float) vec[1], (float) vec[2]};
    }

    return null;
  }

  private static float[] configuredNpcScale(Connection conn, String npcId) {
    if (npcId == null || npcId.isBlank()) {
      return null;
    }
    String sql =
        "SELECT Scale FROM ("
            + "SELECT Scale, 0 AS prio, row_id FROM Npc WHERE Id=? AND Scale IS NOT NULL AND Scale<>'' "
            + "UNION ALL "
            + "SELECT n.Scale, 1 AS prio, a.row_id FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId WHERE a.Id=? AND n.Scale IS NOT NULL AND n.Scale<>''"
            + ") ORDER BY prio, row_id LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, npcId);
      ps.setString(2, npcId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          float[] scale = parseNpcScale(rs.getString(1));
          if (scale != null) {
            return scale;
          }
        }
      }
    } catch (SQLException ignored) {
    }
    return null;
  }

  private static void appendWavePools(
      Connection connection, long identifier, WaveSpawner.WaveGroup localWaveGroup)
      throws SQLException {
    try (PreparedStatement findPopGroupInfo =
        connection.prepareStatement(
            "SELECT row_id,RateValue FROM PopGroupInfo WHERE _parent_table='AdditionalNpcPopInfo' AND _parent_row_id=? ORDER BY CAST(_ordinal AS INTEGER),row_id")) {
      findPopGroupInfo.setString(1, Long.toString(identifier));

      try (ResultSet currentRows = findPopGroupInfo.executeQuery()) {
        while (currentRows.next()) {
          ArrayList entries = new ArrayList();

          appendWavePoolNpcs(connection, currentRows, entries);

          if (!entries.isEmpty()) {
            localWaveGroup.pools.add(entries);
          }
        }
      }
    }
  }

  private static void appendWavePoolNpcs(
      Connection connection, ResultSet currentRows, ArrayList<WaveSpawner.WaveNpc> entries)
      throws SQLException {
    try (PreparedStatement findPopInfo =
        connection.prepareStatement(
            "SELECT NpcId,Position,Direction,DefaultActionId FROM PopInfo WHERE _parent_table='PopGroupInfo' AND _parent_row_id=? ORDER BY CAST(_ordinal AS INTEGER),row_id")) {
      findPopInfo.setString(1, Long.toString(currentRows.getLong(1)));

      try (ResultSet localRows = findPopInfo.executeQuery()) {
        while (localRows.next()) {
          entries.add(readWaveNpc(connection, currentRows, localRows));
        }
      }
    }
  }

  private static WaveSpawner.WaveNpc readWaveNpc(
      Connection connection, ResultSet currentRows, ResultSet localRows) throws SQLException {
    String text = localRows.getString(1);
    double[] amounts = SdbSectorReader.parseVec(localRows.getString(2));
    double[] currentAmounts = SdbSectorReader.parseVec(localRows.getString(3));
    if (amounts == null
        || amounts.length != 2
        || currentAmounts == null
        || currentAmounts.length != 3) {
      throw new IllegalStateException("Invalid wave geometry");
    }

    float[] floatArray = npcScale(connection, text);
    return new WaveSpawner.WaveNpc(
        text,
        (float) amounts[0],
        (float) amounts[1],
        (float) currentAmounts[0],
        (float) currentAmounts[1],
        (float) currentAmounts[2],
        currentRows.getDouble(2),
        localRows.getString(4),
        floatArray[0],
        floatArray[1],
        floatArray[2],
        WaveSpawner.hpOf(text));
  }
}
