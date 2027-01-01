// 【模块职责】管理 L013 纹章进阶结构化表、拥有权校验、背包材料/金币/精华原子扣减与审计流水落盘。
// 【上游入口与下游输出】L013CrestAdvancementHandler 在写事务内调用；读写 l013_crest_advancement、l013_crest_audit_log 及主账本。
// 【线程模型与不变量】所有写方法仅在调用方开启的 WriteTxn(BEGIN IMMEDIATE) 内执行，不自行提交；扣减条件不满足立即抛错回滚。
// 【安全修改指南】调整表结构或扣费 SQL 须核对余额非负与双分录一致性，修改后运行 L013CrestAdvancementTest。
package org.jfzr.expansion.l013;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;
import org.jfzr.protocol.Phase9Wire;

/** Package-internal SQLite persistence and double-entry audit helper for L013 crest advancement. */
final class L013CrestStore {
  record CrestState(
      long accountId, String crestId, int starTier, int enhanceLevel, int[] slotGrowths) {
    int totalGrowth() {
      return slotGrowths[0] + slotGrowths[1] + slotGrowths[2] + slotGrowths[3];
    }

    String growthSummary() {
      return slotGrowths[0] + "," + slotGrowths[1] + "," + slotGrowths[2] + "," + slotGrowths[3];
    }
  }

  private record MaterialRow(long rowId, String itemId, int stackCount) {}

  record ConsumedMaterial(
      long rowId, long itemUid, int tab, int slot, String itemId, int count, int remaining) {}

  private L013CrestStore() {}

  static void ensureSchema(Connection connection) throws SQLException {
    try (Statement st = connection.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS l013_crest_advancement ("
              + "account_id INTEGER NOT NULL,"
              + "character_id INTEGER NOT NULL,"
              + "crest_id TEXT NOT NULL,"
              + "star_tier INTEGER NOT NULL CHECK(star_tier BETWEEN 1 AND 5),"
              + "enhance_level INTEGER NOT NULL DEFAULT 0 CHECK(enhance_level >= 0),"
              + "slot0_growth INTEGER NOT NULL DEFAULT 0 CHECK(slot0_growth >= 0),"
              + "slot1_growth INTEGER NOT NULL DEFAULT 0 CHECK(slot1_growth >= 0),"
              + "slot2_growth INTEGER NOT NULL DEFAULT 0 CHECK(slot2_growth >= 0),"
              + "slot3_growth INTEGER NOT NULL DEFAULT 0 CHECK(slot3_growth >= 0),"
              + "updated_at INTEGER NOT NULL DEFAULT 0,"
              + "PRIMARY KEY(account_id, crest_id))");
      st.execute(
          "CREATE TABLE IF NOT EXISTS l013_crest_audit_log ("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
              + "account_id INTEGER NOT NULL,"
              + "character_id INTEGER NOT NULL,"
              + "opcode INTEGER NOT NULL,"
              + "crest_id TEXT NOT NULL,"
              + "request_key TEXT UNIQUE,"
              + "before_level INTEGER NOT NULL,"
              + "after_level INTEGER NOT NULL,"
              + "before_growth TEXT NOT NULL,"
              + "after_growth TEXT NOT NULL,"
              + "gold_spent INTEGER NOT NULL DEFAULT 0,"
              + "material_spent TEXT NOT NULL DEFAULT '',"
              + "created_at INTEGER NOT NULL)");
    }
  }

