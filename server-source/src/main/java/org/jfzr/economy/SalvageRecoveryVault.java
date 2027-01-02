// 【模块职责】为经核实的单机分解保留最多64件可恢复装备；兑现时原子退料、退费、还原。
// 【上游入口与下游输出】普通 DisassembleService 同事务记录；后续通过明确授权的服务命令赎回。
// 【线程模型与不变量】只使用 BEGIN IMMEDIATE；重复、超容量、缺料、身份冲突和字节差异都拒绝。
// 【安全修改指南】不是商人回购或原生UI；不放宽珠子、无标签属性、跨角色所有权或协议保护。
package org.jfzr.economy;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;

public final class SalvageRecoveryVault {
  private static final String ENABLED = "jfzr.p14.salvageRecoveryVault";
  private static final int ORIGINAL_SALVAGE_REASON = 0x6F6B;
  private static final String LEDGER_ACCOUNT = "salvage";
  private static final String NOT_EXPIRED =
      "(coalesce(expire_time,'')='' OR julianday(expire_time)>julianday('now'))";
  private final Database db;

  public record Offer(long ticket, String item, int plus, int originalFee) {}
  public record Recovered(FeatureDb.InvRow item, long wallet, List<RewardInventory.Removed> returnedMaterials) {
    public Recovered {
      returnedMaterials = List.copyOf(returnedMaterials);
    }
  }

  public SalvageRecoveryVault(Database db) {
    this.db = db;
  }

  static boolean enabled(Database db) {
    return db.solo().enabled() && UnifiedGameLedgerRepository.enabled() && Boolean.getBoolean(ENABLED);
  }

  static void prepare(Connection connection, long owner, int count) throws SQLException {
    SalvageVaultSnapshot.makeTables(connection);
    SalvageVaultSnapshot.verifySchema(connection);
    SalvageVaultSnapshot.ensureCapacity(connection, owner, count);
  }

  static int prepareForSalvage(Connection connection, long owner, int requestedCount) throws SQLException {
    SalvageVaultSnapshot.makeTables(connection);
    SalvageVaultSnapshot.verifySchema(connection);
    return SalvageVaultSnapshot.prepareSalvageCapacity(connection, owner, requestedCount);
  }

  static boolean isRecoverable(
      Connection connection, long owner, long instance, Map<String, Integer> plannedOutput)
      throws SQLException {
    if (!SalvageVaultSnapshot.isRecoverable(connection, owner, instance)) {
      return false;
    }
    if (!isCertifiedMaterial(connection, "Event_Bind_EnhanceStone")) {
      return false;
    }
    for (var item : plannedOutput.entrySet()) {
      if (item.getValue() == null || item.getValue() <= 0 || !isCertifiedMaterial(connection, item.getKey())) {
        return false;
      }
    }
    return true;
  }

  record Staged(SalvageVaultSnapshot.StagedSnapshot snapshot, Map<String, Integer> output) {}

  static Staged stage(
      Connection connection, long owner, long instance, int fee, Map<String, Integer> output)
      throws SQLException {
    if (output.isEmpty()) {
      throw new IllegalArgumentException("No proven original salvage output");
    }
    for (var item : output.entrySet()) {
      verifyMaterial(connection, item.getKey());
    }
    return new Staged(SalvageVaultSnapshot.stage(connection, owner, instance, fee), Map.copyOf(output));
  }

  static void commitStaged(Connection connection, Staged staged) throws SQLException {
    long ticket = SalvageVaultSnapshot.persist(connection, staged.snapshot());
    for (var item : staged.output().entrySet()) {
      SalvageVaultSnapshot.requireOne(EconomyTransaction.change(connection, """
          INSERT INTO p14_salvage_recovery_return(ticket,item_id,qty) VALUES(?,?,?)
          """, ticket, item.getKey(), item.getValue()));
    }
  }

  static void store(Connection connection, long owner, long instance, int fee, Map<String, Integer> output)
      throws SQLException {
    commitStaged(connection, stage(connection, owner, instance, fee, output));
  }

  public List<Offer> offers(long authorizedOwner) throws SQLException {
    requireEnabled(authorizedOwner);
    try (var connection = db.open()) {
      if (!StockIdentity.table(connection, "p14_salvage_recovery")) {
        return List.of();
      }
      return offers(connection, authorizedOwner);
    }
  }

