// 【模块职责】提供奇雷诺斯骑士团 0x2359 领奖服务：结构化解析、跨赛季追溯、单事务实发与 0x08EA 推送。
// 【上游入口与下游输出】可挂载至 RankSystem 领奖入口，协作 TierTable、EligibilityGuard、LedgerStore 与 RewardInventory。
// 【线程模型与不变量】无状态服务配合 SQLite BEGIN IMMEDIATE 事务与 (character_id, season_key) 主键保证并发与跨重启幂等。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更解析协议、错误码或发奖事务后运行 L004KirenosRewardSecurityTest。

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
import java.util.Set;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.TradeModels;
import org.jfzr.expansion.l004.L004KirenosEligibilityGuard.ActiveCharacter;
import org.jfzr.expansion.l004.L004KirenosEligibilityGuard.ArchivedKirenosRank;
import org.jfzr.expansion.l004.L004KirenosRewardLedgerStore.LedgerEntry;
import org.jfzr.expansion.l004.L004KirenosTierTable.GrantedItemReceipt;
import org.jfzr.expansion.l004.L004KirenosTierTable.RewardItemSpec;
import org.jfzr.expansion.l004.L004KirenosTierTable.TierSpec;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 奇雷诺斯骑士团权威发奖服务：原版档位实发、跨赛季追溯、职业防篡改与并发/重启幂等。 */
public final class L004KirenosRewardService {
  private static final Logger log = LoggerFactory.getLogger(L004KirenosRewardService.class);

  public static final int OP_C2S_RECEIVE_KIRENOS_REWARD = 0x2359;
  public static final int OP_S2C_RECEIVE_KIRENOS_REWARD = 0xBEA6;
  public static final int OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO = 0x08EA;

  public static final int RESULT_OK = 0;
  public static final int RESULT_INVALID_REQUEST = 1;
  public static final int RESULT_INVALID_SEASON = 2;
  public static final int RESULT_INELIGIBLE = 3;
  public static final int RESULT_ALREADY_CLAIMED = 4;
  public static final int RESULT_ACCOUNT_RESTRICTED = 5;
  public static final int RESULT_CLASS_MISMATCH = 6;

  private static final int BUSY_RETRY_LIMIT = 25;
  private static final long BUSY_RETRY_MS = 15L;

  public record RewardRequest(String requestedSeasonKey, int requestedClassType, boolean malformed) {}

  public record ClaimOutcome(
      int resultCode,
      String seasonKey,
      int rank,
      String tierId,
      int knightsLevel,
      long goldGranted,
      List<GrantedItemReceipt> items,
      Packet syncKnightsPacket) {
    public boolean succeeded() {
      return resultCode == RESULT_OK;
    }

    static ClaimOutcome rejected(int code, String seasonKey) {
      return new ClaimOutcome(code, seasonKey, 0, "", 0, 0L, List.of(), null);
    }
  }

  private final Database database;
  private final L004KirenosRewardLedgerStore ledgerStore;

  public L004KirenosRewardService(Database database) {
    if (database == null) {
      throw new IllegalArgumentException("database must not be null");
    }
    this.database = database;
    this.ledgerStore = new L004KirenosRewardLedgerStore(database);
  }

  public L004KirenosRewardLedgerStore ledgerStore() {
    return ledgerStore;
  }

  /** 编码 0x2359 结构化领奖请求体（UTF-16LE 赛季串 + 可选 u32 职业枚举）。 */
  public static byte[] encodeRequest(String seasonKey, int classType) {
    PacketWriter writer = new PacketWriter();
    if (seasonKey == null || seasonKey.isEmpty()) {
      writer.u16(0);
    } else {
      byte[] utf16 = seasonKey.getBytes(StandardCharsets.UTF_16LE);
      writer.u16((utf16.length / 2) + 1);
      writer.bytes(utf16);
      writer.u16(0);
    }
    if (classType != 0) {
      writer.u32(Integer.toUnsignedLong(classType));
    }
    return writer.toByteArray();
  }

  /** 解析 0x2359 请求体：支持空体、仅赛季串、以及赛季串+职业枚举结构。 */
  public static RewardRequest parseRequest(byte[] body) {
    if (body == null || body.length == 0) {
      return new RewardRequest(null, 0, false);
    }
    if (body.length < 2) {
      return new RewardRequest(null, 0, true);
    }
    PacketReader reader = new PacketReader(body);
    int units = reader.u16();
    if (units * 2 > reader.remaining()) {
      return new RewardRequest(null, 0, true);
    }
    String seasonKey = readOptionalSeason(reader, units);
    int classType = 0;
    if (reader.remaining() == 4) {
      long rawClass = reader.u32();
      if (rawClass > Integer.MAX_VALUE) {
        return new RewardRequest(seasonKey, -1, true);
      }
      classType = (int) rawClass;
    } else if (reader.remaining() != 0) {
      return new RewardRequest(seasonKey, 0, true);
    }
    return new RewardRequest(seasonKey, classType, false);
  }

