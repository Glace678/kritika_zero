// 【模块职责】处理正常升级奖励的领取和等级查询。
// 【上游入口与下游输出】Phase8GameplayRouter 调用，先沿用既有发奖事务，再返回已领取明细。
// 【线程模型与不变量】同一角色同一奖励仍以数据库记录为准，不修改奖励数量。
// 【安全修改指南（供人类与轻量 AI 阅读）】用空记录、首次达级和已领取后的普通二次查询验证，不改客户端协议。

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.NativeRequestEnvelope;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.RoleProtocolDefaults;
import org.jfzr.session.Session;

public final class LevelRewardActions {
  private static final int RESULT_OK = 0;
  private static final int RESULT_DUPLICATE = 1;
  private static final int MIN_CLAIMABLE_LEVEL = 2;
  private static final int MAX_CLAIMABLE_LEVEL = 100;

  public record DailyClaim(
      int resultCode, long ticks, String businessDay, ProgressionRewardGrantor.GrantResult grant) {}

  public record PointClaim(int resultCode, ProgressionRewardGrantor.GrantResult grant) {}

  public record LevelClaim(
      int resultCode, List<Integer> claimedLevels, ProgressionRewardGrantor.GrantResult grant) {}

  private LevelRewardActions() {}

  static void handleLevelUpDaily(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    NativeRequestEnvelope.payload(packet, 0, 0);
    DailyClaim claim;
    try {
      claim = claimDailyLevelUp(ctx.database(), clientSession.characterId(), Instant.now());
    } catch (RewardInventory.Full full) {
      throw new IllegalArgumentException("Inventory full", full);
    }
    if (claim.grant().newlyClaimed()) {
      syncGrantedAssets(ctx, clientSession, claim.grant());
    }
    ctx.sendPacket(
        clientSession, Phase8GameplayRouter.levelUpDailyReply(claim.ticks(), claim.resultCode()));
  }

  public static DailyClaim claimDailyLevelUp(Database db, long owner, Instant now)
      throws Exception {
    String dayKey = DailyGrants.businessDay(now).toString();
    ProgressionRewardGrantor.GrantResult grant =
        ProgressionRewardGrantor.grantDailyLevelUpReward(db, owner, dayKey);
    if (!grant.newlyClaimed()) {
      return new DailyClaim(RESULT_DUPLICATE, 0L, dayKey, grant);
    }
    long ticks = RoleProtocolDefaults.micros(LocalDateTime.ofInstant(now, ZoneOffset.UTC));
    return new DailyClaim(RESULT_OK, ticks, dayKey, grant);
  }

  static void handleLevelUpPoint(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    NativeRequestEnvelope.payload(packet, 0, 0);
    PointClaim claim;
    try {
      claim = claimLevelUpPoint(ctx.database(), clientSession.characterId());
    } catch (RewardInventory.Full full) {
      throw new IllegalArgumentException("Inventory full", full);
    }
    if (claim.grant().newlyClaimed()) {
      syncGrantedAssets(ctx, clientSession, claim.grant());
    }
    ctx.sendPacket(clientSession, Phase8GameplayRouter.levelUpPointReply(claim.resultCode()));
  }

  public static PointClaim claimLevelUpPoint(Database db, long owner) throws Exception {
    ProgressionRewardGrantor.GrantResult grant =
        ProgressionRewardGrantor.grantNextLevelPointReward(db, owner);
    int code = grant.newlyClaimed() ? RESULT_OK : RESULT_DUPLICATE;
    return new PointClaim(code, grant);
  }

  static void handleLevelUpReward(GameContext ctx, Session clientSession, Packet packet)
      throws Exception {
    var packetReader = new PacketReader(NativeRequestEnvelope.payload(packet, 4, 4));
    int level = (int) packetReader.u32();
    if (level < MIN_CLAIMABLE_LEVEL || level > MAX_CLAIMABLE_LEVEL) {
      throw new IllegalArgumentException("Invalid reward level");
    }

    long owner = clientSession.characterId();
    LevelClaim claim;
    try {
      claim = claimLevelRewardAtomic(ctx.database(), owner, level);
    } catch (RewardInventory.Full full) {
      throw new IllegalArgumentException("Inventory full", full);
    }
    if (claim.grant().newlyClaimed()) {
      syncGrantedAssets(ctx, clientSession, claim.grant());
    }
    ctx.sendPacket(
        clientSession,
        Phase8GameplayRouter.levelUpRewardReply(claim.claimedLevels(), claim.resultCode()));
  }

  static List<Integer> claimLevelReward(Database db, long owner, int level) throws Exception {
    return claimLevelRewardAtomic(db, owner, level).claimedLevels();
  }

  public static LevelClaim claimLevelRewardAtomic(Database db, long owner, int level)
      throws Exception {
    if (owner <= 0 || level < MIN_CLAIMABLE_LEVEL || level > MAX_CLAIMABLE_LEVEL) {
      throw new IllegalArgumentException("Invalid reward level");
    }
    try (var connection = db.open();
        var txn = WriteTxn.withFiveSecondWait(connection)) {
      ProgressionRewardGrantor.ensureSchema(connection);
      ProgressionSchema.ensureSchema(connection);
      ProgressionRewardGrantor.GrantResult grant = claimLevelInTxn(connection, owner, level);
      List<Integer> claimedLevels = ProgressionRewardGrantor.claimedLevelRewards(connection, owner);
      txn.commit();
      int code = grant.newlyClaimed() ? RESULT_OK : RESULT_DUPLICATE;
      return new LevelClaim(code, claimedLevels, grant);
    }
  }

  private static ProgressionRewardGrantor.GrantResult claimLevelInTxn(
      Connection connection, long owner, int level) throws Exception {
    if (hasLegacyLevelReward(connection, owner, level)) {
      return ProgressionRewardGrantor.alreadyClaimedLevelReward(connection, owner, level);
    }
    ProgressionRewardGrantor.GrantResult grant =
        ProgressionRewardGrantor.grantLevelReward(connection, owner, level);
    if (grant.newlyClaimed()) {
      int inserted =
          ProgressionSchema.exec(
              connection,
              "INSERT OR IGNORE INTO p8_levelup_reward(character_id,reward_level,claimed_at) VALUES(?,?,?)",
              owner,
              level,
              System.currentTimeMillis() / 1000L);
      if (inserted != 1) {
        throw new SQLException("p8_levelup_reward was not persisted");
      }
    }
    return grant;
  }

  private static boolean hasLegacyLevelReward(Connection connection, long owner, int level)
      throws SQLException {
    String sql = "SELECT 1 FROM p8_levelup_reward WHERE character_id=? AND reward_level=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, owner);
      ps.setInt(2, level);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void syncGrantedAssets(
      GameContext ctx, Session clientSession, ProgressionRewardGrantor.GrantResult result) {
    for (var item : result.items()) {
      ctx.sendPacket(clientSession, new Packet(60812, BackpackSender.buildAcquired(item)));
    }
    if (result.goldGranted() > 0L) {
      GoldSender.send(ctx, clientSession, result.newGoldBalance());
    }
  }
}
