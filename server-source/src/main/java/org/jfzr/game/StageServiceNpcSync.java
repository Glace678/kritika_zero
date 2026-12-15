// 【模块职责】按副本当前状态发布服务 NPC 出生通知。
// 【上游入口与下游输出】GameHandler 或 StageSettlementSync 触发，使用房间及配置，发 0x6D54。
// 【线程模型与不变量】服务角色与房间关联；发布不生成怪物击杀、经验或奖励。
// 【安全修改指南（供人类与轻量 AI 阅读）】改出生点要核对当前 sector 配置及重复发布。

package org.jfzr.game;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.jfzr.data.dao.StageSettlementDao;
import org.jfzr.protocol.NpcClassifier;
import org.jfzr.protocol.NpcSpawnCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.SdbSectorReader;
import org.jfzr.session.Session;

public final class StageServiceNpcSync {

  private StageServiceNpcSync() {}

  public static void publish(GameContext gameContext, Session clientSession) {
    if (clientSession.characterId() > 0
        && !clientSession.villageEntry()
        && clientSession.dungeonRunId() != null) {
      StageSettlementDao.Run run =
          new StageSettlementDao(gameContext.database())
              .find((long) clientSession.characterId(), clientSession.dungeonRunId());
      if (run != null && run.chosenIndex() != null) {
        String serviceNpcKey =
            clientSession.characterId()
                + ":"
                + clientSession.dungeonRunId()
                + ":"
                + clientSession.combatSector();
        if (!serviceNpcKey.equals(clientSession.lastServiceNpcKey())) {
          publishSettledNpc(gameContext, clientSession, serviceNpcKey);
        }
      }
    }
  }

  private static void publishSettledNpc(
      GameContext gameContext, Session clientSession, String serviceNpcKey) {
    try {
      try (Connection connection = gameContext.database().open();
          PreparedStatement findSector =
              connection.prepareStatement(
                  "SELECT"
                      + " COALESCE(NULLIF(s.OverrideQuickServiceNpcPosition,''),"
                      + "t.QuickServiceNpcPosition),s.SectorCenterPosition"
                      + " FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND"
                      + " s._parent_row_id=CAST(t.row_id AS TEXT) WHERE t.Id=? AND s.Id=? ORDER BY"
                      + " t.row_id,s.row_id LIMIT 1"); ) {
        findSector.setString(1, clientSession.currentStage());
        findSector.setString(2, clientSession.combatSector());

        try (ResultSet rows = findSector.executeQuery()) {
          if (!rows.next()) {
            throw new IllegalStateException("Missing settlement sector");
          }

          double[] position = readServicePosition(rows, clientSession.currentStage());

          String optionalSetting =
              gameContext.stageInfos().optionalSetting("stage.quick_service_npc");
          if (optionalSetting == null || optionalSetting.isBlank()) {
            return;
          }

          NpcClassifier.markQuestNpcs(List.of(optionalSetting));
          int nextWaveSerial = clientSession.stageRoom().combat().nextWaveSerial();
          NpcSpawnCodec.CreateNpc createNpc =
              NpcSpawnCodec.wave(
                  optionalSetting,
                  "",
                  nextWaveSerial,
                  clientSession.playerSerial(),
                  (float) position[0],
                  (float) position[1],
                  0.0F,
                  0.0F,
                  1.0F,
                  1L,
                  1.0F,
                  1.0F,
                  1.0F);
          clientSession.questNpc(nextWaveSerial, optionalSetting);
          gameContext.sendPacket(clientSession, new Packet(27988, NpcSpawnCodec.encode(createNpc)));
          clientSession.lastServiceNpcKey(serviceNpcKey);
        }
      }
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Read settlement service NPC failed", sqlFailure);
    }
  }

  private static double[] readServicePosition(ResultSet rows, String stageId) throws SQLException {
    double[] position = SdbSectorReader.parseVec(rows.getString(1));
    if (position == null || position.length != 2) {
      double[] currentAmounts = SdbSectorReader.parseVec(rows.getString(2));
      if (currentAmounts == null || currentAmounts.length != 3) {
        throw new IllegalStateException("Missing service NPC geometry: " + stageId);
      }

      position = new double[] {currentAmounts[0], currentAmounts[2]};
    }
    return position;
  }
}
