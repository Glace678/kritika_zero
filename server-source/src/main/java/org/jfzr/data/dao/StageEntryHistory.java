// 【模块职责】记录角色进入副本时已知的村庄扇区并恢复最近返回点。
// 【上游入口与下游输出】StageLicenseDao 保留原 API；本类只读写真实进入记录。
// 【线程模型与不变量】常规入口独立事务，跨图与调用方事务同提交；未注册扇区不是返回点。
// 【安全修改指南】修改时覆盖可用和未知村庄、重复进入及角色隔离。
package org.jfzr.data.dao;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.Locale;
import java.util.Objects;
import java.util.WeakHashMap;
import org.jfzr.data.Database;
import org.jfzr.feature.WriteTxn;

final class StageEntryHistory {
  private static final String CREATE_ENTRY_INDEX_SQL =
      "CREATE INDEX IF NOT EXISTS idx_character_dungeon_entry_char_id"
          + " ON character_dungeon_entry(character_id, id DESC)";
  private static final String ENTRY_TABLE_EXISTS_SQL =
      "SELECT 1 FROM sqlite_master WHERE type='table' AND name='character_dungeon_entry' LIMIT 1";
  private static final WeakHashMap<Database, IndexState> INDEX_STATES = new WeakHashMap<>();
  private static final String LAST_DEPARTURE = """
      FROM character_dungeon_entry
      WHERE character_id=? AND origin_village IS NOT NULL AND origin_village<>''
      ORDER BY id DESC LIMIT 1
      """;
  private final Database database;
  private final IndexState indexState;

  StageEntryHistory(Database database) {
    this.database = database;
    this.indexState = indexStateFor(database);
  }

  private static synchronized IndexState indexStateFor(Database database) {
    return INDEX_STATES.computeIfAbsent(database, ignored -> new IndexState());
  }

  private void ensureIndex() {
    indexState.ensure(database);
  }

  public void recordEntry(long character, String stage, String difficulty, String village) {
    recordEntry(character, stage, difficulty, village, null);
  }

  public void recordEntry(long character, String stage, String difficulty, String village,
      StageLicenseDao.ReturnPoint point) {
    try (var connection = database.open(); var txn = new WriteTxn(connection)) {
      recordEntry(connection, character, stage, difficulty, village, point);
      txn.commit();
    } catch (SQLException failure) {
      throw new IllegalStateException("Record dungeon entry failed", failure);
    }
  }

  void recordEntry(Connection connection, long character, String stage, String difficulty, String village,
      StageLicenseDao.ReturnPoint point) throws SQLException {
    if (point != null && (point.characterId() != character || !point.village().equals(village))) {
      throw new IllegalArgumentException("Departure point belongs to another character or village");
    }
    ensureIndex();
    String sql = """
        INSERT INTO character_dungeon_entry(
            character_id,stage_id,difficulty,origin_village,origin_sector,origin_x,origin_y,origin_z)
        VALUES(?,?,?,?,?,?,?,?)
        """;
    try (var add = connection.prepareStatement(sql)) {
      add.setLong(1, character);
      add.setString(2, stage);
      add.setString(3, difficulty);
      add.setString(4, village);
      bindDeparture(add, point);
      if (add.executeUpdate() != 1) {
        throw new SQLException("Dungeon departure was not recorded");
      }
    }
  }

  private static void bindDeparture(PreparedStatement add, StageLicenseDao.ReturnPoint point) throws SQLException {
    if (point == null) {
      add.setNull(5, Types.VARCHAR);
      for (int column = 6; column <= 8; column++) {
        add.setNull(column, Types.REAL);
      }
      return;
    }
    add.setString(5, point.sector());
    add.setFloat(6, point.x());
    add.setFloat(7, point.y());
    add.setFloat(8, point.z());
  }

  public StageLicenseDao.ReturnPoint latestOriginPoint(long character, String village) {
    ensureIndex();
    String sql = "SELECT origin_village,origin_sector,origin_x,origin_y,origin_z " + LAST_DEPARTURE;
    try (var connection = database.open(); var find = connection.prepareStatement(sql)) {
      find.setLong(1, character);
      try (var row = find.executeQuery()) {
        // Select the latest departure first; never silently recover coordinates from an older village.
        if (!row.next() || !Objects.equals(village, row.getString(1)) || row.getString(2) == null) {
          return null;
        }
        return registeredPoint(connection, character, village, row);
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read dungeon departure coordinates failed", failure);
    }
  }

  public String latestOriginVillage(long character) {
    ensureIndex();
    String sql = "SELECT origin_village " + LAST_DEPARTURE;
    try (var connection = database.open(); var find = connection.prepareStatement(sql)) {
      find.setLong(1, character);
      try (var rows = find.executeQuery()) {
        return rows.next() ? rows.getString(1) : null;
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Read latest origin village failed", failure);
    }
  }

  private static StageLicenseDao.ReturnPoint registeredPoint(
      Connection connection, long character, String village, ResultSet row) throws SQLException {
    float x = coordinate(row, 3);
    float y = coordinate(row, 4);
    float z = coordinate(row, 5);
    if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) {
      return null;
    }
    String sector = row.getString(2);
    String sql = """
        SELECT 1 FROM StageInfo t JOIN Sector s
          ON s._parent_table='StageInfo' AND s._parent_row_id=CAST(t.row_id AS TEXT)
        WHERE t.Id=? AND t.StageType='VILLAGE' AND s.Id=? LIMIT 1
        """;
    try (var find = connection.prepareStatement(sql)) {
      find.setString(1, village);
      find.setString(2, sector);
      try (var prior = find.executeQuery()) {
        if (!prior.next()) {
          return null;
        }
      }
    }
    return new StageLicenseDao.ReturnPoint(character, village, sector, x, y, z);
  }

  private static float coordinate(ResultSet row, int column) throws SQLException {
    Object stored = row.getObject(column);
    return stored instanceof Number number ? number.floatValue() : Float.NaN;
  }

  private static final class IndexState {
    private volatile boolean ensured;

    void ensure(Database database) {
      if (!ensured) {
        ensureOnce(database);
      }
    }

    private synchronized void ensureOnce(Database database) {
      if (ensured) {
        return;
      }
      try (Connection connection = database.open()) {
        if (!entryTableExists(connection)) {
          return;
        }
        if (database.isReadOnlySnapshot()) {
          ensured = true;
          return;
        }
        createEntryIndex(connection);
        ensured = true;
      } catch (SQLException failure) {
        if (isReadOnlyError(failure)) {
          ensured = true;
          return;
        }
        throw new IllegalStateException("Ensure dungeon entry index failed", failure);
      }
    }

    private static boolean entryTableExists(Connection connection) throws SQLException {
      try (Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery(ENTRY_TABLE_EXISTS_SQL)) {
        return rows.next();
      }
    }

    private static void createEntryIndex(Connection connection) throws SQLException {
      try (WriteTxn txn = new WriteTxn(connection);
          Statement statement = connection.createStatement()) {
        statement.execute(CREATE_ENTRY_INDEX_SQL);
        txn.commit();
      }
    }

    private static boolean isReadOnlyError(SQLException failure) {
      for (Throwable current = failure; current != null; current = current.getCause()) {
        String message = current.getMessage();
        if (message != null && message.toLowerCase(Locale.ROOT).contains("readonly")) {
          return true;
        }
      }
      return false;
    }
  }
}
