/* 【模块职责】把明确的永久坐骑兑换物登记为账号资格，不激活坐骑。
 * 【上游入口与下游输出】已有普通 UseItem 在事务中调用；结果由同账号提交回读验真。
 * 【线程模型与不变量】只在已有 BEGIN IMMEDIATE 下消耗一件旧 UID 并双录；不接受临时槽。
 * 【安全修改指南】只扩展已核授权的原版目录；勿从乘骑请求推断持有，也勿补未经核验的客户端帧。
 */

package org.jfzr.data.dao;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.HexFormat;
import org.jfzr.data.Database;
import org.jfzr.economy.zenith.StockIdentity;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;

public final class PermanentVehicleCollection {
  static final String EFFECT = "ADD_VEHICLE_COLLECTION";
  private static final String FLAG = "jfzr.p14.permanentVehiclePreflight";
  private static final String TEST_FLAG = "jfzr.test.permanentVehicleFixture";
  private static final int LIMIT = 128 * 1024;
  private static final String PIN = "4a846f9007532517d4b3fcc4ef338f87244e23dd349720740a1ff84f6cb3c654";
  private static final String CATALOG = "Common/Database/VehicleCollectionInfo_CN.xml";
  private static final String HAS = """
      SELECT count(*) FROM p14_permanent_vehicle v
      JOIN game_character c ON c.account_id=v.account_id
      WHERE c.id=? AND c.account_id=? AND c.delete_at IS NULL AND v.vehicle_id=?
      """;
  private static final String STOCK = """
      SELECT (v.item_serial_hi<<32)|(v.item_serial&4294967295)
      FROM character_inventory v
      JOIN game_character c ON c.id=v.character_id
      JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
      WHERE v.id=? AND c.id=? AND c.account_id=? AND c.delete_at IS NULL
        AND v.equipped=0 AND v.stack_count=1
        AND v.slot_index>=0 AND coalesce(v.expire_time,'')=''
        AND i.InventoryTab='CONSUME_TAB' AND i.UsableInfo_UseEffect='ADD_VEHICLE_COLLECTION'
        AND i.UsableInfo_Params_key='VehicleId' AND i.UsableInfo_Params_value=?
      """;
  private static final String ACTIVE_TRADE = """
      SELECT count(*) FROM p12_trade_escrow
      WHERE state IN ('OPEN','LOCKED') AND (initiator_id=? OR partner_id=?)
      """;

  public record Scope(long account, Path resources) {}

  private PermanentVehicleCollection() {}

  public static boolean enabled() {
    return Boolean.getBoolean(FLAG);
  }

