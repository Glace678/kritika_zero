// 【模块职责】角色收藏书签、收集资格及已有原表奖励。
// 【上下游】由 Phase9Endgame 正常入口传递已确定的角色与事务；不修改协议或表。
// 【不变量】沿用现有写通道、价格、时钟和奖励条件；不向客户端委托判定。
// 【修改指南】同一业务在本文件内完成；新增情形先核合法来源及原有行为。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.Phase9Wire;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class Phase9CollectionActivities {
  private static final Logger LOG = LoggerFactory.getLogger(Phase9CollectionActivities.class);

  public static final Set<Integer> SUPPORTED_OPCODES = Set.of(
      0x544F, 0xE292, 0x70F6, 0x24FC, 0x1CDC, 0x9077, 0xF3B8, 0x9510,
      0x3913, 0x2267, 0x0BA8, 0x4C4B, 0xAA10, 0x70E6, 0x632F, 0x7151,
      0xB7E4, 0x135B, 0x12A6, 0xB5E2, 0xE9F1, 0x31E4, 0xE990, 0x38E8,
      0x9D6A, 0x9631, 0x4FBB, 0x5B01, 0x4496);

  public record CardRecord(String cardId, int count, int level, int wins, int draws, int losses) {}

  public record CollectionSummary(
      List<String> bookmarks,
      List<String> collectedIds,
      int cardTypes,
      int totalCards,
      int soulCount,
      int crestCount,
      boolean hasActiveAppearance,
      Map<String, Double> passiveStats) {}

  private Phase9CollectionActivities() {}

  public static boolean supports(int opcode) {
    return SUPPORTED_OPCODES.contains(opcode);
  }

  static CollectionPassiveService.Entry entry(Phase9Endgame ctx, String id) {
    var matches =
        CollectionPassiveService.catalog(ctx.root).values().stream()
            .filter(inputEntry -> inputEntry.id().equals(id))
            .toList();
    Phase9Endgame.require(matches.size() == 1);
    return matches.getFirst();
  }

  static void bookmark(Phase9Endgame ctx, String id, boolean on) throws Exception {
    entry(ctx, id);
    ctx.write(
        connection -> {
          long account =
              Phase9Endgame.one(
                  connection, "SELECT account_id FROM game_character WHERE id=?", ctx.who);
          return exec(
              connection,
              on
                  ? "INSERT OR IGNORE INTO p9_book VALUES(?,?)"
                  : "DELETE FROM p9_book WHERE account=? AND k=?",
              account,
              id);
        });
  }

  /** The existing P4 status pipeline reads this same table. Do not award on a bookmark alone. */
  static boolean collect(Phase9Endgame ctx, String id) throws Exception {
    return collectInternal(ctx, id, false, 0, 0);
  }

  /** Online 0xE990 entry: validates both collection eligibility and the requested (tab, slot). */
  static boolean collect(Phase9Endgame ctx, String id, int tab, int slot) throws Exception {
    Phase9Endgame.require(tab >= 0 && slot >= 0);
    return collectInternal(ctx, id, true, tab, slot);
  }

  private static boolean collectInternal(
      Phase9Endgame ctx, String id, boolean validateSlot, int tab, int slot) throws Exception {
    var currentEntry = entry(ctx, id);
    Phase9Endgame.require(!currentEntry.targetItems().isEmpty());
    return ctx.write(
        connection -> {
          long account =
              Phase9Endgame.one(
                  connection, "SELECT account_id FROM game_character WHERE id=?", ctx.who);
          validateTargetItems(connection, ctx.who, id, currentEntry.targetItems());
          if (validateSlot
              && !hasEligibleSlotItem(connection, ctx.who, currentEntry.targetItems(), tab, slot)) {
            LOG.debug(
                "Rejected collection={} character={} tab={} slot={} reason=slot_mismatch",
                id,
                ctx.who,
                tab,
                slot);
            throw new IllegalArgumentException(
                "Ineligible collection slot: collection="
                    + id
                    + ", tab="
                    + tab
                    + ", slot="
                    + slot
                    + ", reason=slot_mismatch");
          }
          return exec(
                  connection,
                  "INSERT OR IGNORE INTO p4_account_collection(account_id,category,collection_id)"
                      + " VALUES(?,?,?)",
                  account,
                  currentEntry.category().name(),
                  id)
              > 0;
        });
  }

  private static void validateTargetItems(
      Connection connection, long characterId, String collectionId, Set<String> targetItems)
      throws SQLException {
    for (String item : targetItems) {
      if (!hasEligibleCollectionItem(connection, characterId, item)) {
        String reason = diagnoseIneligibleItem(connection, characterId, item);
        LOG.debug(
            "Rejected collection={} character={} item={} reason={}",
            collectionId,
            characterId,
            item,
            reason);
        throw new IllegalArgumentException(
            "Ineligible collection item: collection="
                + collectionId
                + ", item="
                + item
                + ", reason="
                + reason);
      }
    }
  }

  private static boolean hasEligibleSlotItem(
      Connection connection, long characterId, Set<String> targetItems, int tab, int slot)
      throws SQLException {
    Set<String> cols = inventoryColumns(connection);
    for (String item : targetItems) {
      if (countSlotMatches(connection, characterId, item, tab, slot, cols) > 0) {
        return true;
      }
    }
    return false;
  }

  private static long countSlotMatches(
      Connection connection,
      long characterId,
      String itemId,
      int tab,
      int slot,
      Set<String> cols)
      throws SQLException {
    StringBuilder sql =
        new StringBuilder(
            "SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id=?"
                + " AND stack_count>0");
    List<Object> params = new ArrayList<>(4);
    params.add(characterId);
    params.add(itemId);
    if (cols.contains("equipped")) {
      sql.append(" AND coalesce(equipped,0)=0");
    }
    if (cols.contains("tab")) {
      sql.append(" AND coalesce(tab,0)=?");
      params.add(tab);
    }
    if (cols.contains("slot_index")) {
      sql.append(" AND coalesce(slot_index,0)=?");
      params.add(slot);
    }
    if (cols.contains("expire_time")) {
      sql.append(
          " AND (coalesce(expire_time,'')='' OR julianday(expire_time)>julianday('now'))");
    }
    return one(connection, sql.toString(), params.toArray());
  }

  static boolean hasEligibleCollectionItem(
      Connection connection, long characterId, String itemId) throws SQLException {
    Set<String> cols = inventoryColumns(connection);
    return countInventoryMatches(connection, characterId, itemId, cols, true, true, true) > 0;
  }

  static String diagnoseIneligibleItem(
      Connection connection, long characterId, String itemId) throws SQLException {
    if (one(
            connection,
            "SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id=?",
            characterId,
            itemId)
        <= 0) {
      return "missing_item";
    }
    Set<String> cols = inventoryColumns(connection);
    if (countInventoryMatches(connection, characterId, itemId, cols, false, false, false) <= 0) {
      return "empty_stack";
    }
    if (cols.contains("equipped")
        && countInventoryMatches(connection, characterId, itemId, cols, true, false, false) <= 0) {
      return "equipped";
    }
    if (cols.contains("slot_index")
        && countInventoryMatches(connection, characterId, itemId, cols, true, true, false) <= 0) {
      return "invalid_slot";
    }
    if (cols.contains("expire_time")
        && countInventoryMatches(connection, characterId, itemId, cols, true, true, true) <= 0) {
      return "expired_or_invalid_expire_time";
    }
    return "ineligible";
  }

  private static Set<String> inventoryColumns(Connection connection) throws SQLException {
    Set<String> cols = new HashSet<>();
    try (Statement stmt = connection.createStatement();
        ResultSet rows = stmt.executeQuery("PRAGMA table_info(character_inventory)")) {
      while (rows.next()) {
        String name = rows.getString("name");
        if (name != null) {
          cols.add(name.toLowerCase(Locale.ROOT));
        }
      }
    }
    return cols;
  }

  private static long countInventoryMatches(
      Connection connection,
      long characterId,
      String itemId,
      Set<String> cols,
      boolean requireUnequipped,
      boolean requireValidSlot,
      boolean requireUnexpired)
      throws SQLException {
    StringBuilder sql =
        new StringBuilder(
            "SELECT count(*) FROM character_inventory WHERE character_id=? AND item_id=?"
                + " AND stack_count>0");
    if (requireUnequipped && cols.contains("equipped")) {
      sql.append(" AND coalesce(equipped,0)=0");
    }
    if (requireValidSlot && cols.contains("slot_index")) {
      sql.append(" AND coalesce(slot_index,0)>=0");
    }
    if (requireUnexpired && cols.contains("expire_time")) {
      sql.append(
          " AND (coalesce(expire_time,'')='' OR julianday(expire_time)>julianday('now'))");
    }
    return one(connection, sql.toString(), characterId, itemId);
  }

  public static int dispatchOp(Phase9Endgame ctx, Phase9Wire.Request request) throws Exception {
    int op = request.shape().opcode();
    if (!supports(op)) {
      throw new IllegalArgumentException("Unsupported CollectionSystem opcode: 0x" + Integer.toHexString(op));
    }
    if (op == 0x12A6) {
      bookmark(ctx, request.text(0), request.i(1) != 0);
      return request.i(1);
    }
    if (op == 0xE990) {
      return collect(ctx, request.text(0), request.i(4), request.i(5)) ? 1 : 0;
    }
    return new Phase9Expansion(ctx).execute(request, null, 0, System.nanoTime());
  }

  public static CollectionSummary querySummary(Database db, long accountId, long characterId, String root)
      throws SQLException {
    try (Connection conn = db.open()) {
      List<String> bookmarks = readStrings(conn, "p9_book",
          "SELECT k FROM p9_book WHERE account=? ORDER BY k", accountId);
      List<CollectionKey> unlocked = readCollections(conn, accountId);
      int[] cardTotals = readPair(conn, "account_login_card",
          "SELECT count(*), coalesce(sum(count),0) FROM account_login_card WHERE account_id=?", accountId);
      int souls = readCount(conn, "p9_souls",
          "SELECT count(*) FROM p9_souls WHERE owner=?", characterId);
      int crests = readCount(conn, "p9_traits",
          "SELECT count(*) FROM p9_traits WHERE owner=? AND k LIKE 'crest:%' AND v>0", characterId);
      int appearance = readCount(conn, "p9_selection",
          "SELECT count(*) FROM p9_selection WHERE owner=? AND active=1 AND expires>?",
          characterId, System.currentTimeMillis() / 1000L);
      List<String> ids = unlocked.stream().map(CollectionKey::id).toList();
      List<String> keys = unlocked.stream().map(CollectionKey::qualified).toList();
      Map<String, Double> stats = CollectionPassiveService.bonusesForKeys(root, keys);
      return new CollectionSummary(bookmarks, ids, cardTotals[0], cardTotals[1],
          souls, crests, appearance > 0, Map.copyOf(stats));
    }
  }

  public static List<CardRecord> listCards(Database db, long accountId) throws SQLException {
    try (Connection conn = db.open()) {
      if (!TradeModels.tableExists(conn, "account_login_card")) {
        return List.of();
      }
      String sql = "SELECT card_id,count,level,win_count,draw_count,lose_count"
          + " FROM account_login_card WHERE account_id=? ORDER BY card_id";
      try (PreparedStatement ps = conn.prepareStatement(sql)) {
        ps.setLong(1, accountId);
        try (ResultSet rows = ps.executeQuery()) {
          return cardRecords(rows);
        }
      }
    }
  }

  private static List<CardRecord> cardRecords(ResultSet rows) throws SQLException {
    List<CardRecord> cards = new ArrayList<>();
    while (rows.next()) {
      cards.add(new CardRecord(rows.getString(1), rows.getInt(2), rows.getInt(3),
          rows.getInt(4), rows.getInt(5), rows.getInt(6)));
    }
    return List.copyOf(cards);
  }

  private record CollectionKey(String category, String id) {
    String qualified() {
      return category + ":" + id;
    }
  }

  private static List<CollectionKey> readCollections(Connection conn, long accountId) throws SQLException {
    if (!TradeModels.tableExists(conn, "p4_account_collection")) {
      return List.of();
    }
    String sql = "SELECT category,collection_id FROM p4_account_collection"
        + " WHERE account_id=? ORDER BY category,collection_id";
    List<CollectionKey> keys = new ArrayList<>();
    try (PreparedStatement read = conn.prepareStatement(sql)) {
      read.setLong(1, accountId);
      try (ResultSet rows = read.executeQuery()) {
        while (rows.next()) {
          keys.add(new CollectionKey(rows.getString(1), rows.getString(2)));
        }
      }
    }
    return keys;
  }

  private static List<String> readStrings(Connection conn, String table, String sql, Object... args)
      throws SQLException {
    if (!TradeModels.tableExists(conn, table)) {
      return List.of();
    }
    List<String> out = new ArrayList<>();
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bind(ps, args);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1));
        }
      }
    }
    return List.copyOf(out);
  }

  private static void bind(PreparedStatement query, Object[] values) throws SQLException {
    for (int index = 0; index < values.length; index++) {
      query.setObject(index + 1, values[index]);
    }
  }

  private static int readCount(Connection conn, String table, String sql, Object... args)
      throws SQLException {
    if (!TradeModels.tableExists(conn, table)) {
      return 0;
    }
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bind(ps, args);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int[] readPair(Connection conn, String table, String sql, Object... args)
      throws SQLException {
    if (!TradeModels.tableExists(conn, table)) {
      return new int[] {0, 0};
    }
    try (PreparedStatement ps = conn.prepareStatement(sql)) {
      bind(ps, args);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? new int[] {rs.getInt(1), rs.getInt(2)} : new int[] {0, 0};
      }
    }
  }
}
