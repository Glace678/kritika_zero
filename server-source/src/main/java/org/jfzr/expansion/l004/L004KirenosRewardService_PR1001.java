/* 【模块职责】权威处理奇雷诺斯领奖请求(0x2359/0x9914)，执行资格守卫、跨赛季追溯、原子实发与 0x08EA 同步。
 * 【上游入口与下游输出】供扩展接线层调用；读写 l004_kirenos_reward_ledger、角色金币/背包并下发 0x08EA。
 * 【线程模型与不变量】无状态服务实例；单事务写账本与资产，仅提交成功后推 0x08EA，忽略客户端伪造职业枚举。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更请求解析、事务重放或同步包后跑 L004KirenosRewardSecurityTest_PR1001。
 */

package org.jfzr.expansion.l004;

import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l004.L004KirenosEligibilityGuard_PR1001.ActiveCharacter;
import org.jfzr.expansion.l004.L004KirenosEligibilityGuard_PR1001.SeasonParticipation;
import org.jfzr.expansion.l004.L004KirenosRewardLedgerStore_PR1001.LedgerEntry;
import org.jfzr.expansion.l004.L004KirenosTierTable_PR1001.DeliveryRecord;
import org.jfzr.expansion.l004.L004KirenosTierTable_PR1001.RewardItem;
import org.jfzr.expansion.l004.L004KirenosTierTable_PR1001.TierSpec;
import org.jfzr.feature.FeatureDb;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;

/** Authoritative Kirenos Knights season reward claim service with atomic ledger & 0x08EA push. */
public final class L004KirenosRewardService_PR1001 {
  public static final int OP_C2S_RECEIVE_KIRENOS_REWARD = 0x2359;
  public static final int OP_C2S_LEGACY_KIRENOS_REWARD = 0x9914;
  public static final int OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO = 0x08EA;

  public static final int RESULT_OK = 0;
  public static final int RESULT_INVALID_CHARACTER = 1;
  public static final int RESULT_INVALID_SEASON = 2;
  public static final int RESULT_NOT_ELIGIBLE = 3;
  public static final int RESULT_ALREADY_CLAIMED = 4;
  public static final int RESULT_CLASS_MISMATCH = 5;

  private static final int MAX_BUSY_RETRIES = 12;

  public record ParsedRequest(boolean valid, String seasonKey, Integer classType) {}

  public record ClaimOutcome(
      int resultCode,
      String seasonKey,
      int rank,
      TierSpec tier,
      int knightsLevel,
      long goldGranted,
      long newGoldBalance,
      List<FeatureDb.InventoryChange> inventoryChanges,
      Packet syncKnightsPacket) {
    public boolean succeeded() {
      return resultCode == RESULT_OK;
    }

    static ClaimOutcome rejected(int code) {
      return new ClaimOutcome(code, null, 0, null, 0, 0L, 0L, List.of(), null);
    }
  }

  private record TargetSeason(SeasonParticipation participation, TierSpec tier) {}

  private final Database database;

  public L004KirenosRewardService_PR1001(Database database) {
    if (database == null) {
      throw new IllegalArgumentException("Database must not be null");
    }
    this.database = database;
  }

  /** Encodes a structured 0x2359 request body: UTF-16LE season (u16 units) + optional i32 classType. */
  public static byte[] encodeRequest(String seasonKey, Integer classType) {
    PacketWriter writer = new PacketWriter();
    if (seasonKey == null || seasonKey.isEmpty()) {
      writer.u16(0);
    } else {
      byte[] raw = (seasonKey + "\0").getBytes(StandardCharsets.UTF_16LE);
      writer.u16(raw.length / 2);
      writer.bytes(raw);
    }
    if (classType != null) {
      writer.u32(Integer.toUnsignedLong(classType));
    }
    return writer.toByteArray();
  }

  /** Parses structured seasonKey + optional classType from 0x2359 / 0x9914 request payload. */
  public static ParsedRequest parseRequest(byte[] body) {
    if (body == null || body.length == 0) {
      return new ParsedRequest(true, null, null);
    }
    if (body.length < 2) {
      return new ParsedRequest(false, null, null);
    }
    PacketReader reader = new PacketReader(body);
    int units = reader.u16();
    if (units * 2 > reader.remaining()) {
      return new ParsedRequest(false, null, null);
    }
    String season = decodeWstr(reader, units);
    if (reader.remaining() == 0) {
      return new ParsedRequest(true, season, null);
    }
    if (reader.remaining() == 4) {
      return new ParsedRequest(true, season, (int) reader.u32());
    }
    return new ParsedRequest(false, null, null);
  }