  /** 处理原始 0x2359 报文：执行领奖并向 packetSink 输出 0xBEA6 回包及成功时的 0x08EA 同步包。 */
  public ClaimOutcome handleReceiveReward(
      int characterId, byte[] body, Consumer<Packet> packetSink) {
    RewardRequest request = parseRequest(body);
    if (request.malformed()) {
      ClaimOutcome rejected = ClaimOutcome.rejected(RESULT_INVALID_REQUEST, "");
      emitPackets(rejected, packetSink);
      return rejected;
    }
    return claimReward(
        characterId, request.requestedSeasonKey(), request.requestedClassType(), packetSink);
  }

  /** 核心领奖入口：单事务原子校验、记账、实发奖励，并在提交成功后下发 0x08EA。 */
  public ClaimOutcome claimReward(
      int characterId,
      String requestedSeasonKey,
      int requestedClassType,
      Consumer<Packet> packetSink) {
    ClaimOutcome precheck = validateInputs(characterId, requestedSeasonKey, requestedClassType);
    if (precheck != null) {
      emitPackets(precheck, packetSink);
      return precheck;
    }
    ClaimOutcome outcome = executeAtomicClaim(characterId, requestedSeasonKey, requestedClassType);
    emitPackets(outcome, packetSink);
    return outcome;
  }

  private ClaimOutcome validateInputs(
      int characterId, String requestedSeasonKey, int requestedClassType) {
    if (characterId <= 0 || requestedClassType < 0) {
      return ClaimOutcome.rejected(RESULT_INVALID_REQUEST, "");
    }
    if (requestedSeasonKey != null && !requestedSeasonKey.isBlank()
        && !L004KirenosEligibilityGuard.isValidArchivedSeasonKey(requestedSeasonKey.trim())) {
      return ClaimOutcome.rejected(RESULT_INVALID_SEASON, requestedSeasonKey.trim());
    }
    return null;
  }

  private ClaimOutcome executeAtomicClaim(
      int characterId, String requestedSeasonKey, int requestedClassType) {
    try {
      ledgerStore.ensureSchema();
      return runImmediateWithRetry(
          conn -> claimInsideTxn(conn, characterId, requestedSeasonKey, requestedClassType));
    } catch (Exception failure) {
      throw new IllegalStateException("Failed to process L004 kirenos reward claim", failure);
    }
  }

  private ClaimOutcome claimInsideTxn(
      Connection conn, int characterId, String requestedSeasonKey, int requestedClassType)
      throws Exception {
    Optional<ActiveCharacter> activeOpt =
        L004KirenosEligibilityGuard.findActiveCharacter(conn, characterId);
    if (activeOpt.isEmpty()) {
      return ClaimOutcome.rejected(RESULT_ACCOUNT_RESTRICTED, "");
    }
    ActiveCharacter active = activeOpt.get();
    if (requestedClassType > 0 && requestedClassType != active.classType()) {
      return ClaimOutcome.rejected(RESULT_CLASS_MISMATCH, "");
    }
    SeasonResolution resolution = resolveTargetSeason(conn, characterId, requestedSeasonKey);
    if (resolution.errorCode() != RESULT_OK) {
      return ClaimOutcome.rejected(resolution.errorCode(), resolution.seasonKey());
    }
    return grantForSeason(conn, active, resolution.seasonKey());
  }

  private record SeasonResolution(int errorCode, String seasonKey) {}

  private SeasonResolution resolveTargetSeason(
      Connection conn, int characterId, String requestedSeasonKey) throws SQLException {
    if (requestedSeasonKey != null && !requestedSeasonKey.isBlank()) {
      return new SeasonResolution(RESULT_OK, requestedSeasonKey.trim());
    }
    List<String> eligible =
        L004KirenosEligibilityGuard.listEligibleArchivedSeasons(conn, characterId);
    if (eligible.isEmpty()) {
      return new SeasonResolution(RESULT_INELIGIBLE, "");
    }
    Set<String> claimed = ledgerStore.findClaimedSeasons(conn, characterId);
    for (String season : eligible) {
      if (!claimed.contains(season)) {
        return new SeasonResolution(RESULT_OK, season);
      }
    }
    return new SeasonResolution(RESULT_ALREADY_CLAIMED, eligible.get(eligible.size() - 1));
  }

  private ClaimOutcome grantForSeason(
      Connection conn, ActiveCharacter active, String seasonKey) throws Exception {
    int charId = active.characterId();
    Optional<ArchivedKirenosRank> rankOpt =
        L004KirenosEligibilityGuard.queryArchivedRank(conn, seasonKey, charId);
    if (rankOpt.isEmpty()) {
      return ClaimOutcome.rejected(RESULT_INELIGIBLE, seasonKey);
    }
    ArchivedKirenosRank rankInfo = rankOpt.get();
    Optional<TierSpec> tierOpt = L004KirenosTierTable.resolve(rankInfo.rank(), rankInfo.dps());
    if (tierOpt.isEmpty()) {
      return ClaimOutcome.rejected(RESULT_INELIGIBLE, seasonKey);
    }
    if (ledgerStore.isAlreadyClaimed(conn, charId, seasonKey)) {
      return ClaimOutcome.rejected(RESULT_ALREADY_CLAIMED, seasonKey);
    }
    return commitTierReward(conn, active, rankInfo, tierOpt.get());
  }

