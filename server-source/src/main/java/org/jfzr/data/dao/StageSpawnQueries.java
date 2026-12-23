// 【模块职责】读取普通、精英与首领刷怪点、路线和波次
// 【上游入口与下游输出】StageInfoDao 向本类传入数据库、波次视图和关卡规则查询。
// 【线程模型与不变量】不更改掉落表、NPC 顺序或阶段；按调用边界读取。
// 【安全修改指南（供人类与轻量 AI 阅读）】核对选择首领、空波次和跨扇区路线，不改原有地图。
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
import org.jfzr.world.stage.StageGraph;
import org.jfzr.world.stage.StagePortals;
import org.jfzr.data.dao.StageInfoDao.Destination;
import org.jfzr.data.dao.StageInfoDao.Segment;

final class StageSpawnQueries {
  private final Database db;
  private final WaveSpawner.View waveView;
  private final StageRuleQueries rules;

  StageSpawnQueries(Database db, WaveSpawner.View waveView, StageRuleQueries rules) {
    this.db = db;
    this.waveView = waveView;
    this.rules = rules;
  }

  private volatile java.util.Set<String> bossIds;

  float[] spawn(StageInfoDao.Destination inputDestination) {
    var stage = waveView.catalog().stage(inputDestination.stageId());
    if (stage != null) {
      var sector = stage.sectors().get(inputDestination.sectorId());
      if (sector == null) {
        throw new IllegalArgumentException("Unknown portal sector: " + inputDestination);
      }
      return StagePortals.spawn(
          sector, inputDestination.gateId(), Double.parseDouble(rules.setting("warp_spawn_margin")));
    }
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

          double doubleValue = Double.parseDouble(rules.setting("warp_spawn_margin"));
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

  StageInfoDao.Segment sectorSegment(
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

  List<String> baseNpcs(String baseNpcsKey, String inputBaseNpcsKey) {
    var stage = waveView.catalog().stage(baseNpcsKey);
    if (stage != null) {
      var area = stage.sectors().get(inputBaseNpcsKey);
      return area == null ? List.of() : area.initial().stream().map(StageGraph.Population::npc).toList();
    }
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

  boolean bossSector(String bossSectorKey, String inputBossSectorKey) {
    var stage = waveView.catalog().stage(bossSectorKey);
    if (stage != null) {
      var sector = stage.sectors().get(inputBossSectorKey);
      return sector != null && sector.boss();
    }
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

  boolean bossNpc(String id) {
    if (id == null) {
      return false;
    }

    var ids = bossIds;
    if (ids == null) {
      synchronized (this) {
        if ((ids = bossIds) == null) {
          var loaded = new java.util.HashSet<String>();
          try (Connection connection = db.open()) {
            boolean hasNamed = StageStartPositions.hasTable(connection, "NamedNpc");
            String sql = hasNamed
                ? "SELECT Id FROM Npc WHERE upper(Rank)='BOSS' AND Id IS NOT NULL UNION ALL SELECT Id FROM NamedNpc WHERE upper(Rank)='BOSS' AND Id IS NOT NULL"
                : "SELECT Id FROM Npc WHERE upper(Rank)='BOSS' AND Id IS NOT NULL";
            try (PreparedStatement findNpc = connection.prepareStatement(sql);
                ResultSet rows = findNpc.executeQuery()) {
              while (rows.next()) {
                loaded.add(rows.getString(1));
              }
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

  boolean bossNpc(String bossNpcKey, String inputBossNpcKey, String localBossNpcKey) {
    var stage = waveView.catalog().stage(bossNpcKey);
    if (stage != null) {
      var sector = stage.sectors().get(inputBossNpcKey);
      if (sector == null || !bossNpc(localBossNpcKey)) {
        return false;
      }
      for (var trigger : sector.triggers().values()) {
        if (localBossNpcKey.equals(trigger.condition().destroyed())
            && trigger.pools().stream().flatMap(pool -> pool.population().stream())
                .anyMatch(pop -> bossNpc(pop.npc()))) {
          return false;
        }
      }
      return true;
    }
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

  WaveSpawner.WaveGroup waveGroup(String stage, String sector, int group) {
    return waveGroup(stage, sector, group, 0);
  }

  WaveSpawner.WaveGroup waveGroup(String stage, String sector, int group, int info) {
    return waveView.group(stage, sector, group, info);
  }

  String nextStage(String nextStageKey) {
    if (nextStageKey == null || nextStageKey.isBlank()) {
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

  List<String> sectors(String sectorsKey) {
    var stage = waveView.catalog().stage(sectorsKey);
    if (stage != null) {
      return List.copyOf(stage.sectors().keySet());
    }
    ArrayList<String> entries = new ArrayList<>();
    if (sectorsKey == null || sectorsKey.isBlank()) {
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

  String startingSector(String startingSectorKey) {
    var stage = waveView.catalog().stage(startingSectorKey);
    if (stage != null) {
      return stage.start();
    }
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

  String firstPlayableStage() {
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

  StageInfoDao.Segment frameSegment(String frameSegmentKey, String inputFrameSegmentKey) {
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
}
