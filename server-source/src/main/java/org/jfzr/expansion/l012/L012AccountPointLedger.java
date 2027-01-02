// 【模块职责】维护账号级三轨卡牌积分账本（普通/黄金/神话），封装幂等历史迁移与三轨积分回包序列化。
// 【上下游】由 L012CardEconomyGuard 或后续 Phase9 卡牌收藏路由调用；直接读写 account_login_profile 三轨积分列。
// 【线程模型与不变量】所有写操作必须在单一 SQLite WriteTxn 内原子执行并强制非负余额与溢出保护，不新增表结构。
// 【修改后的验证入口】运行 python3 server-source/build.py 与 org.jfzr.expansion.L012EconomyAndLedgerTest。
package org.jfzr.expansion.l012;

import static org.jfzr.protocol.Phase9Wire.wide;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;

/**
 * Authoritative account-scoped three-track card point ledger backed directly by
 * {@code account_login_profile(card_collection_point, card_collection_gold_point,
 * card_collection_myth_point)}.
 */
public final class L012AccountPointLedger {
  public static final int OPCODE_DISASSEMBLE_CARD = 0x9510;
  public static final int OPCODE_DISASSEMBLE_ALL_CARD = 0xF3B8;
  public static final int OPCODE_MAKE_CARD = 0x7151;
  public static final int OPCODE_MAKE_RANDOM_CARD = 0x135B;
  public static final int OPCODE_REDRAW_CARD = 0xB5E2;

  public static final int RESP_DISASSEMBLE_CARD = 0x7D12;
  public static final int RESP_DISASSEMBLE_ALL_CARD = 0x9E36;
  public static final int RESP_MAKE_CARD = 0x1DF1;
  public static final int RESP_MAKE_RANDOM_CARD = 0x9888;
  public static final int RESP_REDRAW_CARD = 0xC5C5;
  public static final int MAX_REPLY_BYTES = 65520;

  public enum PointTrack {
    NORMAL("card_collection_point"),
    GOLD("card_collection_gold_point"),
    MYTH("card_collection_myth_point");

    private final String column;

    PointTrack(String column) {
      this.column = column;
    }

    public String column() {
      return column;
    }
  }

  public record PointBalance(int normalPoint, int goldPoint, int mythPoint) {
    public int of(PointTrack track) {
      return switch (track) {
        case NORMAL -> normalPoint;
        case GOLD -> goldPoint;
        case MYTH -> mythPoint;
      };
    }
  }

  private record CardRow(String cardId, int count, int level) {}

  private record RedrawRow(long oidCard, int cardHash, long expirationTime, int redrawCount) {}

  private L012AccountPointLedger() {}