  static long resolveAccountId(Connection connection, long characterId) throws SQLException {
    String sql = "SELECT account_id FROM game_character WHERE id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static boolean ownsCrest(Connection connection, long accountId, long characterId, String crestId)
      throws SQLException {
    if (tableExists(connection, "p4_account_collection")) {
      String sql =
          "SELECT count(*) FROM p4_account_collection"
              + " WHERE account_id=? AND category='CREST' AND collection_id=?";
      if (scalar(connection, sql, accountId, crestId) > 0) {
        return true;
      }
    }
    if (tableExists(connection, "p9_traits")) {
      String sql = "SELECT coalesce(sum(v),0) FROM p9_traits WHERE owner=? AND k=?";
      return scalar(connection, sql, characterId, "crest:" + crestId) > 0;
    }
    return false;
  }

  static CrestState loadState(
      Connection connection, long accountId, String crestId, int defaultStarTier)
      throws SQLException {
    String sql =
        "SELECT star_tier, enhance_level, slot0_growth, slot1_growth, slot2_growth, slot3_growth"
            + " FROM l013_crest_advancement WHERE account_id=? AND crest_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, crestId);
      try (ResultSet rs = ps.executeQuery()) {
        if (rs.next()) {
          int[] slots = {rs.getInt(3), rs.getInt(4), rs.getInt(5), rs.getInt(6)};
          return new CrestState(accountId, crestId, rs.getInt(1), rs.getInt(2), slots);
        }
      }
    }
    return new CrestState(accountId, crestId, defaultStarTier, 0, new int[4]);
  }