  /** Claims one archived Kirenos season reward atomically and emits 0x08EA on commit. */
  public ClaimOutcome claimReward(long characterId, byte[] requestBody, Consumer<Packet> sink) {
    if (characterId <= 0L) {
      return ClaimOutcome.rejected(RESULT_INVALID_CHARACTER);
    }
    ParsedRequest req = parseRequest(requestBody);
    if (!req.valid()) {
      return ClaimOutcome.rejected(RESULT_INVALID_SEASON);
    }
    if (req.seasonKey() != null
        && !L004KirenosEligibilityGuard_PR1001.isValidArchivedSeasonKey(req.seasonKey())) {
      return ClaimOutcome.rejected(RESULT_INVALID_SEASON);
    }
    ensureLedgerReady();
    ClaimOutcome outcome = executeWithBusyRetry(characterId, req);
    if (outcome.succeeded() && outcome.syncKnightsPacket() != null && sink != null) {
      sink.accept(outcome.syncKnightsPacket());
    }
    return outcome;
  }

  private void ensureLedgerReady() {
    try {
      L004KirenosRewardLedgerStore_PR1001.ensureSchema(database);
    } catch (SQLException failure) {
      throw new IllegalStateException("Failed to initialize l004_kirenos_reward_ledger", failure);
    }
  }

  private ClaimOutcome executeWithBusyRetry(long characterId, ParsedRequest req) {
    for (int attempt = 0; attempt < MAX_BUSY_RETRIES; attempt++) {
      try {
        return claimInsideTransaction(characterId, req);
      } catch (SQLException failure) {
        if (!isSqliteBusy(failure) || attempt == MAX_BUSY_RETRIES - 1) {
          throw new IllegalStateException("Failed to execute Kirenos reward transaction", failure);
        }
        sleepBackoff(attempt);
      } catch (Exception failure) {
        throw new IllegalStateException("Failed to grant Kirenos season reward", failure);
      }
    }
    return ClaimOutcome.rejected(RESULT_ALREADY_CLAIMED);
  }

  private ClaimOutcome claimInsideTransaction(long characterId, ParsedRequest req)
      throws Exception {
    try (Connection conn = database.open();
        WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      Optional<ActiveCharacter> activeOpt =
          L004KirenosEligibilityGuard_PR1001.verifyActiveCharacter(conn, characterId);
      if (activeOpt.isEmpty()) {
        return ClaimOutcome.rejected(RESULT_INVALID_CHARACTER);
      }
      ActiveCharacter active = activeOpt.get();
      if (req.classType() != null && req.classType() != active.classType()) {
        return ClaimOutcome.rejected(RESULT_CLASS_MISMATCH);
      }
      TargetResolution resolution = resolveTarget(conn, characterId, req.seasonKey());
      if (resolution.target() == null) {
        return ClaimOutcome.rejected(resolution.errorCode());
      }
      ClaimOutcome committed = grantAndRecord(conn, active, resolution.target());
      if (committed.succeeded()) {
        tx.commit();
      }
      return committed;
    }
  }

  private record TargetResolution(TargetSeason target, int errorCode) {}

  private TargetResolution resolveTarget(
      Connection conn, long characterId, String requestedSeason) throws SQLException {
    if (requestedSeason != null) {
      return resolveExplicitSeason(conn, characterId, requestedSeason);
    }
    return resolveEarliestUnclaimedSeason(conn, characterId);
  }

  private TargetResolution resolveExplicitSeason(
      Connection conn, long characterId, String seasonKey) throws SQLException {
    Optional<SeasonParticipation> partOpt =
        L004KirenosEligibilityGuard_PR1001.querySeasonParticipation(conn, seasonKey, characterId);
    if (partOpt.isEmpty()) {
      return new TargetResolution(null, RESULT_NOT_ELIGIBLE);
    }
    SeasonParticipation part = partOpt.get();
    Optional<TierSpec> tierOpt = L004KirenosTierTable_PR1001.resolve(part.rank(), part.dps());
    if (tierOpt.isEmpty()) {
      return new TargetResolution(null, RESULT_NOT_ELIGIBLE);
    }
    if (L004KirenosRewardLedgerStore_PR1001.isClaimedInEitherLedger(conn, characterId, seasonKey)) {
      return new TargetResolution(null, RESULT_ALREADY_CLAIMED);
    }
    return new TargetResolution(new TargetSeason(part, tierOpt.get()), RESULT_OK);
  }

  private TargetResolution resolveEarliestUnclaimedSeason(Connection conn, long characterId)
      throws SQLException {
    List<SeasonParticipation> seasons =
        L004KirenosEligibilityGuard_PR1001.listEligibleArchivedSeasons(conn, characterId);
    boolean foundAnyTieredSeason = false;
    for (SeasonParticipation part : seasons) {
      Optional<TierSpec> tierOpt = L004KirenosTierTable_PR1001.resolve(part.rank(), part.dps());
      if (tierOpt.isEmpty()) {
        continue;
      }
      foundAnyTieredSeason = true;
      if (!L004KirenosRewardLedgerStore_PR1001.isClaimedInEitherLedger(
          conn, characterId, part.seasonKey())) {
        return new TargetResolution(new TargetSeason(part, tierOpt.get()), RESULT_OK);
      }
    }
    int code = foundAnyTieredSeason ? RESULT_ALREADY_CLAIMED : RESULT_NOT_ELIGIBLE;
    return new TargetResolution(null, code);
  }