  private static boolean canonical(Path root, String vehicle) throws Exception {
    if (!vehicle.matches("[A-Za-z0-9_]{1,128}")) {
      return false;
    }
    Path base = root.toRealPath();
    Path file = base.resolve(CATALOG);
    if (!Files.isRegularFile(file) || !file.toRealPath().equals(file)) {
      return false;
    }
    byte[] raw;
    try (var input = Files.newInputStream(file)) {
      raw = input.readNBytes(LIMIT + 1);
    }
    if (raw.length > LIMIT
        || !PIN.equals(HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw)))) {
      return false;
    }
    String xml = new String(raw, StandardCharsets.UTF_8);
    var infos = QuestRulesDao.parse(xml.startsWith("\uFEFF") ? xml.substring(1) : xml)
        .child("VehicleCollectionInfo").child("VehicleInfos");
    return infos.children().stream().filter(pair -> vehicle.equals(pair.value("key"))
        && "pair".equals(pair.type()) && !pair.child("value").value("NpcId").isBlank()
        && !pair.child("value").value("RideType").isBlank()).count() == 1;
  }

  static boolean verified(Scope scope, String vehicle, QuestRulesDao.Value definition) throws Exception {
    if (scope == null || scope.account() <= 0 || vehicle == null || !definition.child("ExpireInfo").empty()) {
      return false;
    }
    try {
      return canonical(scope.resources(), vehicle);
    } catch (IOException unavailable) {
      return false;
    }
  }

  static long eligible(Connection connection, Scope scope, long owner, FeatureDb.InvRow source, String vehicle)
      throws SQLException {
    if (!UnifiedGameLedgerRepository.enabled() || !StockIdentity.hasIdentityColumns(connection)
        || !StockIdentity.table(connection, "p12_trade_escrow")) {
      return 0;
    }
    long uid = scalar(connection, STOCK, source.id(), owner, scope.account(), vehicle);
    boolean duplicate = StockIdentity.table(connection, "p14_permanent_vehicle")
        && scalar(connection, HAS, owner, scope.account(), vehicle) != 0;
    if (uid == 0 || duplicate || StockIdentity.owned(connection, owner, source.id()) != uid
        || scalar(connection, ACTIVE_TRADE, owner, owner) != 0) {
      return 0;
    }
    return uid;
  }

  static void registerFixture(
      Connection connection, Scope scope, long owner, FeatureDb.InvRow source, String vehicle, long uid)
      throws SQLException {
    if (!Boolean.getBoolean(TEST_FLAG) || scalar(connection, """
          SELECT count(*) FROM p14_test_vehicle_fixture
          WHERE account_id=? AND character_id=? AND purpose='permanent-vehicle-smoke-v1'
          """, scope.account(), owner) != 1) {
      throw new IllegalStateException("Vehicle mutation is available only to the isolated authored fixture");
    }
    ensurePermanentVehicleTable(connection);
    transferRegistration(connection, scope, owner, source, vehicle, uid);
  }

  public static void ensurePermanentVehicleTable(Connection connection) throws SQLException {
    try (var statement = connection.createStatement()) {
      statement.execute("""
          CREATE TABLE IF NOT EXISTS p14_permanent_vehicle(
            account_id INTEGER NOT NULL REFERENCES account(id) ON DELETE CASCADE,
            vehicle_id TEXT NOT NULL, source_uid INTEGER NOT NULL UNIQUE,
            PRIMARY KEY(account_id,vehicle_id))
          """);
    }
  }

  public static boolean hasAccountCascadeForeignKey(Connection connection) throws SQLException {
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery("PRAGMA foreign_key_list('p14_permanent_vehicle')")) {
      while (rows.next()) {
        if ("account".equalsIgnoreCase(rows.getString("table"))
            && "account_id".equalsIgnoreCase(rows.getString("from"))
            && "id".equalsIgnoreCase(rows.getString("to"))
            && "CASCADE".equalsIgnoreCase(rows.getString("on_delete"))) {
          return true;
        }
      }
      return false;
    }
  }

  private static void transferRegistration(
      Connection connection, Scope scope, long owner, FeatureDb.InvRow source, String vehicle, long uid)
      throws SQLException {
    String delete = "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=1 AND equipped=0";
    if (update(connection, delete, source.id(), owner) != 1) {
      throw new SQLException("Vehicle voucher changed during registration");
    }
    String save = "INSERT INTO p14_permanent_vehicle(account_id,vehicle_id,source_uid) VALUES (?,?,?)";
    if (update(connection, save, scope.account(), vehicle, uid) != 1) {
      throw new SQLException("Vehicle collection was not saved");
    }
    StockIdentity.assertStack(connection, owner, uid, source.itemId(), 0);
    var journal = new UnifiedGameLedgerRepository(connection, 0xBBC1, "vehicle:permanent:" + uid);
    journal.consume(owner, "vehicle_collection", UnifiedGameLedgerRepository.item(source.itemId()), uid, 1, 0);
  }

  public static boolean registered(Database db, Scope scope, long owner, String vehicle) {
    if (scope == null || scope.account() <= 0 || owner <= 0) {
      return false;
    }
    try (var connection = db.open()) {
      return StockIdentity.table(connection, "p14_permanent_vehicle")
          && scalar(connection, HAS, owner, scope.account(), vehicle) == 1;
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read committed vehicle registration", failure);
    }
  }

  private static long scalar(Connection connection, String sql, Object... values) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < values.length; i++) {
        statement.setObject(i + 1, values[i]);
      }
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return 0;
        }
        long value = rows.getLong(1);
        if (rows.next()) {
          throw new SQLException("Non-unique vehicle registration source");
        }
        return value;
      }
    }
  }

  private static int update(Connection connection, String sql, Object... values) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < values.length; i++) {
        statement.setObject(i + 1, values[i]);
      }
      return statement.executeUpdate();
    }
  }
}