  public static long resolveAccountId(Connection connection, long characterId) throws SQLException {
    if (connection == null || characterId <= 0) {
      throw new IllegalArgumentException("Invalid characterId: " + characterId);
    }
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT account_id FROM game_character WHERE id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Character not found: " + characterId);
        }
        long accountId = rs.getLong(1);
        if (accountId <= 0) {
          throw new IllegalStateException("Invalid account_id for character: " + characterId);
        }
        return accountId;
      }
    }
  }

  public static PointBalance readBalance(Database db, long accountId) throws SQLException {
    requireAccount(db, accountId);
    try (Connection connection = db.open()) {
      if (hasLegacyPoints(connection, accountId)) {
        try (WriteTxn tx = new WriteTxn(connection)) {
          migrateLegacyPointsInTxn(connection, accountId);
          PointBalance balance = readBalanceInTxn(connection, accountId);
          tx.commit();
          return balance;
        }
      }
      return readBalanceInTxn(connection, accountId);
    }
  }

  public static PointBalance readBalanceForCharacter(Database db, long characterId)
      throws SQLException {
    if (db == null || characterId <= 0) {
      throw new IllegalArgumentException("Invalid db or characterId");
    }
    long accountId;
    try (Connection connection = db.open()) {
      accountId = resolveAccountId(connection, characterId);
    }
    return readBalance(db, accountId);
  }

  public static PointBalance adjust(
      Database db, long accountId, PointTrack track, int delta) throws SQLException {
    requireAccount(db, accountId);
    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection)) {
      PointBalance updated = adjustInTxn(connection, accountId, track, delta);
      tx.commit();
      return updated;
    }
  }

  public static PointBalance adjustInTxn(
      Connection connection, long accountId, PointTrack track, int delta) throws SQLException {
    if (connection == null || accountId <= 0 || track == null) {
      throw new IllegalArgumentException("Invalid ledger adjustment parameters");
    }
    ensureProfileRow(connection, accountId);
    migrateLegacyPointsInTxn(connection, accountId);
    if (delta == 0) {
      return readBalanceInTxn(connection, accountId);
    }
    if (delta < 0) {
      debitColumnInTxn(connection, accountId, track, -delta);
    } else {
      creditColumnInTxn(connection, accountId, track, delta);
    }
    return readBalanceInTxn(connection, accountId);
  }

  /**
   * Idempotently migrates legacy character-scoped {@code p9_traits(k='points')} rows belonging to
   * {@code accountId} into {@code account_login_profile.card_collection_point} and zeroes the
   * migrated trait rows so repeated calls never double-count.
   */
  public static int migrateLegacyPointsInTxn(Connection connection, long accountId)
      throws SQLException {
    if (connection == null || accountId <= 0) {
      throw new IllegalArgumentException("Invalid accountId for migration: " + accountId);
    }
    if (!tableExists(connection, "p9_traits") || !tableExists(connection, "game_character")) {
      return 0;
    }
    long legacySum = queryLegacyPointSum(connection, accountId);
    if (legacySum <= 0) {
      return 0;
    }
    if (legacySum > Integer.MAX_VALUE) {
      throw new IllegalStateException("Legacy points overflow int range: " + legacySum);
    }
    int migrated = (int) legacySum;
    ensureProfileRow(connection, accountId);
    creditColumnInTxn(connection, accountId, PointTrack.NORMAL, migrated);
    try (PreparedStatement zero =
        connection.prepareStatement(
            "UPDATE p9_traits SET v=0 WHERE k='points' AND v>0"
                + " AND owner IN (SELECT id FROM game_character WHERE account_id=?)")) {
      zero.setLong(1, accountId);
      zero.executeUpdate();
    }
    return migrated;
  }

  public static PointBalance readBalanceInTxn(Connection connection, long accountId)
      throws SQLException {
    if (connection == null || accountId <= 0) {
      throw new IllegalArgumentException("Invalid accountId: " + accountId);
    }
    String sql =
        "SELECT card_collection_point, card_collection_gold_point, card_collection_myth_point"
            + " FROM account_login_profile WHERE account_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return new PointBalance(0, 0, 0);
        }
        return new PointBalance(rs.getInt(1), rs.getInt(2), rs.getInt(3));
      }
    }
  }

  public static PacketWriter writePointTriplet(PacketWriter writer, PointBalance balance) {
    if (writer == null || balance == null) {
      throw new IllegalArgumentException("writer and balance are required");
    }
    return writer
        .u32(Integer.toUnsignedLong(balance.normalPoint()))
        .u32(Integer.toUnsignedLong(balance.goldPoint()))
        .u32(Integer.toUnsignedLong(balance.mythPoint()));
  }

  public static Packet encodeCardPointReply(
      Connection connection, long accountId, int requestOpcode, int status) throws SQLException {
    int responseOpcode = responseOpcodeFor(requestOpcode);
    PacketWriter writer = new PacketWriter();
    writer.u32(status);
    if (requestOpcode == OPCODE_REDRAW_CARD) {
      writeRedrawArray(connection, accountId, writer, "Cards", status == 0);
      return finishReply(responseOpcode, writer);
    }
    writeCardsMap(connection, accountId, writer, status == 0);
    if (requestOpcode == OPCODE_MAKE_CARD || requestOpcode == OPCODE_MAKE_RANDOM_CARD) {
      writeRedrawArray(connection, accountId, writer, "RedrawCardCollectionCards", status == 0);
    }
    PointBalance balance = readEffectiveBalanceReadOnly(connection, accountId);
    writePointTriplet(writer, balance);
    return finishReply(responseOpcode, writer);
  }

  private static PointBalance readEffectiveBalanceReadOnly(Connection connection, long accountId)
      throws SQLException {
    PointBalance stored = readBalanceInTxn(connection, accountId);
    if (!tableExists(connection, "p9_traits") || !tableExists(connection, "game_character")) {
      return stored;
    }
    long legacySum = queryLegacyPointSum(connection, accountId);
    if (legacySum <= 0) {
      return stored;
    }
    long room = (long) Integer.MAX_VALUE - stored.normalPoint();
    int effectiveNormal =
        legacySum >= room ? Integer.MAX_VALUE : (int) (stored.normalPoint() + legacySum);
    return new PointBalance(effectiveNormal, stored.goldPoint(), stored.mythPoint());
  }

  private static Packet finishReply(int responseOpcode, PacketWriter writer) {
    if (writer.size() >= MAX_REPLY_BYTES) {
      throw new IllegalStateException(
          "L012 card point reply exceeds packet frame limit: " + writer.size());
    }
    return new Packet(responseOpcode, writer.toByteArray());
  }

  private static int responseOpcodeFor(int requestOpcode) {
    return switch (requestOpcode) {
      case OPCODE_DISASSEMBLE_CARD -> RESP_DISASSEMBLE_CARD;
      case OPCODE_DISASSEMBLE_ALL_CARD -> RESP_DISASSEMBLE_ALL_CARD;
      case OPCODE_MAKE_CARD -> RESP_MAKE_CARD;
      case OPCODE_MAKE_RANDOM_CARD -> RESP_MAKE_RANDOM_CARD;
      case OPCODE_REDRAW_CARD -> RESP_REDRAW_CARD;
      default -> throw new IllegalArgumentException("Unsupported card opcode: 0x"
          + Integer.toHexString(requestOpcode));
    };
  }

  private static void writeCardsMap(
      Connection connection, long accountId, PacketWriter writer, boolean includeRows)
      throws SQLException {
    List<CardRow> rows = includeRows ? loadCards(connection, accountId) : List.of();
    writer.fieldTag("Cards").u16(Phase8EconomyCodec.MAP_TAG).u32(rows.size());
    int index = 0;
    for (CardRow row : rows) {
      wide(writer, row.cardId())
          .fieldTag("item_second_" + index++)
          .fieldTag("pair")
          .u32(row.count())
          .u32(row.level());
    }
  }

  private static void writeRedrawArray(
      Connection connection, long accountId, PacketWriter writer, String fieldName, boolean include)
      throws SQLException {
    List<RedrawRow> rows = include ? loadRedrawCards(connection, accountId) : List.of();
    writer.fieldTag(fieldName).u16(Phase8EconomyCodec.ARRAY_TAG).u32(rows.size());
    int index = 0;
    for (RedrawRow row : rows) {
      writer
          .fieldTag("item_" + index++)
          .fieldTag("Apple::RedrawCardCollectionCardInfo")
          .u64(row.oidCard())
          .u32(row.cardHash())
          .fieldTag("ExpirationTime")
          .fieldTag("Apple::DateTime")
          .u64(row.expirationTime())
          .u32(row.redrawCount());
    }
  }

  private static List<CardRow> loadCards(Connection connection, long accountId)
      throws SQLException {
    List<CardRow> rows = new ArrayList<>();
    String sql =
        "SELECT card_id, count, level FROM account_login_card"
            + " WHERE account_id=? ORDER BY card_id LIMIT 256";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new CardRow(rs.getString(1), rs.getInt(2), rs.getInt(3)));
        }
      }
    }
    return rows;
  }

  private static List<RedrawRow> loadRedrawCards(Connection connection, long accountId)
      throws SQLException {
    List<RedrawRow> rows = new ArrayList<>();
    String sql =
        "SELECT oid_card, card_hash, expiration_time, redraw_count"
            + " FROM account_login_redraw_card WHERE account_id=? ORDER BY oid_card LIMIT 64";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          rows.add(new RedrawRow(rs.getLong(1), rs.getInt(2), rs.getLong(3), rs.getInt(4)));
        }
      }
    }
    return rows;
  }

  private static void ensureProfileRow(Connection connection, long accountId) throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "INSERT OR IGNORE INTO account_login_profile(account_id) VALUES(?)")) {
      ps.setLong(1, accountId);
      ps.executeUpdate();
    }
  }

  private static void debitColumnInTxn(
      Connection connection, long accountId, PointTrack track, int cost) throws SQLException {
    String col = track.column();
    String sql =
        "UPDATE account_login_profile SET " + col + "=" + col + "-?"
            + " WHERE account_id=? AND " + col + ">=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, cost);
      ps.setLong(2, accountId);
      ps.setInt(3, cost);
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Insufficient " + track.name() + " card points");
      }
    }
  }

  private static void creditColumnInTxn(
      Connection connection, long accountId, PointTrack track, int amount) throws SQLException {
    String col = track.column();
    String sql =
        "UPDATE account_login_profile SET " + col + "=" + col + "+?"
            + " WHERE account_id=? AND " + col + "<=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, amount);
      ps.setLong(2, accountId);
      ps.setInt(3, Integer.MAX_VALUE - amount);
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Point balance overflow for " + track.name());
      }
    }
  }

  private static boolean hasLegacyPoints(Connection connection, long accountId)
      throws SQLException {
    if (!tableExists(connection, "p9_traits") || !tableExists(connection, "game_character")) {
      return false;
    }
    return queryLegacyPointSum(connection, accountId) > 0;
  }

  private static long queryLegacyPointSum(Connection connection, long accountId)
      throws SQLException {
    String sql =
        "SELECT coalesce(sum(t.v), 0) FROM p9_traits t"
            + " JOIN game_character ch ON ch.id=t.owner"
            + " WHERE ch.account_id=? AND t.k='points' AND t.v>0";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static void requireAccount(Database db, long accountId) {
    if (db == null || accountId <= 0) {
      throw new IllegalArgumentException("Invalid db or accountId: " + accountId);
    }
  }
}
