// 【模块职责】记录地面物品、属性、回放与落袋前的所有者归属。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

final class GroundLootPersistence {
  private static final WeakHashMap<Database, Boolean> RUN_SERIAL_COLUMN_CACHE =
      new WeakHashMap<>();
  private static final WeakHashMap<Database, Boolean> STATUS_SOURCE_COLUMN_CACHE =
      new WeakHashMap<>();
  private static final AtomicLong RUN_SERIAL_PROBE_COUNT = new AtomicLong();
  private static final AtomicLong STATUS_SOURCE_PROBE_COUNT = new AtomicLong();
  static List<MonsterLootDao.Ground> persistGroundDrops(
      Connection connection,
      long character,
      String run,
      String sector,
      int serial,
      float x,
      float y,
      float z,
      int rank,
      List<MonsterLootDao.Item> items)
      throws Exception {
    var ground = new ArrayList<MonsterLootDao.Ground>();
    boolean withRunSerial = hasRunSerialColumn(connection);
    int ordinal = 0;

    for (MonsterLootDao.Item item : items) {
      if (item.count() > 0 && (!item.id().equals("Gold") || item.gold() > 0L)) {
        Integer runSerial = withRunSerial ? nextRunSerial(connection, character, run) : null;
        long id = insertGroundItem(connection, character, run, sector, serial, ordinal++,
            runSerial, x, y, z, rank, item);
        persistGroundItemStatuses(connection, id, item);
        MonsterLootDao.Ground drop = runSerial != null
            ? new MonsterLootDao.Ground(id, character, run, sector, serial, item, x, y, z, rank,
                "GROUND", runSerial)
            : new MonsterLootDao.Ground(id, character, run, sector, serial, item, x, y, z, rank,
                "GROUND");
        drop.serial();
        ground.add(drop);
      }
    }

    return ground;
  }

  static boolean hasRunSerialColumn(Database database, Connection connection) throws SQLException {
    return hasCachedColumn(database, connection, RUN_SERIAL_COLUMN_CACHE,
        RUN_SERIAL_PROBE_COUNT, "PRAGMA table_info(monster_ground_loot)", "run_serial");
  }

  static boolean hasRunSerialColumn(Connection connection) throws SQLException {
    return probeTableColumn(connection, RUN_SERIAL_PROBE_COUNT,
        "PRAGMA table_info(monster_ground_loot)", "run_serial");
  }

  static long runSerialProbeCount() {
    return RUN_SERIAL_PROBE_COUNT.get();
  }

