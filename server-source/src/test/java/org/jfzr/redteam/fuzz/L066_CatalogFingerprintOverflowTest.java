// 【模块职责】验证 L066_CatalogFingerprintGuard 在 Long.MAX_VALUE 溢出、禁售标记变更与老 schema 缺列场景下的正确性。
// 【上游入口与下游输出】可独立通过 java -ea 运行，在隔离 /tmp SQLite 夹具上输出结构化通过摘要并在不变量破坏时失败。
// 【线程模型与不变量】单线程确定性回归测试，不触碰生产库；验证零 SUM 溢出异常、SHA-256 稳定性及 'n'/' NO ' 精确触发指纹变更。
// 【安全修改指南（供人类与轻量 AI 阅读）】勿弱化断言；改动目录指纹或 CanSellTotheShop 口径后务必复跑本测试。

package org.jfzr.redteam.fuzz;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Comparator;
import java.util.Properties;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12ContentCatalogDao;
import org.jfzr.redteam.guards.L066_CatalogFingerprintGuard;

public final class L066_CatalogFingerprintOverflowTest {
  private L066_CatalogFingerprintOverflowTest() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("l066-catalog-fp-");
    try {
      verifyOverflowImmunityAndDeterminism(workDir);
      verifyCanSellFlagSensitivity(workDir);
      verifyLegacySchemaFallback(workDir);
      verifyInsertionOrderIndependence(workDir);
      verifyNullArgumentsRejected();
      System.out.println("PASS L066_CatalogFingerprintOverflowTest checks=5");
    } finally {
      deleteRecursively(workDir);
    }
  }

  private static void verifyOverflowImmunityAndDeterminism(Path workDir) throws Exception {
    Database db = openTempDb(workDir.resolve("overflow.sqlite"));
    try {
      P12ContentCatalogDao.applyContentSchema(db);
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE SellItem("
                + "row_id INTEGER PRIMARY KEY, Price_Gold INTEGER, OutputItemStackCount INTEGER)");
        st.execute(
            "CREATE TABLE ItemInfo("
                + "row_id INTEGER PRIMARY KEY, SellPrice INTEGER, CanSellTotheShop TEXT)");
        st.execute(
            "INSERT INTO SellItem(row_id, Price_Gold, OutputItemStackCount) VALUES "
                + "(1, " + Long.MAX_VALUE + ", 1), (2, " + Long.MAX_VALUE + ", 2)");
        st.execute(
            "INSERT INTO ItemInfo(row_id, SellPrice, CanSellTotheShop) VALUES "
                + "(1, " + Long.MAX_VALUE + ", 'true'), (2, " + Long.MAX_VALUE + ", 'true')");
        st.execute(
            "INSERT INTO p12_content_shop_item(shop_entry_id, output_item_id, price, stack_count, source_xml) VALUES "
                + "('e1', 'item1', " + Long.MAX_VALUE + ", 1, 'test.xml'), "
                + "('e2', 'item2', " + Long.MAX_VALUE + ", 1, 'test.xml')");
        st.execute(
            "INSERT INTO p12_content_item_price(item_id, source_xml, sell_price, buy_price, can_sell) VALUES "
                + "('item1', 'test.xml', " + Long.MAX_VALUE + ", 0, 1), "
                + "('item2', 'test.xml', " + Long.MAX_VALUE + ", 0, 1)");
      }

      P12ContentCatalogDao baselineDao = new P12ContentCatalogDao(db);
      boolean baselineOverflowed = false;
      try {
        baselineDao.computeShopCatalogFingerprint();
      } catch (IllegalStateException expected) {
        baselineOverflowed = containsOverflowMessage(expected);
      }
      need(baselineOverflowed, "Expected baseline P12ContentCatalogDao to reproduce SQLite SUM overflow");

      String fp1 = L066_CatalogFingerprintGuard.computeFingerprint(db);
      String fp2 = L066_CatalogFingerprintGuard.computeFingerprint(db);
      need(fp1.startsWith("sha256:") && fp1.length() == 7 + 64, "Invalid SHA-256 fingerprint: " + fp1);
      need(fp1.equals(fp2), "Fingerprint must be deterministic across repeated calls");

      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE SellItem SET OutputItemStackCount = 3 WHERE row_id = 2");
      }
      String fpMutated = L066_CatalogFingerprintGuard.computeFingerprint(db);
      need(!fp1.equals(fpMutated), "Mutating OutputItemStackCount must change fingerprint");
    } finally {
      db.close();
    }
  }

  private static void verifyCanSellFlagSensitivity(Path workDir) throws Exception {
    Database db = openTempDb(workDir.resolve("cansell.sqlite"));
    try {
      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "CREATE TABLE ItemInfo("
                + "row_id INTEGER PRIMARY KEY, SellPrice INTEGER, CanSellTotheShop TEXT)");
        st.execute("INSERT INTO ItemInfo(row_id, SellPrice, CanSellTotheShop) VALUES (1, 100, 'true')");
      }
      String fpTrue = L066_CatalogFingerprintGuard.computeFingerprint(db);

      updateCanSellFlag(db, "'n'");
      String fpN = L066_CatalogFingerprintGuard.computeFingerprint(db);
      need(!fpTrue.equals(fpN), "Changing CanSellTotheShop to 'n' must change fingerprint");

      updateCanSellFlag(db, "'true'");
      need(fpTrue.equals(L066_CatalogFingerprintGuard.computeFingerprint(db)),
          "Restoring CanSellTotheShop to 'true' must restore original fingerprint");

      updateCanSellFlag(db, "' NO '");
      String fpSpacedNo = L066_CatalogFingerprintGuard.computeFingerprint(db);
      need(!fpTrue.equals(fpSpacedNo), "Changing CanSellTotheShop to ' NO ' must change fingerprint");
      need(fpN.equals(fpSpacedNo), "'n' and ' NO ' must normalize to the same unsellable state");

      for (String unsellableLiteral : new String[] {"'false'", "'0'", "'  FaLsE  '", "' N '"}) {
        updateCanSellFlag(db, unsellableLiteral);
        need(fpN.equals(L066_CatalogFingerprintGuard.computeFingerprint(db)),
            "Unsellable literal " + unsellableLiteral + " must match normalized unsellable fingerprint");
      }

      for (String sellableLiteral : new String[] {"''", "NULL", "'yes'", "'1'"}) {
        updateCanSellFlag(db, sellableLiteral);
        need(fpTrue.equals(L066_CatalogFingerprintGuard.computeFingerprint(db)),
            "Sellable literal " + sellableLiteral + " must match normalized sellable fingerprint");
      }
    } finally {
      db.close();
    }
  }

  private static void verifyLegacySchemaFallback(Path workDir) throws Exception {
    Database emptyDb = openTempDb(workDir.resolve("empty.sqlite"));
    String fpEmpty;
    try {
      fpEmpty = L066_CatalogFingerprintGuard.computeFingerprint(emptyDb);
      need(fpEmpty.startsWith("sha256:") && fpEmpty.length() == 7 + 64, "Empty DB fingerprint invalid");
    } finally {
      emptyDb.close();
    }

    Database legacyDb = openTempDb(workDir.resolve("legacy.sqlite"));
    try {
      try (Connection conn = legacyDb.open(); Statement st = conn.createStatement()) {
        st.execute("CREATE TABLE SellItem(Price_Gold INTEGER)");
        st.execute("CREATE TABLE ItemInfo(SellPrice INTEGER)");
        st.execute("INSERT INTO SellItem(Price_Gold) VALUES (" + Long.MAX_VALUE + "), (" + Long.MAX_VALUE + ")");
        st.execute("INSERT INTO ItemInfo(SellPrice) VALUES (" + Long.MAX_VALUE + "), (" + Long.MAX_VALUE + ")");
      }
      String fpLegacy = L066_CatalogFingerprintGuard.computeFingerprint(legacyDb);
      need(!fpEmpty.equals(fpLegacy), "Legacy populated DB must differ from empty DB");

      try (Connection conn = legacyDb.open(); Statement st = conn.createStatement()) {
        st.execute("UPDATE ItemInfo SET SellPrice = 42 WHERE rowid = 1");
      }
      String fpLegacyMutated = L066_CatalogFingerprintGuard.computeFingerprint(legacyDb);
      need(!fpLegacy.equals(fpLegacyMutated), "Mutating legacy ItemInfo.SellPrice must change fingerprint");
    } finally {
      legacyDb.close();
    }
  }

  private static void verifyInsertionOrderIndependence(Path workDir) throws Exception {
    Database dbAsc = openTempDb(workDir.resolve("order_asc.sqlite"));
    Database dbDesc = openTempDb(workDir.resolve("order_desc.sqlite"));
    try {
      seedOrderedCatalog(dbAsc, true);
      seedOrderedCatalog(dbDesc, false);
      String fpAsc = L066_CatalogFingerprintGuard.computeFingerprint(dbAsc);
      String fpDesc = L066_CatalogFingerprintGuard.computeFingerprint(dbDesc);
      need(fpAsc.equals(fpDesc), "Fingerprint must be independent of physical insertion order");
    } finally {
      dbAsc.close();
      dbDesc.close();
    }
  }

  private static void seedOrderedCatalog(Database db, boolean ascending) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE SellItem("
              + "row_id INTEGER PRIMARY KEY, Price_Gold INTEGER, OutputItemStackCount INTEGER)");
      st.execute(
          "CREATE TABLE ItemInfo("
              + "row_id INTEGER PRIMARY KEY, SellPrice INTEGER, CanSellTotheShop TEXT)");
      if (ascending) {
        st.execute("INSERT INTO SellItem VALUES (10, 100, 1), (20, 200, 5)");
        st.execute("INSERT INTO ItemInfo VALUES (10, 50, 'true'), (20, 75, 'n')");
      } else {
        st.execute("INSERT INTO SellItem VALUES (20, 200, 5), (10, 100, 1)");
        st.execute("INSERT INTO ItemInfo VALUES (20, 75, 'n'), (10, 50, 'true')");
      }
    }
  }

  private static void verifyNullArgumentsRejected() throws SQLException {
    boolean dbRejected = false;
    try {
      L066_CatalogFingerprintGuard.computeFingerprint((Database) null);
    } catch (IllegalArgumentException expected) {
      dbRejected = true;
    }
    need(dbRejected, "Null Database must be rejected");

    boolean connRejected = false;
    try {
      L066_CatalogFingerprintGuard.computeFingerprint((Connection) null);
    } catch (IllegalArgumentException expected) {
      connRejected = true;
    }
    need(connRejected, "Null Connection must be rejected");
  }

  private static void updateCanSellFlag(Database db, String sqlLiteral) throws SQLException {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("UPDATE ItemInfo SET CanSellTotheShop = " + sqlLiteral + " WHERE row_id = 1");
    }
  }

  private static Database openTempDb(Path dbPath) {
    return new Database(dbPath.toString(), SoloBalance.from(new Properties()));
  }

  private static boolean containsOverflowMessage(Throwable error) {
    Throwable current = error;
    while (current != null) {
      String msg = current.getMessage();
      if (msg != null && msg.toLowerCase().contains("overflow")) {
        return true;
      }
      current = current.getCause();
    }
    return false;
  }

  private static void need(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteRecursively(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
