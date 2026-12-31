// 【模块职责】根据角色实际消耗品格，原子登记账号的永久纹章和由此集齐的组合。
// 【上游入口与下游输出】Phase9Expansion 的 0x5B01；写主账本、p4_account_collection，P4 修订触发器更新面板。
// 【线程模型与不变量】只在调用方的写事务执行；一个账号一种纹章只消耗一次，材料不能直接登记。
// 【安全修改指南（供人类与轻量 AI 阅读）】复测同槽跨页、跨账号缺件、最后一件失败、重复和双角色竞争。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.exec;
import static org.jfzr.feature.Phase9Endgame.one;
import static org.jfzr.feature.Phase9Endgame.require;

import java.sql.Connection;
import java.sql.SQLException;
import java.util.List;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.protocol.Packet;
import org.jfzr.util.InventoryTabIndex;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.CollectionPassiveService.Entry;

final class CrestRegistration {
  private static final int TAB = InventoryTabIndex.of("CONSUME_TAB");
  private static final String SLOT = """
      SELECT v.id, v.item_id, v.stack_count, i.UsableInfo_Params_value
      FROM character_inventory v
      JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
      JOIN inventory_tab_map m ON m.tab_value=v.tab AND m.code=i.InventoryTab
      WHERE v.character_id=? AND v.slot_index=? AND v.tab=? AND v.equipped=0 AND v.stack_count>0
        AND i.InventoryTab='CONSUME_TAB' AND i.UsableInfo_UseEffect='REGISTER_CREST'
        AND typeof(v.stack_count)='integer' AND i.MaxStackCount NOT GLOB '*[^0-9]*'
        AND length(i.MaxStackCount) BETWEEN 1 AND 10 AND v.stack_count<=CAST(i.MaxStackCount AS INTEGER)
        AND i.UsableInfo_Params_key='CrestId' AND coalesce(v.expire_time,'')=''
        AND (SELECT count(*) FROM character_inventory t WHERE t.character_id=v.character_id
             AND t.tab=v.tab AND t.slot_index=v.slot_index AND t.equipped=0)=1
      """;
  private static final String HAS = """
      SELECT count(*) FROM p4_account_collection WHERE account_id=? AND category='CREST' AND collection_id=?
      """;
  private static final String RECORD = """
      INSERT INTO p4_account_collection(account_id,category,collection_id) VALUES(?,'CREST',?)
      ON CONFLICT(account_id,category,collection_id) DO NOTHING
      """;

  private record Source(long row, String item, int count, String crest) {}

  private CrestRegistration() {}

  static boolean authoritative(Connection connection) throws SQLException {
    // Old standalone schemas have neither a native effect column nor serial high words.
    // Never reinterpret an incomplete modern record as legacy inventory.
    if (!UnifiedGameLedgerRepository.enabled()) {
      return false;
    }
    long effects = one(connection, "SELECT count(*) FROM pragma_table_info('ItemInfo')"
        + " WHERE name='UsableInfo_UseEffect'");
    long metadata = one(connection, "SELECT count(*) FROM pragma_table_info('character_inventory')"
        + " WHERE name IN ('item_serial_hi','item_row_id','slot_key')");
    if (metadata == 0 && effects == 0) {
      return false;
    }
    require(effects == 1 && metadata == 3 && StockIdentity.hasIdentityColumns(connection));
    return true;
  }

  private static Source resolve(Connection connection, long owner, int slot) throws SQLException {
    require(slot >= 0 && slot < 4096);
    try (var statement = connection.prepareStatement(SLOT)) {
      statement.setLong(1, owner);
      statement.setInt(2, slot);
      statement.setInt(3, TAB);
      try (var rows = statement.executeQuery()) {
        require(rows.next());
        long n = rows.getLong(3);
        require(n > 0 && n <= Integer.MAX_VALUE);
        Source source = new Source(rows.getLong(1), rows.getString(2), (int) n, rows.getString(4));
        require(source.row() > 0 && source.crest() != null && !rows.next());
        return source;
      }
    }
  }

  private static void consume(Connection connection, long owner, Source source, long account)
      throws SQLException {
    String key = "collection:crest:" + account + ":" + source.crest();
    var ledger = new UnifiedGameLedgerRepository(connection, 0x5B01, key);
    long uid = StockIdentity.owned(connection, owner, source.row());
    String action = "UPDATE character_inventory SET stack_count=stack_count-1";
    if (source.count() == 1) {
      action = "DELETE FROM character_inventory";
    }
    String guard = " WHERE id=? AND character_id=? AND stack_count=? AND item_id=? AND equipped=0";
    require(exec(connection, action + guard, source.row(), owner, source.count(), source.item()) == 1);
    int remaining = source.count() - 1;
    StockIdentity.assertStack(connection, owner, uid, source.item(), remaining);
    String asset = UnifiedGameLedgerRepository.item(source.item());
    ledger.consume(owner, "crest", asset, uid, 1, remaining);
  }

  static Packet currentSlot(Database db, long owner, int slot) throws SQLException {
    require(slot >= 0 && slot < 4096 && owner > 0);
    String sql = """
        SELECT id, item_row_id, item_id, stack_count, option_choice
        FROM character_inventory WHERE character_id=? AND slot_index=? AND tab=? AND equipped=0
        """;
    try (var connection = db.open();
        var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      statement.setInt(2, slot);
      statement.setInt(3, TAB);
      FeatureDb.InvRow row;
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return new Packet(60812, BackpackSender.buildEmpty(TAB, slot));
        }
        row = new FeatureDb.InvRow(rows.getLong(1), slot, TAB, rows.getLong(2),
            rows.getString(3), rows.getInt(4), false, rows.getString(5));
        require(!rows.next());
      }
      return new Packet(60812, BackpackSender.buildCommittedDefinition(connection, row));
    }
  }

  private static boolean completed(Connection connection, long account, Entry group) throws SQLException {
    for (String member : group.registrations()) {
      if (one(connection, HAS, account, member) != 1) {
        return false;
      }
    }
    return true;
  }

  static String register(Connection connection, Phase9Endgame game, int slot) throws SQLException {
    Source source = resolve(connection, game.who, slot);
    List<Entry> groups = game.crestGroups(source.crest());
    require(!groups.isEmpty());
    long account = one(connection, "SELECT account_id FROM game_character WHERE id=?", game.who);
    require(account > 0 && one(connection, HAS, account, source.crest()) == 0);
    try {
      consume(connection, game.who, source, account);
    } catch (BusinessRejectionException rejected) {
      throw new IllegalArgumentException("Crest registration refused", rejected);
    }
    require(exec(connection, RECORD, account, source.crest()) == 1);
    for (Entry group : groups) {
      if (completed(connection, account, group)) {
        exec(connection, RECORD, account, group.id());
        require(one(connection, HAS, account, group.id()) == 1);
      }
    }
    CollectionPassiveService.invalidateAccount(account);
    return source.crest();
  }
}