  static void saveState(
      Connection connection, long characterId, CrestState state, long nowEpochSec)
      throws SQLException {
    String sql =
        "INSERT INTO l013_crest_advancement("
            + "account_id,character_id,crest_id,star_tier,enhance_level,"
            + "slot0_growth,slot1_growth,slot2_growth,slot3_growth,updated_at)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?)"
            + " ON CONFLICT(account_id,crest_id) DO UPDATE SET"
            + " character_id=excluded.character_id,"
            + " enhance_level=excluded.enhance_level,"
            + " slot0_growth=excluded.slot0_growth,"
            + " slot1_growth=excluded.slot1_growth,"
            + " slot2_growth=excluded.slot2_growth,"
            + " slot3_growth=excluded.slot3_growth,"
            + " updated_at=excluded.updated_at";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, state.accountId());
      ps.setLong(2, characterId);
      ps.setString(3, state.crestId());
      ps.setInt(4, state.starTier());
      ps.setInt(5, state.enhanceLevel());
      ps.setInt(6, state.slotGrowths()[0]);
      ps.setInt(7, state.slotGrowths()[1]);
      ps.setInt(8, state.slotGrowths()[2]);
      ps.setInt(9, state.slotGrowths()[3]);
      ps.setLong(10, nowEpochSec);
      if (ps.executeUpdate() != 1) {
        throw new SQLException("Failed saving l013_crest_advancement");
      }
    }
    mirrorTraits(connection, characterId, state);
  }

  static List<ConsumedMaterial> consumeMaterials(
      Connection connection, long characterId, List<Phase9Wire.Trace> traces,
      int expectedTotal, String globPattern, long nowEpochSec)
      throws SQLException {
    if (traces == null || traces.isEmpty()) {
      throw new IllegalArgumentException("Missing enhance materials");
    }
    Set<String> seenSlots = new HashSet<>();
    int total = 0;
    ConsumedMaterial[] consumed = new ConsumedMaterial[traces.size()];
    for (int i = 0; i < traces.size(); i++) {
      Phase9Wire.Trace trace = traces.get(i);
      validateTrace(trace, seenSlots);
      total = Math.addExact(total, trace.count());
      consumed[i] = takeMaterialSlot(connection, characterId, trace, globPattern, nowEpochSec);
    }
    if (total != expectedTotal) {
      throw new IllegalArgumentException("Material count mismatch: got " + total + ", expected " + expectedTotal);
    }
    return List.of(consumed);
  }

  static long deductGold(Connection connection, long characterId, long goldCost) throws SQLException {
    if (goldCost < 0) {
      throw new IllegalArgumentException("Negative gold cost");
    }
    if (goldCost > 0) {
      String sql = "UPDATE game_character SET gold=gold-? WHERE id=? AND typeof(gold)='integer' AND gold>=?";
      if (update(connection, sql, goldCost, characterId, goldCost) != 1) {
        throw new IllegalArgumentException("Insufficient gold");
      }
    }
    long goldAfter = scalar(connection, "SELECT gold FROM game_character WHERE id=? AND typeof(gold)='integer'", characterId);
    if (hasColumn(connection, "game_character", "dia")) {
      long dia = scalar(connection, "SELECT dia FROM game_character WHERE id=?", characterId);
      StockIdentity.assertWallet(connection, characterId, goldAfter, dia);
    } else if (scalar(
        connection, "SELECT count(*) FROM game_character WHERE id=? AND gold=? AND typeof(gold)='integer'",
        characterId, goldAfter) != 1) {
      throw new IllegalArgumentException("Wallet postcondition failed");
    }
    return goldAfter;
  }

  static long deductEssence(Connection connection, long characterId, int essenceCost)
      throws SQLException {
    if (essenceCost <= 0) {
      throw new IllegalArgumentException("Invalid essence cost");
    }
    if (!tableExists(connection, "p9_goods")) {
      throw new IllegalArgumentException("Missing p9_goods table");
    }
    String sql = "UPDATE p9_goods SET n=n-? WHERE owner=? AND item='P9_Essence' AND n>=?";
    if (update(connection, sql, essenceCost, characterId, essenceCost) != 1) {
      throw new IllegalArgumentException("Insufficient P9_Essence");
    }
    return scalar(
        connection,
        "SELECT coalesce(sum(n),0) FROM p9_goods WHERE owner=? AND item='P9_Essence'",
        characterId);
  }

  static void recordAudit(
      Connection connection, long characterId, int opcode, String requestKey,
      CrestState before, CrestState after, long goldSpent, long goldAfter,
      String materialSummary, List<ConsumedMaterial> materials,
      int essenceSpent, long essenceAfter, long nowEpochSec) throws SQLException {
    if (requestKey != null && !requestKey.isBlank()) {
      long dup = scalar(connection, "SELECT count(*) FROM l013_crest_audit_log WHERE request_key=?", requestKey);
      if (dup > 0) {
        throw new IllegalArgumentException("Duplicate L013 request replay: " + requestKey);
      }
    }
    String sql =
        "INSERT INTO l013_crest_audit_log(account_id,character_id,opcode,crest_id,request_key,"
            + "before_level,after_level,before_growth,after_growth,gold_spent,material_spent,created_at)"
            + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)";
    String keyOrNull = (requestKey == null || requestKey.isBlank()) ? null : requestKey;
    update(connection, sql, after.accountId(), characterId, opcode, after.crestId(), keyOrNull,
        before.enhanceLevel(), after.enhanceLevel(), before.growthSummary(), after.growthSummary(),
        goldSpent, materialSummary, nowEpochSec);
    postLedgerIfEnabled(
        connection, characterId, opcode, requestKey, goldSpent, goldAfter, materials, essenceSpent, essenceAfter);
  }

  private static void postLedgerIfEnabled(
      Connection connection, long characterId, int opcode, String requestKey,
      long goldSpent, long goldAfter, List<ConsumedMaterial> materials,
      int essenceSpent, long essenceAfter) throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled()) {
      return;
    }
    if (goldSpent <= 0 && (materials == null || materials.isEmpty()) && essenceSpent <= 0) {
      return;
    }
    String ledgerKey = (requestKey == null || requestKey.isBlank()) ? null : "l013:" + requestKey;
    UnifiedGameLedgerRepository ledger = new UnifiedGameLedgerRepository(connection, opcode, ledgerKey);
    if (goldSpent > 0) {
      ledger.consume(characterId, "crest_advancement", "GOLD", 0L, goldSpent, goldAfter);
    }
    if (materials != null) {
      for (ConsumedMaterial mat : materials) {
        ledger.consume(
            characterId, "crest_advancement", UnifiedGameLedgerRepository.item(mat.itemId()),
            mat.itemUid(), mat.count(), mat.remaining());
      }
    }
    if (essenceSpent > 0) {
      long essenceUid = 0x4C30313300000000L | (characterId & 0xFFFFFFFFL);
      ledger.consume(
          characterId, "crest_advancement", UnifiedGameLedgerRepository.item("P9_Essence"),
          essenceUid, essenceSpent, essenceAfter);
    }
  }

  private static void validateTrace(Phase9Wire.Trace trace, Set<String> seenSlots) {
    if (trace == null
        || trace.tab() < 0
        || trace.slot() < 0
        || trace.slot() >= 4096
        || trace.count() <= 0
        || trace.count() > 9999) {
      throw new IllegalArgumentException("Invalid material trace");
    }
    if (!seenSlots.add(trace.tab() + ":" + trace.slot())) {
      throw new IllegalArgumentException("Duplicate material slot in enhance request");
    }
  }

  private static ConsumedMaterial takeMaterialSlot(
      Connection connection, long characterId, Phase9Wire.Trace trace,
      String globPattern, long nowEpochSec) throws SQLException {
    MaterialRow row = selectMaterialRow(connection, characterId, trace, globPattern, nowEpochSec);
    boolean hasSerial = hasSerialColumns(connection);
    boolean enforceCustody = hasSerial && UnifiedGameLedgerRepository.enabled();
    long itemUid = resolveItemUid(connection, characterId, row.rowId(), hasSerial, enforceCustody);
    int remaining = row.stackCount() - trace.count();
    String mutation =
        remaining == 0
            ? "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=? AND item_id=? AND equipped=0"
            : "UPDATE character_inventory SET stack_count=stack_count-? WHERE id=? AND character_id=? AND stack_count=? AND item_id=? AND equipped=0";
    int changed =
        remaining == 0
            ? update(connection, mutation, row.rowId(), characterId, row.stackCount(), row.itemId())
            : update(connection, mutation, trace.count(), row.rowId(), characterId, row.stackCount(), row.itemId());
    if (changed != 1) {
      throw new IllegalArgumentException("Concurrent inventory modification on slot " + trace.slot());
    }
    if (enforceCustody) {
      StockIdentity.assertStack(connection, characterId, itemUid, row.itemId(), remaining);
    }
    return new ConsumedMaterial(
        row.rowId(), itemUid, trace.tab(), trace.slot(), row.itemId(), trace.count(), remaining);
  }

  private static MaterialRow selectMaterialRow(
      Connection connection, long characterId, Phase9Wire.Trace trace,
      String globPattern, long nowEpochSec) throws SQLException {
    boolean useItemInfo =
        tableExists(connection, "ItemInfo")
            && hasColumn(connection, "character_inventory", "item_row_id")
            && hasColumn(connection, "ItemInfo", "MaxStackCount");
    boolean useNow = nowEpochSec > 0L;
    String sql = buildMaterialSelectSql(useItemInfo, useNow);
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, trace.tab());
      ps.setInt(3, trace.slot());
      ps.setInt(4, trace.count());
      ps.setString(5, globPattern);
      if (useNow) {
        ps.setLong(6, nowEpochSec);
      }
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Missing or invalid crest material at slot " + trace.slot());
        }
        MaterialRow row = new MaterialRow(rs.getLong(1), rs.getString(2), rs.getInt(3));
        if (rs.next()) {
          throw new IllegalArgumentException("Ambiguous inventory slot " + trace.slot());
        }
        return row;
      }
    }
  }

  private static String buildMaterialSelectSql(boolean useItemInfo, boolean useNow) {
    String nowExpr = useNow ? "julianday(?,'unixepoch')" : "julianday('now')";
    String join = useItemInfo ? " JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id" : "";
    String maxStack =
        useItemInfo
            ? " AND i.MaxStackCount NOT GLOB '*[^0-9]*' AND length(i.MaxStackCount) BETWEEN 1 AND 10"
                + " AND v.stack_count<=CAST(i.MaxStackCount AS INTEGER)"
            : "";
    return "SELECT v.id, v.item_id, v.stack_count FROM character_inventory v"
        + join
        + " WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0"
        + " AND v.stack_count>=? AND v.item_id GLOB ? AND typeof(v.stack_count)='integer'"
        + maxStack
        + " AND (trim(coalesce(v.expire_time,''))='' OR julianday(v.expire_time)>" + nowExpr + ")"
        + " AND (SELECT count(*) FROM character_inventory t WHERE t.character_id=v.character_id"
        + " AND t.tab=v.tab AND t.slot_index=v.slot_index AND t.equipped=0)=1";
  }

  private static long resolveItemUid(
      Connection connection, long characterId, long rowId, boolean hasSerial, boolean enforceCustody)
      throws SQLException {
    if (enforceCustody) {
      return StockIdentity.owned(connection, characterId, rowId);
    }
    if (!hasSerial) {
      return rowId;
    }
    long serialUid =
        scalar(
            connection,
            "SELECT ((COALESCE(item_serial_hi,0)<<32) | (item_serial & 4294967295))"
                + " FROM character_inventory WHERE id=? AND character_id=?",
            rowId, characterId);
    return serialUid != 0L ? serialUid : rowId;
  }

  static FeatureDb.InvRow loadSlotRow(Connection connection, long characterId, int tab, int slot)
      throws SQLException {
    String sql =
        "SELECT id, item_row_id, item_id, stack_count, option_choice"
            + " FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, characterId);
      ps.setInt(2, tab);
      ps.setInt(3, slot);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        FeatureDb.InvRow row =
            new FeatureDb.InvRow(
                rs.getLong(1), slot, tab, rs.getLong(2), rs.getString(3), rs.getInt(4), false, rs.getString(5));
        if (rs.next()) {
          throw new SQLException("Ambiguous inventory slot after commit: " + tab + ":" + slot);
        }
        return row;
      }
    }
  }

  private static boolean hasSerialColumns(Connection connection) throws SQLException {
    return scalar(
        connection,
        "SELECT count(*) FROM pragma_table_info('character_inventory')"
            + " WHERE name IN ('item_serial','item_serial_hi')") == 2L;
  }

  static boolean hasColumn(Connection connection, String tableName, String columnName)
      throws SQLException {
    return scalar(
        connection, "SELECT count(*) FROM pragma_table_info('" + tableName + "') WHERE name=?", columnName) == 1L;
  }

  private static void mirrorTraits(Connection connection, long characterId, CrestState state)
      throws SQLException {
    if (!tableExists(connection, "p9_traits")) {
      return;
    }
    if (state.enhanceLevel() > 0) {
      update(
          connection,
          "INSERT INTO p9_traits(owner,k,v) VALUES(?,?,?)"
              + " ON CONFLICT(owner,k) DO UPDATE SET v=excluded.v",
          characterId,
          "enhance:" + state.crestId(),
          state.enhanceLevel());
    }
    int totalGrowth = state.totalGrowth();
    if (totalGrowth > 0) {
      update(
          connection,
          "INSERT INTO p9_traits(owner,k,v) VALUES(?,?,?)"
              + " ON CONFLICT(owner,k) DO UPDATE SET v=excluded.v",
          characterId,
          "growth:" + state.crestId(),
          totalGrowth);
    } else {
      update(
          connection,
          "DELETE FROM p9_traits WHERE owner=? AND k=?",
          characterId,
          "growth:" + state.crestId());
    }
  }

  static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT 1 FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static int update(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }

  private static long scalar(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static int[] copySlots(int[] source) {
    return Arrays.copyOf(source, L013CrestCurveTable.SLOT_COUNT);
  }
}
