/* 【模块职责】处理 0xC5DB 激活竞猜列表查询并编码 0x5C6E 动态赔率回包及 0x00A7 领奖状态通知帧。
 * 【上游入口与下游输出】供路由层与生命周期引擎调用，只读查询 P12WaveStateDao，经 P12BinaryWireCodec 输出 S2C 帧。
 * 【线程模型与不变量】无共享可变状态；严格复用原版 0x5C6E 与 0x00A7 线格式，只读事务不写库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更字段顺序或赔率计算后运行 L007BettingLifecycleTest 校验往返编解码。
 */

package org.jfzr.expansion.l007;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.economy.TradeModels;
import org.jfzr.feature.P12EconomyService;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketReader;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Protocol handler for {@code 0xC5DB} ({@code RequestActivatedBettingList} -> {@code 0x5C6E}) and
 * {@code 0x00A7} ({@code OnNoticeBettingRewardStatus}) push notifications.
 */
public final class L007BettingProtocolHandler {
  private static final Logger log = LoggerFactory.getLogger(L007BettingProtocolHandler.class);
  public static final int OP_C2S_ACTIVATED_LIST = 0xC5DB;
  public static final int OP_S2C_ACTIVATED_LIST_RESULT = 0x5C6E;
  public static final int OP_S2C_NOTICE_REWARD_STATUS = 0x00A7;

  public static final int STATE_CODE_OPEN = 1;
  public static final int STATE_CODE_CLOSED = 2;
  public static final int ACTIVATED_BETTING_ENTRY_TYPE16 =
      OpcodeHash.hash16("Apple::ActivatedBettingInfo");
  public static final int ACTIVATED_BETTING_ENTRY_BYTES = 52;

  private static final int MAX_ACTIVE_ROUNDS = 32;
  private static final String ACTIVE_TICKET_STATUS_SQL = "('PLACED','CLAIMED','LOST','REFUNDED')";

  public record ActivatedBettingEntry(
      int roundId,
      int stateCode,
      long totalPoolStake,
      int totalTickets,
      int feeBps,
      long closeAtMillis,
      int optionCount,
      double minEstimatedOdds,
      double maxEstimatedOdds) {}

  private L007BettingProtocolHandler() {}

  /** Dispatches {@code 0xC5DB} and emits the encoded {@code 0x5C6E} response to {@code replySink}. */
  public static boolean tryHandle(
      P12WaveStateDao stateDao, Session session, Packet packet, Consumer<Packet> replySink) {
    if (stateDao == null || packet == null || replySink == null) {
      return false;
    }
    if (packet.opcode() != OP_C2S_ACTIVATED_LIST) {
      return false;
    }
    if (session != null && session.characterId() <= 0) {
      return false;
    }
    replySink.accept(handleActivatedBettingList(stateDao));
    return true;
  }

  /** Queries live {@code OPEN}/{@code CLOSED} rounds and encodes {@code 0x5C6E}. */
  public static Packet handleActivatedBettingList(P12WaveStateDao stateDao) {
    List<ActivatedBettingEntry> entries = queryActiveRounds(stateDao);
    return encodeActivatedBettingList(entries);
  }

  /** Encodes active betting round entries into a wire-authoritative {@code 0x5C6E} packet. */
  public static Packet encodeActivatedBettingList(List<ActivatedBettingEntry> entries) {
    if (entries == null || entries.isEmpty()) {
      ContainerPayload empty = ContainerPayload.arrayOf(List.of(), 0);
      return P12BinaryWireCodec.encodeS2c(
          OP_S2C_ACTIVATED_LIST_RESULT, Map.of("ActivatedBettingList", empty));
    }
    List<byte[]> encodedItems = new ArrayList<>(entries.size());
    for (ActivatedBettingEntry entry : entries) {
      byte[] raw =
          new PacketWriter()
              .u32(entry.roundId())
              .u32(entry.stateCode())
              .u64(entry.totalPoolStake())
              .u32(entry.totalTickets())
              .u32(entry.feeBps())
              .u64(entry.closeAtMillis())
              .u32(entry.optionCount())
              .f64(entry.minEstimatedOdds())
              .f64(entry.maxEstimatedOdds())
              .toByteArray();
      encodedItems.add(raw);
    }
    ContainerPayload payload =
        ContainerPayload.arrayOf(encodedItems, ACTIVATED_BETTING_ENTRY_TYPE16);
    return P12BinaryWireCodec.encodeS2c(
        OP_S2C_ACTIVATED_LIST_RESULT, Map.of("ActivatedBettingList", payload));
  }