  private ClaimOutcome grantAndRecord(
      Connection conn, ActiveCharacter active, TargetSeason target) throws Exception {
    SeasonParticipation part = target.participation();
    TierSpec tier = target.tier();
    List<FeatureDb.InventoryChange> invChanges = new ArrayList<>();
    List<DeliveryRecord> deliveries = grantItems(conn, active.characterId(), tier, invChanges);
    String payloadJson =
        L004KirenosTierTable_PR1001.toPayloadJson(
            tier, part.rank(), part.dps(), active.classType(), deliveries);
    LedgerEntry entry =
        new LedgerEntry(
            active.characterId(),
            part.seasonKey(),
            tier.tierId(),
            tier.knightsLevel(),
            payloadJson,
            System.currentTimeMillis());
    if (!L004KirenosRewardLedgerStore_PR1001.tryInsertClaim(conn, entry)) {
      return ClaimOutcome.rejected(RESULT_ALREADY_CLAIMED);
    }
    long newGold = addGold(conn, active.characterId(), tier.goldReward());
    Packet syncPacket =
        P12BinaryWireCodec.encodeS2c(
            OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO,
            Map.of("KirenosKnightsLevel", (long) tier.knightsLevel()));
    return new ClaimOutcome(
        RESULT_OK,
        part.seasonKey(),
        part.rank(),
        tier,
        tier.knightsLevel(),
        tier.goldReward(),
        newGold,
        List.copyOf(invChanges),
        syncPacket);
  }

  private List<DeliveryRecord> grantItems(
      Connection conn,
      long characterId,
      TierSpec tier,
      List<FeatureDb.InventoryChange> changesOut) throws Exception {
    List<DeliveryRecord> records = new ArrayList<>(tier.items().size());
    boolean catalogReady = hasInventoryCatalog(conn);
    for (RewardItem item : tier.items()) {
      if (catalogReady && isItemUsable(conn, item.itemId())) {
        changesOut.addAll(RewardInventory.give(conn, characterId, item.itemId(), item.count()));
        records.add(new DeliveryRecord(item.itemId(), item.count(), "INVENTORY"));
      } else {
        records.add(new DeliveryRecord(item.itemId(), item.count(), "RECEIPT_PENDING_CATALOG"));
      }
    }
    return records;
  }

  private static boolean hasInventoryCatalog(Connection conn) throws SQLException {
    return TradeModels.tableExists(conn, "ItemInfo")
        && TradeModels.tableExists(conn, "inventory_tab_map")
        && TradeModels.tableExists(conn, "character_inventory")
        && TradeModels.tableExists(conn, "InventoryExtendLevelInfo")
        && TradeModels.columnExists(conn, "game_character", "level");
  }

  private static boolean isItemUsable(Connection conn, String itemId) throws SQLException {
    String sql =
        "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code = i.InventoryTab "
            + "AND m.code <> 'PENDING' WHERE i.Id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static long addGold(Connection conn, long characterId, long delta) throws SQLException {
    if (!TradeModels.columnExists(conn, "game_character", "gold")) {
      return delta;
    }
    long current = readGold(conn, characterId);
    long next = Math.addExact(current, delta);
    if (next < 0L || next > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("Gold overflow during Kirenos reward grant");
    }
    try (PreparedStatement ps =
        conn.prepareStatement("UPDATE game_character SET gold = ? WHERE id = ?")) {
      ps.setLong(1, next);
      ps.setLong(2, characterId);
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Character gold update failed for id=" + characterId);
      }
    }
    return next;
  }

  private static long readGold(Connection conn, long characterId) throws SQLException {
    try (PreparedStatement ps =
        conn.prepareStatement("SELECT gold FROM game_character WHERE id = ?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalStateException("Unknown character for gold read: " + characterId);
        }
        return rs.getLong(1);
      }
    }
  }

  private static String decodeWstr(PacketReader reader, int units) {
    if (units == 0) {
      return null;
    }
    byte[] raw = reader.bytes(units * 2);
    int len = raw.length;
    if (len >= 2 && raw[len - 1] == 0 && raw[len - 2] == 0) {
      len -= 2;
    }
    String text = new String(raw, 0, len, StandardCharsets.UTF_16LE).trim();
    return text.isEmpty() ? null : text;
  }

  private static boolean isSqliteBusy(SQLException failure) {
    String msg = failure.getMessage();
    return msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"));
  }

  private static void sleepBackoff(int attempt) {
    try {
      Thread.sleep(10L + (attempt * 10L));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for SQLite write lock", interrupted);
    }
  }
}
