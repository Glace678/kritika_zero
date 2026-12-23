// 【模块职责】处理正常升级奖励的领取和等级查询。
// 【上游入口与下游输出】Phase8GameplayRouter 调用，先沿用既有发奖事务，再返回已领取明细。
// 【线程模型与不变量】同一角色同一奖励仍以数据库记录为准，不修改奖励数量。
// 【安全修改指南（供人类与轻量 AI 阅读）】用空记录、首次达级和已领取后的普通二次查询验证，不改客户端协议。

package org.jfzr.feature;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.RoleProtocolDefaults;

final class LevelRewardActions {
  private LevelRewardActions() {}

  static void handleLevelUpDaily(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    NativeRequestEnvelope.payload(packet, 0, 0);
    String dayKey = java.time.LocalDate.now(ZoneOffset.UTC).toString();
    ProgressionRewardGrantor.grantDailyLevelUpReward(
        ctx.database(), clientSession.characterId(), dayKey);
    long nowTicks = RoleProtocolDefaults.micros(LocalDateTime.now(ZoneOffset.UTC));
    ctx.sendPacket(clientSession, Phase8GameplayRouter.levelUpDailyReply(nowTicks, 0));
  }

  static void handleLevelUpPoint(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    NativeRequestEnvelope.payload(packet, 0, 0);
    int milestone = Math.max(10, resolveLevel(ctx.database(), clientSession.characterId()) * 10);
    ProgressionRewardGrantor.grantLevelPointReward(
        ctx.database(), clientSession.characterId(), milestone);
    ctx.sendPacket(clientSession, Phase8GameplayRouter.levelUpPointReply(0));
  }

  private static int resolveLevel(Database db, long owner) throws SQLException {
    try (var connection = db.open();
        var ps =
            connection.prepareStatement(
                "SELECT level FROM game_character WHERE id=? AND delete_at IS NULL")) {
      ps.setLong(1, owner);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? Math.max(1, rs.getInt(1)) : 1;
      }
    }
  }

  static void handleLevelUpReward(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 4, 4));
    int level = (int) packetReader.u32();
    if (level < 1 || level > 100) {
      throw new IllegalArgumentException("Invalid reward level");
    }

    long owner = clientSession.characterId();
    var claimedLevels = claimLevelReward(ctx.database(), owner, level);
    ctx.sendPacket(clientSession, Phase8GameplayRouter.levelUpRewardReply(claimedLevels, 0));
  }

  static List<Integer> claimLevelReward(Database db, long owner, int level)
      throws Exception {
    ProgressionRewardGrantor.grantLevelReward(db, owner, level);
    try (var connection = db.open();
        var txn = new WriteTxn(connection)) {
      ProgressionSchema.ensureSchema(connection);
      ProgressionSchema.exec(
          connection,
          "INSERT INTO p8_levelup_reward(character_id,reward_level,claimed_at) VALUES(?,?,unixepoch()) ON CONFLICT DO NOTHING",
          owner,
          level);
      txn.commit();
    }
    return ProgressionRewardGrantor.claimedLevelRewards(db, owner);
  }
}