  /** Decodes a {@code 0x5C6E} body back into structured active betting round entries. */
  public static List<ActivatedBettingEntry> decodeActivatedBettingList(byte[] body) {
    List<byte[]> rawItems =
        P12BinaryWireCodec.decodeFixedArrayS2c(
            OP_S2C_ACTIVATED_LIST_RESULT, body, ACTIVATED_BETTING_ENTRY_BYTES, true);
    List<ActivatedBettingEntry> entries = new ArrayList<>(rawItems.size());
    for (byte[] item : rawItems) {
      PacketReader reader = new PacketReader(item);
      int roundId = (int) reader.u32();
      int stateCode = (int) reader.u32();
      long totalPool = reader.u64();
      int totalTickets = (int) reader.u32();
      int feeBps = (int) reader.u32();
      long closeAt = reader.u64();
      int optionCount = (int) reader.u32();
      double minOdds = Double.longBitsToDouble(reader.u64());
      double maxOdds = Double.longBitsToDouble(reader.u64());
      entries.add(
          new ActivatedBettingEntry(
              roundId, stateCode, totalPool, totalTickets, feeBps, closeAt, optionCount, minOdds,
              maxOdds));
    }
    return Collections.unmodifiableList(entries);
  }

  /** Builds an authoritative {@code 0x00A7} ({@code OnNoticeBettingRewardStatus}) frame. */
  public static Packet buildRewardStatusPacket(boolean acquireable) {
    return P12BinaryWireCodec.encodeS2c(
        OP_S2C_NOTICE_REWARD_STATUS, Map.of("IsAcquireable", acquireable));
  }

  /** Computes real-time dynamic pari-mutuel odds for a single option. */
  public static double computeOptionOdds(long totalPoolStake, int feeBps, long optionStake) {
    if (totalPoolStake <= 0L || optionStake <= 0L) {
      return 0.0;
    }
    long distributable = P12EconomyService.computeDistributablePool(totalPoolStake, feeBps);
    if (distributable <= 0L) {
      return 0.0;
    }
    return (double) distributable / (double) optionStake;
  }

  /** Computes real-time dynamic odds for every option in a round. */
  public static Map<Integer, Double> computeDynamicOdds(
      long totalPoolStake, int feeBps, Map<Integer, Long> optionStakes) {
    if (totalPoolStake <= 0L || optionStakes == null || optionStakes.isEmpty()) {
      return Map.of();
    }
    LinkedHashMap<Integer, Double> oddsMap = new LinkedHashMap<>(optionStakes.size());
    for (Map.Entry<Integer, Long> entry : optionStakes.entrySet()) {
      long stake = entry.getValue() == null ? 0L : entry.getValue();
      oddsMap.put(entry.getKey(), computeOptionOdds(totalPoolStake, feeBps, stake));
    }
    return Collections.unmodifiableMap(oddsMap);
  }

  /** Returns all active ({@code OPEN} and {@code CLOSED}) betting rounds with live dynamic odds. */
  public static List<ActivatedBettingEntry> queryActiveRounds(P12WaveStateDao stateDao) {
    if (stateDao == null) {
      return List.of();
    }
    return stateDao.runRead(L007BettingProtocolHandler::readActiveRoundsInTx);
  }