  private ClaimOutcome commitTierReward(
      Connection conn, ActiveCharacter active, ArchivedKirenosRank rankInfo, TierSpec tier)
      throws Exception {
    int charId = active.characterId();
    LedgerEntry pending = new LedgerEntry(
        charId, rankInfo.seasonKey(), tier.tierId(),
        tier.knightsLevel(), "{}", System.currentTimeMillis());
    if (!ledgerStore.tryInsertClaim(conn, pending)) {
      return ClaimOutcome.rejected(RESULT_ALREADY_CLAIMED, rankInfo.seasonKey());
    }
    List<GrantedItemReceipt> receipts = deliverTierItems(conn, charId, tier);
    TradeModels.adjustCharacterCurrency(conn, charId, "gold", tier.goldReward());
    String payloadJson = L004KirenosTierTable.toRewardPayloadJson(
        tier, rankInfo.rank(), rankInfo.dps(), active.classType(), tier.goldReward(), receipts);
    ledgerStore.updateRewardPayload(conn, charId, rankInfo.seasonKey(), payloadJson);
    Packet syncPacket = buildSyncKnightsPacket(tier.knightsLevel());
    return new ClaimOutcome(
        RESULT_OK, rankInfo.seasonKey(), rankInfo.rank(), tier.tierId(),
        tier.knightsLevel(), tier.goldReward(), List.copyOf(receipts), syncPacket);
  }

  private List<GrantedItemReceipt> deliverTierItems(
      Connection conn, int characterId, TierSpec tier) throws Exception {
    boolean canDeliverInventory = TradeModels.tableExists(conn, "character_inventory")
        && TradeModels.tableExists(conn, "ItemInfo")
        && TradeModels.tableExists(conn, "inventory_tab_map");
    List<GrantedItemReceipt> receipts = new ArrayList<>(tier.items().size());
    for (RewardItemSpec spec : tier.items()) {
      boolean delivered = false;
      if (canDeliverInventory && isItemRegistered(conn, spec.itemId())) {
        RewardInventory.give(conn, characterId, spec.itemId(), spec.quantity());
        delivered = true;
      } else {
        log.debug("L004 Kirenos item recorded as replayable receipt (catalog absent): {}",
            spec.itemId());
      }
      receipts.add(new GrantedItemReceipt(spec.itemId(), spec.quantity(), delivered));
    }
    return receipts;
  }

  private static boolean isItemRegistered(Connection conn, String itemId) throws SQLException {
    String sql = "SELECT 1 FROM ItemInfo i JOIN inventory_tab_map m ON m.code = i.InventoryTab "
        + "AND m.code <> 'PENDING' WHERE i.Id = ? LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setString(1, itemId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  public static Packet buildReplyPacket(int resultCode) {
    return P12BinaryWireCodec.encodeS2c(
        OP_S2C_RECEIVE_KIRENOS_REWARD, Map.of("Result", resultCode));
  }

  public static Packet buildSyncKnightsPacket(int knightsLevel) {
    return P12BinaryWireCodec.encodeS2c(
        OP_S2C_SYNC_KIRENOS_KNIGHTS_INFO, Map.of("KirenosKnightsLevel", knightsLevel));
  }

  private static void emitPackets(ClaimOutcome outcome, Consumer<Packet> packetSink) {
    if (packetSink == null) {
      return;
    }
    packetSink.accept(buildReplyPacket(outcome.resultCode()));
    if (outcome.succeeded() && outcome.syncKnightsPacket() != null) {
      packetSink.accept(outcome.syncKnightsPacket());
    }
  }

  private static String readOptionalSeason(PacketReader reader, int units) {
    if (units <= 0) {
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

  @FunctionalInterface
  private interface TxWork<T> {
    T run(Connection conn) throws Exception;
  }

  private <T> T runImmediateWithRetry(TxWork<T> work) throws Exception {
    for (int attempt = 1; ; attempt++) {
      try (Connection conn = database.open();
          WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
        T result = work.run(conn);
        tx.commit();
        return result;
      } catch (SQLException busy) {
        if (!isBusy(busy) || attempt >= BUSY_RETRY_LIMIT) {
          throw busy;
        }
        pauseRetry(attempt);
      }
    }
  }

  private static boolean isBusy(SQLException error) {
    int code = error.getErrorCode();
    if (code == 5 || code == 6) {
      return true;
    }
    String msg = error.getMessage();
    return msg != null && (msg.contains("SQLITE_BUSY") || msg.contains("database is locked"));
  }

  private static void pauseRetry(int attempt) {
    try {
      Thread.sleep(BUSY_RETRY_MS * Math.min(attempt, 5));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("Interrupted while waiting for SQLite write lock", interrupted);
    }
  }
}