  private static int nextRunSerial(Connection connection, long character, String run)
      throws SQLException {
    String sql = "SELECT COALESCE(MAX(run_serial),0)+1 FROM monster_ground_loot"
        + " WHERE character_id=? AND run_id=?";
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, character);
      query.setString(2, run);
      try (var rows = query.executeQuery()) {
        long next = rows.next() ? rows.getLong(1) : 1L;
        if (next < 1L || next > MonsterLootDao.MAX_RUN_SERIAL) {
          throw new IllegalStateException("Ground-loot serial space exhausted");
        }
        return (int) next;
      }
    }
  }

  static boolean hasStatusSourceColumn(Database database, Connection connection)
      throws SQLException {
    return hasCachedColumn(database, connection, STATUS_SOURCE_COLUMN_CACHE,
        STATUS_SOURCE_PROBE_COUNT, "PRAGMA table_info(monster_ground_status)", "source");
  }

  static boolean hasStatusSourceColumn(Connection connection) throws SQLException {
    return probeTableColumn(connection, STATUS_SOURCE_PROBE_COUNT,
        "PRAGMA table_info(monster_ground_status)", "source");
  }

  static long statusSourceProbeCount() {
    return STATUS_SOURCE_PROBE_COUNT.get();
  }

  private static boolean hasCachedColumn(
      Database database,
      Connection connection,
      WeakHashMap<Database, Boolean> cache,
      AtomicLong probeCounter,
      String pragmaSql,
      String columnName)
      throws SQLException {
    if (database != null) {
      synchronized (cache) {
        if (Boolean.TRUE.equals(cache.get(database))) {
          return true;
        }
      }
    }
    boolean exists = probeTableColumn(connection, probeCounter, pragmaSql, columnName);
    if (exists && database != null) {
      synchronized (cache) {
        cache.put(database, Boolean.TRUE);
      }
    }
    return exists;
  }

  private static boolean probeTableColumn(
      Connection connection, AtomicLong probeCounter, String pragmaSql, String columnName)
      throws SQLException {
    probeCounter.incrementAndGet();
    try (var statement = connection.createStatement();
        var rows = statement.executeQuery(pragmaSql)) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  static void persistGroundItemStatuses(
      Connection connection, long id, MonsterLootDao.Item item) throws Exception {
    if (item.status().isEmpty()) {
      return;
    }
    boolean withSource = hasStatusSourceColumn(connection);
    String sql = withSource
        ? "INSERT INTO monster_ground_status(loot_id,status_key,value,source) VALUES(?,?,?,?)"
        : "INSERT INTO monster_ground_status(loot_id,status_key,value) VALUES(?,?,?)";
    try (var insert = connection.prepareStatement(sql)) {
      insert.setLong(1, id);
      for (var entry : item.status().entrySet()) {
        insert.setString(2, entry.getKey());
        insert.setDouble(3, entry.getValue());
        if (withSource) {
          insert.setString(4, item.statusSource(entry.getKey()));
        }
        if (insert.executeUpdate() != 1) {
          throw new SQLException("Ground loot status was not persisted");
        }
      }
    }
    verifyGroundStatuses(connection, id, item, withSource);
  }

  // A single readback binds all rolled attributes to this generated ground identity.
  private static void verifyGroundStatuses(
      Connection db, long id, MonsterLootDao.Item item, boolean withSource) throws SQLException {
    var remaining = new HashMap<>(item.status());
    String sql = withSource
        ? "SELECT status_key,value,source FROM monster_ground_status WHERE loot_id=?"
        : "SELECT status_key,value FROM monster_ground_status WHERE loot_id=?";
    try (var query = db.prepareStatement(sql)) {
      query.setLong(1, id);
      try (var rows = query.executeQuery()) {
        verifyGroundStatusRows(rows, remaining, item, withSource);
      }
    }
    if (!remaining.isEmpty()) {
      throw new SQLException("Ground loot status was not persisted");
    }
  }

  private static void verifyGroundStatusRows(
      ResultSet rows, Map<String, Double> remaining, MonsterLootDao.Item item, boolean withSource)
      throws SQLException {
    while (rows.next()) {
      String key = rows.getString(1);
      Double expected = remaining.remove(key);
      double value = rows.getDouble(2);
      if (rows.wasNull() || expected == null || value != expected) {
        throw new SQLException("Ground loot status was not persisted");
      }
      if (withSource && !item.statusSource(key).equals(rows.getString(3))) {
        throw new SQLException("Ground loot status source was not persisted");
      }
    }
  }

  static long insertGroundItem(
      Connection connection,
      long character,
      String run,
      String sector,
      int serial,
      int ordinal,
      Integer runSerial,
      float x,
      float y,
      float z,
      int rank,
      MonsterLootDao.Item item)
      throws Exception {
    String sql = runSerial != null
        ? "INSERT INTO monster_ground_loot(character_id,run_id,sector_id,npc_serial,ordinal,"
            + "item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level,run_serial)"
            + " VALUES(?,?,?,?,?,?,?,?,?,'',?,?,?,?,?,?)"
        : "INSERT INTO monster_ground_loot(character_id,run_id,sector_id,npc_serial,ordinal,"
            + "item_id,quantity,gold,grade,status_xml,x,y,z,npc_rank,enhance_level)"
            + " VALUES(?,?,?,?,?,?,?,?,?,'',?,?,?,?,?)";
    long id;
    try (PreparedStatement insertMonsterGroundLoot = connection.prepareStatement(sql, 1)) {
      GroundLootCatalog.identity(insertMonsterGroundLoot, character, run, sector, serial);
      insertMonsterGroundLoot.setInt(5, ordinal);
      insertMonsterGroundLoot.setString(6, item.id());
      insertMonsterGroundLoot.setInt(7, item.count());
      insertMonsterGroundLoot.setLong(8, item.gold());
      insertMonsterGroundLoot.setString(9, item.grade());
      insertMonsterGroundLoot.setFloat(10, x);
      insertMonsterGroundLoot.setFloat(11, y);
      insertMonsterGroundLoot.setFloat(12, z);
      insertMonsterGroundLoot.setInt(13, rank);
      insertMonsterGroundLoot.setInt(14, item.enhanceLevel());
      if (runSerial != null) {
        insertMonsterGroundLoot.setInt(15, runSerial);
      }
      if (insertMonsterGroundLoot.executeUpdate() != 1) {
        throw new SQLException("Ground loot row was not persisted");
      }

      try (ResultSet rows3 = insertMonsterGroundLoot.getGeneratedKeys()) {
        if (!rows3.next()) {
          throw new IllegalStateException("Missing loot identity");
        }

        id = rows3.getLong(1);
      }
    }

    requireGroundIdentity(connection, id, character, run, sector, serial, ordinal);
    return id;
  }

  private static void requireGroundIdentity(Connection db, long id, long character,
      String run, String sector, int serial, int ordinal) throws SQLException {
    String sql = """
        SELECT id FROM monster_ground_loot
        WHERE character_id=? AND run_id=? AND sector_id=? AND npc_serial=? AND ordinal=?
        """;
    try (var query = db.prepareStatement(sql)) {
      GroundLootCatalog.identity(query, character, run, sector, serial);
      query.setInt(5, ordinal);
      try (var rows = query.executeQuery()) {
        if (!rows.next() || rows.getLong(1) != id || rows.next()) {
          throw new SQLException("Ground loot row was not persisted");
        }
      }
    }
  }

  static void recordDeath(Connection db, long character, String run, String sector, int serial,
      String npc) throws SQLException {
    try (var receipt = db.prepareStatement("INSERT INTO monster_loot_death VALUES(?,?,?,?,?)")) {
      GroundLootCatalog.identity(receipt, character, run, sector, serial);
      receipt.setString(5, npc);
      if (receipt.executeUpdate() != 1) {
        throw new SQLException("Ground loot death receipt was not persisted");
      }
    }
    String sql = """
        SELECT npc_id FROM monster_loot_death
        WHERE character_id=? AND run_id=? AND sector_id=? AND npc_serial=?
        """;
    try (var query = db.prepareStatement(sql)) {
      GroundLootCatalog.identity(query, character, run, sector, serial);
      try (var rows = query.executeQuery()) {
        if (!rows.next() || !npc.equals(rows.getString(1)) || rows.next()) {
          throw new SQLException("Ground loot death receipt was not persisted");
        }
      }
    }
  }

  static boolean alreadyDropped(Connection db, long character, String run, String sector, int serial)
      throws SQLException {
    String sql = """
        SELECT 1 FROM monster_loot_death WHERE character_id=? AND run_id=? AND sector_id=? AND npc_serial=?
        """;
    try (var query = db.prepareStatement(sql)) {
      GroundLootCatalog.identity(query, character, run, sector, serial);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  static int purgeRun(Database db, long characterId, String runId) {
    if (db == null || characterId <= 0L || runId == null || runId.isBlank()) {
      return 0;
    }
    try (var connection = db.open(); var txn = WriteTxn.withFiveSecondWait(connection)) {
      int deleted = deleteByRun(connection,
          "DELETE FROM monster_ground_status WHERE loot_id IN"
              + " (SELECT id FROM monster_ground_loot WHERE character_id=? AND run_id=?)",
          characterId, runId);
      deleted += deleteByRun(connection,
          "DELETE FROM monster_ground_loot WHERE character_id=? AND run_id=?",
          characterId, runId);
      deleted += deleteByRun(connection,
          "DELETE FROM monster_loot_death WHERE character_id=? AND run_id=?",
          characterId, runId);
      txn.commit();
      return deleted;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Purge monster loot run failed: char=" + characterId + " run=" + runId, failure);
    }
  }

  static int purgeCharacter(Database db, long characterId) {
    if (db == null || characterId <= 0L) {
      return 0;
    }
    try (var connection = db.open(); var txn = WriteTxn.withFiveSecondWait(connection)) {
      int deleted = purgeCharacterInTxn(connection, characterId);
      txn.commit();
      return deleted;
    } catch (Exception failure) {
      throw new IllegalStateException(
          "Purge monster loot character failed: char=" + characterId, failure);
    }
  }

  static int purgeStaleCharacters(Database db) {
    if (db == null) {
      return 0;
    }
    try (var connection = db.open(); var txn = WriteTxn.withFiveSecondWait(connection)) {
      if (!tableExists(connection, "monster_ground_loot")
          || !tableExists(connection, "monster_loot_death")
          || !tableExists(connection, "monster_ground_status")
          || !tableExists(connection, "game_character")) {
        txn.commit();
        return 0;
      }
      int deleted = 0;
      for (long characterId : findStaleCharacterIds(connection)) {
        deleted += purgeCharacterInTxn(connection, characterId);
      }
      try (var orphanStatus = connection.createStatement()) {
        deleted += orphanStatus.executeUpdate(
            "DELETE FROM monster_ground_status WHERE loot_id NOT IN"
                + " (SELECT id FROM monster_ground_loot)");
      }
      txn.commit();
      return deleted;
    } catch (Exception failure) {
      throw new IllegalStateException("Purge stale character monster loot failed", failure);
    }
  }

  private static int purgeCharacterInTxn(Connection connection, long characterId)
      throws SQLException {
    int deleted = deleteByCharacter(connection,
        "DELETE FROM monster_ground_status WHERE loot_id IN"
            + " (SELECT id FROM monster_ground_loot WHERE character_id=?)",
        characterId);
    deleted += deleteByCharacter(connection,
        "DELETE FROM monster_ground_loot WHERE character_id=?", characterId);
    deleted += deleteByCharacter(connection,
        "DELETE FROM monster_loot_death WHERE character_id=?", characterId);
    return deleted;
  }

  private static Set<Long> findStaleCharacterIds(Connection connection) throws SQLException {
    var stale = new LinkedHashSet<Long>();
    LocalDateTime now = LocalDateTime.now();
    String sql = """
        SELECT DISTINCT ids.character_id, ch.id, ch.delete_at
        FROM (
          SELECT character_id FROM monster_ground_loot
          UNION
          SELECT character_id FROM monster_loot_death
        ) ids
        LEFT JOIN game_character ch ON ch.id = ids.character_id
        """;
    try (var statement = connection.createStatement(); var rows = statement.executeQuery(sql)) {
      while (rows.next()) {
        long charId = rows.getLong(1);
        rows.getLong(2);
        if (rows.wasNull() || isExpiredDeleteAt(rows.getString(3), now)) {
          stale.add(charId);
        }
      }
    }
    return stale;
  }

  private static boolean isExpiredDeleteAt(String deleteAt, LocalDateTime now) {
    if (deleteAt == null || deleteAt.isBlank()) {
      return false;
    }
    try {
      return !LocalDateTime.parse(deleteAt).isAfter(now);
    } catch (DateTimeParseException ignored) {
      return false;
    }
  }

  private static boolean tableExists(Connection connection, String table) throws SQLException {
    try (var query = connection.prepareStatement(
        "SELECT 1 FROM sqlite_schema WHERE type='table' AND name=? COLLATE NOCASE")) {
      query.setString(1, table);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int deleteByRun(Connection connection, String sql, long characterId, String runId)
      throws SQLException {
    try (var stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      stmt.setString(2, runId);
      return stmt.executeUpdate();
    }
  }

  private static int deleteByCharacter(Connection connection, String sql, long characterId)
      throws SQLException {
    try (var stmt = connection.prepareStatement(sql)) {
      stmt.setLong(1, characterId);
      return stmt.executeUpdate();
    }
  }
}