  /** Returns true when {@code characterId} has a claimable win, zero-winner refund, or void refund. */
  public static boolean hasAcquireableReward(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return false;
    }
    L007BettingStore.ensureRoundSchema(stateDao);
    return stateDao.runRead(conn -> hasAcquireableRewardInTx(conn, characterId));
  }

  /** Evaluates reward eligibility on character login and pushes {@code 0x00A7}. */
  public static boolean pushRewardStatusOnLogin(
      P12WaveStateDao stateDao, int characterId, Consumer<Packet> packetSink) {
    boolean acquireable = hasAcquireableReward(stateDao, characterId);
    if (packetSink != null) {
      packetSink.accept(buildRewardStatusPacket(acquireable));
    }
    return acquireable;
  }

  /** Re-evaluates reward eligibility after a claim or void refund and pushes {@code 0x00A7}. */
  public static boolean pushRewardStatusAfterClaim(
      P12WaveStateDao stateDao, int characterId, Consumer<Packet> packetSink) {
    return pushRewardStatusOnLogin(stateDao, characterId, packetSink);
  }

  /** Pushes {@code 0x00A7(acquireable)} to all specified character IDs via {@code sender}. */
  public static int pushRewardStatusToCharacters(
      Collection<Integer> characterIds, boolean acquireable, BiConsumer<Integer, Packet> sender) {
    if (characterIds == null || characterIds.isEmpty() || sender == null) {
      return 0;
    }
    Packet packet = buildRewardStatusPacket(acquireable);
    int pushed = 0;
    for (Integer charId : characterIds) {
      if (charId == null || charId <= 0) {
        continue;
      }
      try {
        sender.accept(charId, packet);
        pushed++;
      } catch (RuntimeException failure) {
        log.warn(
            "L007 0x00A7 reward status push failed: charId={}, acquireable={}, err={}",
            charId,
            acquireable,
            failure.getMessage(),
            failure);
      }
    }
    return pushed;
  }

  private static List<ActivatedBettingEntry> readActiveRoundsInTx(Connection conn)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_round")) {
      return List.of();
    }
    boolean hasTickets = TradeModels.tableExists(conn, "p12_betting_ticket");
    String sql =
        "SELECT round_id, state, fee_bps, close_at FROM p12_betting_round"
            + " WHERE state IN ('OPEN','CLOSED') ORDER BY round_id DESC LIMIT "
            + MAX_ACTIVE_ROUNDS;
    List<ActivatedBettingEntry> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        int roundId = rs.getInt(1);
        int stateCode = "OPEN".equals(rs.getString(2)) ? STATE_CODE_OPEN : STATE_CODE_CLOSED;
        int feeBps = rs.getInt(3);
        long closeAt = rs.getLong(4);
        out.add(buildEntryInTx(conn, hasTickets, roundId, stateCode, feeBps, closeAt));
      }
    }
    return Collections.unmodifiableList(out);
  }

  private static ActivatedBettingEntry buildEntryInTx(
      Connection conn,
      boolean hasTickets,
      int roundId,
      int stateCode,
      int feeBps,
      long closeAt)
      throws SQLException {
    if (!hasTickets) {
      return new ActivatedBettingEntry(roundId, stateCode, 0L, 0, feeBps, closeAt, 0, 0.0, 0.0);
    }
    Map<Integer, Long> optionStakes = new LinkedHashMap<>();
    int totalTickets = 0;
    long totalPool = 0L;
    String sql =
        "SELECT option_id, COUNT(*), COALESCE(SUM(stake),0) FROM p12_betting_ticket"
            + " WHERE round_id = ? AND stake > 0 AND status IN "
            + ACTIVE_TICKET_STATUS_SQL
            + " GROUP BY option_id ORDER BY option_id ASC";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, roundId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          int optionId = rs.getInt(1);
          totalTickets += rs.getInt(2);
          long stake = rs.getLong(3);
          totalPool += stake;
          optionStakes.put(optionId, stake);
        }
      }
    }
    double[] bounds = computeOddsBounds(totalPool, feeBps, optionStakes);
    return new ActivatedBettingEntry(
        roundId, stateCode, totalPool, totalTickets, feeBps, closeAt, optionStakes.size(),
        bounds[0], bounds[1]);
  }

  private static double[] computeOddsBounds(
      long totalPool, int feeBps, Map<Integer, Long> optionStakes) {
    if (totalPool <= 0L || optionStakes.isEmpty()) {
      return new double[] {0.0, 0.0};
    }
    long minStake = Long.MAX_VALUE;
    long maxStake = 0L;
    for (long stake : optionStakes.values()) {
      if (stake > 0L) {
        minStake = Math.min(minStake, stake);
        maxStake = Math.max(maxStake, stake);
      }
    }
    if (maxStake <= 0L || minStake == Long.MAX_VALUE) {
      return new double[] {0.0, 0.0};
    }
    double minOdds = computeOptionOdds(totalPool, feeBps, maxStake);
    double maxOdds = computeOptionOdds(totalPool, feeBps, minStake);
    return new double[] {minOdds, maxOdds};
  }

  private static boolean hasAcquireableRewardInTx(Connection conn, int characterId)
      throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_betting_round")
        || !TradeModels.tableExists(conn, "p12_betting_ticket")) {
      return false;
    }
    String sql =
        "SELECT 1 FROM p12_betting_ticket t"
            + " JOIN p12_betting_round r ON r.round_id = t.round_id"
            + " WHERE t.character_id = ? AND t.status = 'PLACED' AND t.stake > 0"
            + " AND ("
            + "   r.state = 'VOID_REFUNDING'"
            + "   OR (r.state = 'SETTLED' AND ("
            + "       t.option_id = r.winning_option"
            + "       OR (r.settled_win_pool = 0 AND r.settled_total_pool > 0)"
            + "   ))"
            + " ) LIMIT 1";
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      ps.setInt(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }
}