  private static List<Offer> offers(Connection connection, long owner) throws SQLException {
    var out = new ArrayList<Offer>();
    String kind = "";
    if (MerchantRecoveryVault.exists(connection)) {
      kind = " AND NOT EXISTS(SELECT 1 FROM p14_merchant_recovery m WHERE m.ticket=v.ticket)";
    }
    String sql = "SELECT ticket,item_id,enhance_level,fee FROM p14_salvage_recovery v"
        + " WHERE character_id=?" + kind + " ORDER BY ticket DESC LIMIT 64";
    try (var read = connection.prepareStatement(sql)) {
      read.setLong(1, owner);
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          out.add(new Offer(rows.getLong(1), rows.getString(2), rows.getInt(3), rows.getInt(4)));
        }
      }
    }
    return List.copyOf(out);
  }

  public Recovered restore(long authorizedOwner, long ticketId) throws Exception {
    requireEnabled(authorizedOwner);
    if (ticketId <= 0) {
      throw new IllegalArgumentException("Unknown active salvage recovery");
    }
    return EconomyTransaction.write(db, connection -> returnLocked(connection, authorizedOwner, ticketId));
  }

  private void requireEnabled(long owner) {
    if (owner <= 0 || !enabled(db)) {
      throw new IllegalArgumentException("Salvage recovery is not enabled for this character");
    }
  }

  private static Recovered returnLocked(Connection connection, long owner, long id) throws Exception {
    if (!StockIdentity.table(connection, "p14_salvage_recovery")) {
      throw new IllegalArgumentException("No collected salvage recovery");
    }
    SalvageVaultSnapshot.verifySchema(connection);
    if (MerchantRecoveryVault.isMerchant(connection, id)) {
      throw new IllegalArgumentException("Merchant recovery needs its matching purchase");
    }
    var ticket = SalvageVaultSnapshot.stored(connection, owner, id);
    SalvageVaultSnapshot.checkDestination(connection, ticket);
    String request = "salvage-return:" + owner + ":" + id;
    var ledger = new UnifiedGameLedgerRepository(connection, ORIGINAL_SALVAGE_REASON, request);
    var changed = new ArrayList<RewardInventory.Removed>();
    for (var material : due(connection, id).entrySet()) {
      changed.addAll(returnMaterial(connection, ledger, owner, material.getKey(), material.getValue()));
    }
    long gold = EconomyTransaction.gold(connection, owner, ticket.fee());
    if (ticket.fee() > 0) {
      ledger.grant(owner, LEDGER_ACCOUNT, "GOLD", 0, ticket.fee(), gold);
    }
    SalvageVaultSnapshot.restore(connection, ticket);
    String asset = UnifiedGameLedgerRepository.item(ticket.item().itemId());
    ledger.grant(owner, LEDGER_ACCOUNT, asset, ticket.uid(), 1, 1);
    SalvageVaultSnapshot.requireOne(EconomyTransaction.change(connection,
        "DELETE FROM p14_salvage_recovery WHERE ticket=? AND character_id=?", id, owner));
    StockIdentity.assertStack(connection, owner, ticket.uid(), ticket.item().itemId(), 1);
    return new Recovered(ticket.item(), gold, changed);
  }

  private static Map<String, Integer> due(Connection connection, long ticket) throws SQLException {
    var output = new LinkedHashMap<String, Integer>();
    try (var read = connection.prepareStatement("""
        SELECT item_id,qty FROM p14_salvage_recovery_return WHERE ticket=? ORDER BY item_id
        """)) {
      read.setLong(1, ticket);
      try (var rows = read.executeQuery()) {
        while (rows.next()) {
          output.put(rows.getString(1), rows.getInt(2));
        }
      }
    }
    if (output.isEmpty()) {
      throw new IllegalArgumentException("Recovery would lack its material compensation");
    }
    return output;
  }

  private static List<RewardInventory.Removed> returnMaterial(
      Connection connection, UnifiedGameLedgerRepository ledger, long owner, String key, int qty)
      throws Exception {
    verifyMaterial(connection, key);
    var before = boundMaterialUids(connection, owner, key, qty);
    long available = RewardInventory.count(connection, owner, key);
    var result = RewardInventory.remove(connection, owner, key, qty);
    int moved = 0;
    for (var change : result) {
      long uid = before.getOrDefault(change.before().id(), 0L);
      int count = change.after() == null ? 0 : change.after().count();
      int used = change.before().count() - count;
      StockIdentity.assertStack(connection, owner, uid, key, count);
      ledger.consume(owner, LEDGER_ACCOUNT, UnifiedGameLedgerRepository.item(key), uid, used, count);
      moved = Math.addExact(moved, used);
    }
    if (moved != qty || RewardInventory.count(connection, owner, key) != available - qty) {
      throw new SQLException("Salvage recovery did not return the same materials");
    }
    return result;
  }

  private static Map<Long, Long> boundMaterialUids(Connection connection, long owner, String key, int requested)
      throws SQLException {
    var known = new HashMap<Long, Long>();
    String expiry = TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? " AND (COALESCE(expire_time,'')='' OR julianday(expire_time)>julianday('now'))"
        : "";
    String sql = "SELECT id,stack_count FROM character_inventory"
        + " WHERE character_id=? AND item_id=? AND equipped=0 AND slot_index>=0"
        + expiry
        + " ORDER BY tab,slot_index,id";
    int left = requested;
    try (var scan = connection.prepareStatement(sql)) {
      scan.setLong(1, owner);
      scan.setString(2, key);
      try (var rows = scan.executeQuery()) {
        while (left > 0 && rows.next()) {
          long id = rows.getLong(1);
          int amount = rows.getInt(2);
          if (amount <= 0) {
            throw new IllegalArgumentException("Invalid material stack");
          }
          known.put(id, StockIdentity.owned(connection, owner, id));
          left -= Math.min(left, amount);
        }
      }
    }
    if (left != 0) {
      throw new IllegalArgumentException("Missing granted materials to return");
    }
    return known;
  }

  private static void verifyMaterial(Connection connection, String key) throws SQLException {
    if (!isCertifiedMaterial(connection, key)) {
      throw new IllegalArgumentException("Uncertified salvage compensation material");
    }
  }

  private static boolean isCertifiedMaterial(Connection connection, String key) throws SQLException {
    return SalvageVaultSnapshot.count(connection, """
        SELECT count(*) FROM ItemInfo WHERE Id=? AND InventoryTab IN ('MATERIAL_TAB','CONSUME_TAB')
        AND CAST(MaxStackCount AS INTEGER)>1 AND COALESCE(EquipInfo_EquipPart,'')=''
        """, key) == 1;
  }
}
