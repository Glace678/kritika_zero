// 【职责】锁定 p14_permanent_vehicle 权威建表外键级联契约，并建立无外键漂移守卫基线。
// 【上下游】在 PRAGMA foreign_keys=ON 隔离 SQLite 库上校验 PermanentVehicleCollection 公开建表与外键检测方法。
// 【线程模型与不变量】每次运行使用独立临时库；删号级联仅清除目标账号载具，漂移建表必被检测为 false。
// 【复核】编译后独立运行 org.jfzr.hardening.L131VehicleSchemaFkDriftTest 与 org.jfzr.feature.VehicleRideStateRegression。

package org.jfzr.hardening;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import org.jfzr.data.Database;
import org.jfzr.data.dao.PermanentVehicleCollection;

public final class L131VehicleSchemaFkDriftTest {
  private static final String DRIFTED_VEHICLE_DDL =
      """
      CREATE TABLE IF NOT EXISTS p14_permanent_vehicle (
        account_id INTEGER NOT NULL,
        vehicle_id TEXT NOT NULL,
        source_uid INTEGER NOT NULL UNIQUE,
        PRIMARY KEY (account_id, vehicle_id)
      )
      """;

  private static int assertions;

  private L131VehicleSchemaFkDriftTest() {}

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
    assertions++;
  }

  private static long countVehiclesForAccount(Connection connection, long accountId)
      throws SQLException {
    String sql = "SELECT count(*) FROM p14_permanent_vehicle WHERE account_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static void verifyForeignKeysEnabled(Connection connection, String label)
      throws SQLException {
    try (var st = connection.createStatement();
        var rs = st.executeQuery("PRAGMA foreign_keys")) {
      check(rs.next() && rs.getInt(1) == 1, label + " must enforce PRAGMA foreign_keys=ON");
    }
  }

  private static void verifyAuthoritativeCascadeContract(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("authoritative-fk.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection connection = db.open();
          var st = connection.createStatement()) {
        verifyForeignKeysEnabled(connection, "authoritative db");
        check(
            !PermanentVehicleCollection.hasAccountCascadeForeignKey(connection),
            "missing table must return false without throwing");

        PermanentVehicleCollection.ensurePermanentVehicleTable(connection);
        PermanentVehicleCollection.ensurePermanentVehicleTable(connection);
        check(
            PermanentVehicleCollection.hasAccountCascadeForeignKey(connection),
            "authoritative table must expose ON DELETE CASCADE FK to account(id)");

        st.execute("INSERT INTO account(id, login, password_hash) VALUES (1001, 'l131_fk_one', '')");
        st.execute("INSERT INTO account(id, login, password_hash) VALUES (1002, 'l131_fk_two', '')");
        st.execute(
            "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
                + "VALUES (1001, 'Vehicle_Cascade_A', 50001)");
        st.execute(
            "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
                + "VALUES (1002, 'Vehicle_Cascade_B', 50002)");
        check(countVehiclesForAccount(connection, 1001) == 1, "account 1001 vehicle seeded");
        check(countVehiclesForAccount(connection, 1002) == 1, "account 1002 vehicle seeded");

        st.execute("DELETE FROM account WHERE id=1001");
        check(
            countVehiclesForAccount(connection, 1001) == 0,
            "deleting account 1001 must cascade-delete its p14_permanent_vehicle rows");
        check(
            countVehiclesForAccount(connection, 1002) == 1,
            "deleting account 1001 must not affect unrelated account 1002 vehicles");
      }
    } finally {
      deleteSqliteFiles(dbPath);
    }
  }

  private static void verifyDriftedSchemaDetection(Path tmpDir) throws Exception {
    Path dbPath = tmpDir.resolve("drifted-no-fk.db");
    try (Database db = new Database(dbPath.toString())) {
      db.applySchema();
      try (Connection connection = db.open();
          var st = connection.createStatement()) {
        verifyForeignKeysEnabled(connection, "drifted db");
        st.execute(DRIFTED_VEHICLE_DDL);
        check(
            !PermanentVehicleCollection.hasAccountCascadeForeignKey(connection),
            "drifted VehicleRideStore-style DDL without FK must be detected as false");

        st.execute("INSERT INTO account(id, login, password_hash) VALUES (2001, 'l131_drift', '')");
        st.execute(
            "INSERT INTO p14_permanent_vehicle(account_id, vehicle_id, source_uid) "
                + "VALUES (2001, 'Vehicle_Orphan_A', 60001)");
        check(countVehiclesForAccount(connection, 2001) == 1, "drifted vehicle row seeded");

        st.execute("DELETE FROM account WHERE id=2001");
        check(
            countVehiclesForAccount(connection, 2001) == 1,
            "drifted schema leaves orphan row after account deletion");
      }
    } finally {
      deleteSqliteFiles(dbPath);
    }
  }

  private static void deleteSqliteFiles(Path dbPath) throws IOException {
    Files.deleteIfExists(dbPath);
    Files.deleteIfExists(Path.of(dbPath + "-wal"));
    Files.deleteIfExists(Path.of(dbPath + "-shm"));
  }

  public static void main(String[] args) throws Exception {
    Path tmpDir = Files.createTempDirectory("l131-vehicle-fk-drift-");
    try {
      verifyAuthoritativeCascadeContract(tmpDir);
      verifyDriftedSchemaDetection(tmpDir);
    } finally {
      Files.deleteIfExists(tmpDir);
    }
    System.out.println("L131VehicleSchemaFkDriftTest PASS assertions=" + assertions);
  }
}
