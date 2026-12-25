// 【模块职责】按副本当前状态发布服务 NPC 出生通知。
// 【上游入口与下游输出】GameHandler 或 StageSettlementSync 触发，使用房间及配置，发 0x6D54。
// 【线程模型与不变量】服务角色与房间关联；发布不生成怪物击杀、经验或奖励。
// 【安全修改指南（供人类与轻量 AI 阅读）】改出生点要核对当前 sector 配置及重复发布。

package org.jfzr.game;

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

  public static void publish(GameContext game, Session player) {
    if (player.characterId() <= 0 || player.villageEntry() || player.dungeonRunId() == null) {
      return;
    }
    var run = new StageSettlementDao(game.database()).find(player.characterId(), player.dungeonRunId());
    if (run == null || run.chosenIndex() == null) {
      return;
    }
    String key = player.characterId() + ":" + player.dungeonRunId() + ":" + player.combatSector();
    if (key.equals(player.lastServiceNpcKey())) {
      return;
    }
    var point = settledPosition(game.database(), player.currentStage(), player.combatSector());
    String npc = game.stageInfos().optionalSetting("stage.quick_service_npc");
    if (npc == null || npc.isBlank()) {
      return;
    }
    NpcClassifier.markQuestNpcs(game.database(), List.of(npc));
    int serial = player.stageRoom().combat().nextWaveSerial();
    var actor = NpcSpawnCodec.wave(npc, "", serial, player.playerSerial(),
        (float) point[0], (float) point[1], 0, 0, 1, 1, 1, 1, 1);
    player.questNpc(serial, npc);
    game.sendPacket(player, new Packet(27988, NpcSpawnCodec.encode(actor)));
    player.lastServiceNpcKey(key);
  }

  private static double[] settledPosition(org.jfzr.data.Database db, String stage, String sector) {
    String sql = """
        SELECT COALESCE(NULLIF(s.OverrideQuickServiceNpcPosition,''),t.QuickServiceNpcPosition),s.SectorCenterPosition
        FROM Sector s JOIN StageInfo t ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT)
        WHERE t.Id=? AND s.Id=? ORDER BY t.row_id,s.row_id LIMIT 1
        """;
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setString(1, stage);
      query.setString(2, sector);
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalStateException("Missing settlement sector");
        }
        return readServicePosition(rows, stage);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read settlement service NPC failed", failure);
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
