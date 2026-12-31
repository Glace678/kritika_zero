// 【模块职责】加载只读卡牌品级规则目录（默认原版契约与可选 Cards.xml 覆盖）并查询 RandomCardInfo/卡牌持仓。
// 【上下游】仅供同包 L012CardEconomyGuard 调用；只读访问 Cards.xml、RandomCardInfo 与 p9_card_deck_slot。
// 【线程模型与不变量】无可变静态缓存；所有数据库查询复用调用方事务连接，品级成本必须为正整数。
// 【修改后的验证入口】运行 python3 server-source/build.py 与 org.jfzr.expansion.L012EconomyAndLedgerTest。
package org.jfzr.expansion.l012;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Random;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.expansion.l012.L012AccountPointLedger.PointTrack;
import org.jfzr.expansion.l012.L012CardEconomyGuard.GradeRule;
import org.jfzr.protocol.OpcodeHash;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/** Read-only grade rule catalog and card SQL helpers for {@link L012CardEconomyGuard}. */
final class L012CardCatalog {
  record PendingCard(long cardHash, int redrawCount) {}

  private L012CardCatalog() {}

  static Map<String, GradeRule> defaultRules() {
    Map<String, GradeRule> map = new LinkedHashMap<>();
    map.put("LOW", new GradeRule("LOW", PointTrack.NORMAL, 1, 1, 3, 3));
    map.put("MIDDLE", new GradeRule("MIDDLE", PointTrack.NORMAL, 2, 2, 6, 6));
    map.put("HIGH", new GradeRule("HIGH", PointTrack.NORMAL, 5, 3, 15, 15));
    map.put("RARE", new GradeRule("RARE", PointTrack.GOLD, 1, 1, 3, 3));
    map.put("GOLD", new GradeRule("GOLD", PointTrack.GOLD, 1, 1, 3, 3));
    map.put("LEGENDARY", new GradeRule("LEGENDARY", PointTrack.GOLD, 2, 2, 6, 6));
    map.put("MYTH", new GradeRule("MYTH", PointTrack.MYTH, 1, 1, 3, 3));
    return map;
  }

  static Map<String, GradeRule> loadRules(Path resourceRoot) {
    Map<String, GradeRule> merged = new LinkedHashMap<>(defaultRules());
    if (resourceRoot != null) {
      Path collectionXml = resourceRoot.resolve("Common/Database/CardCollectionInfo_CN.xml");
      if (Files.isRegularFile(collectionXml)) {
        loadXmlOverrides(collectionXml, merged);
      }
      Path commonCardsXml = resourceRoot.resolve("Common/Database/Cards.xml");
      if (Files.isRegularFile(commonCardsXml)) {
        loadXmlOverrides(commonCardsXml, merged);
      }
      Path appleCardsXml = resourceRoot.resolve("AppleMain/Cards.xml");
      if (Files.isRegularFile(appleCardsXml)) {
        loadXmlOverrides(appleCardsXml, merged);
      }
    }
    return merged;
  }

  private static void loadXmlOverrides(Path xmlPath, Map<String, GradeRule> target) {
    try {
      DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
      factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      Document doc = factory.newDocumentBuilder().parse(xmlPath.toFile());
      NodeList items = doc.getElementsByTagName("GradeRule");
      for (int i = 0; i < items.getLength(); i++) {
        parseRuleElement((Element) items.item(i), xmlPath, target);
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Failed reading read-only card catalog: " + xmlPath, failure);
    }
  }

  private static void parseRuleElement(
      Element el, Path xmlPath, Map<String, GradeRule> target) {
    String grade = el.getAttribute("grade").trim().toUpperCase(Locale.ROOT);
    if (grade.isEmpty()) {
      return;
    }
    PointTrack track = PointTrack.valueOf(el.getAttribute("track").trim().toUpperCase(Locale.ROOT));
    int yield = Integer.parseInt(el.getAttribute("disassembleYield").trim());
    int redraw = Integer.parseInt(el.getAttribute("redrawCost").trim());
    int make = Integer.parseInt(el.getAttribute("makeCost").trim());
    int makeRandom = Integer.parseInt(el.getAttribute("makeRandomCost").trim());
    if (yield <= 0 || redraw <= 0 || make <= 0 || makeRandom <= 0) {
      throw new IllegalArgumentException("Non-positive card economy cost in " + xmlPath);
    }
    target.put(grade, new GradeRule(grade, track, yield, redraw, make, makeRandom));
  }

  static PendingCard loadPendingCard(Connection connection, long accountId, long oidCard)
      throws SQLException {
    String sql =
        "SELECT card_hash, redraw_count FROM account_login_redraw_card"
            + " WHERE account_id=? AND oid_card=? AND expiration_time IS NULL";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, oidCard);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Pending redraw card not found: " + oidCard);
        }
        return new PendingCard(rs.getLong(1), rs.getInt(2));
      }
    }
  }

  static Map<String, String> loadRandomCardGrades(Connection connection) throws SQLException {
    Map<String, String> result = new LinkedHashMap<>();
    String sql = "SELECT DISTINCT Id, Grade FROM RandomCardInfo ORDER BY Id";
    try (PreparedStatement ps = connection.prepareStatement(sql);
        ResultSet rs = ps.executeQuery()) {
      while (rs.next()) {
        String id = rs.getString(1);
        String grade = rs.getString(2);
        if (id != null && !id.isBlank() && grade != null && !grade.isBlank()) {
          result.put(id, grade.trim().toUpperCase(Locale.ROOT));
        }
      }
    }
    return result;
  }

  static String resolveCardIdByHash(Map<String, String> cardGrades, long cardHash) {
    String matched = null;
    for (String id : cardGrades.keySet()) {
      if (OpcodeHash.hash(id) != cardHash) {
        continue;
      }
      if (matched != null) {
        throw new IllegalStateException("Ambiguous card_hash in RandomCardInfo: " + cardHash);
      }
      matched = id;
    }
    if (matched == null) {
      throw new IllegalArgumentException("Unknown card_hash in RandomCardInfo: " + cardHash);
    }
    return matched;
  }

  static String pickSameGradeCard(
      Map<String, String> cardGrades, String grade, String excludeCardId, Random rng) {
    List<String> allInGrade = new ArrayList<>();
    List<String> alternatives = new ArrayList<>();
    for (Map.Entry<String, String> entry : cardGrades.entrySet()) {
      if (!grade.equals(entry.getValue())) {
        continue;
      }
      allInGrade.add(entry.getKey());
      if (excludeCardId == null || !excludeCardId.equals(entry.getKey())) {
        alternatives.add(entry.getKey());
      }
    }
    if (allInGrade.isEmpty()) {
      throw new IllegalStateException("No cards configured in RandomCardInfo for grade " + grade);
    }
    List<String> pool = alternatives.isEmpty() ? allInGrade : alternatives;
    return pool.get(rng.nextInt(pool.size()));
  }

  static String findCardGrade(Connection connection, String cardId) throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT Grade FROM RandomCardInfo WHERE Id=? LIMIT 1")) {
      ps.setString(1, cardId);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Card not found in RandomCardInfo: " + cardId);
        }
        String grade = rs.getString(1);
        if (grade == null || grade.isBlank()) {
          throw new IllegalStateException("Blank grade in RandomCardInfo for card: " + cardId);
        }
        return grade.trim().toUpperCase(Locale.ROOT);
      }
    }
  }

  static int updateRedrawRow(
      Connection connection, long accountId, long oidCard, long newHash, int maxRedraw)
      throws SQLException {
    String sql =
        "UPDATE account_login_redraw_card SET card_hash=?, redraw_count=redraw_count+1"
            + " WHERE account_id=? AND oid_card=? AND redraw_count<? AND expiration_time IS NULL";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, newHash);
      ps.setLong(2, accountId);
      ps.setLong(3, oidCard);
      ps.setInt(4, maxRedraw);
      return ps.executeUpdate();
    }
  }

  static void mintCardInTxn(Connection connection, long accountId, String cardId, int count)
      throws SQLException {
    String sql =
        "INSERT INTO account_login_card(account_id, card_id, count) VALUES(?,?,?)"
            + " ON CONFLICT(account_id, card_id) DO UPDATE SET count=count+excluded.count";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, cardId);
      ps.setInt(3, count);
      ps.executeUpdate();
    }
  }

  static void decrementOwnedCard(Connection connection, long accountId, String cardId, int count)
      throws SQLException {
    boolean equipped = isCardEquipped(connection, accountId, cardId);
    // INV-06: 无论单卡是否装配在激活或非激活预设中，统一强制 count > n 保留至少 1 张图鉴底卡，禁止归零 DELETE。
    String sql =
        "UPDATE account_login_card SET count=count-? WHERE account_id=? AND card_id=? AND count>?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, count);
      ps.setLong(2, accountId);
      ps.setString(3, cardId);
      ps.setInt(4, count);
      if (ps.executeUpdate() != 1) {
        String reason =
            equipped
                ? "Cannot disassemble last copy of equipped card across presets: " + cardId
                : "Insufficient duplicate cards to preserve base copy (INV-06): " + cardId;
        throw new IllegalStateException(reason);
      }
    }
  }

  static int countDuplicateCardsByGrade(Connection connection, long accountId, String grade)
      throws SQLException {
    String sql =
        "SELECT count FROM account_login_card WHERE account_id=? AND count>1"
            + " AND card_id IN (SELECT Id FROM RandomCardInfo WHERE Grade=?)";
    int total = 0;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, grade);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          total = Math.addExact(total, rs.getInt(1) - 1);
        }
      }
    }
    return total;
  }

  static void trimDuplicateCardsByGrade(Connection connection, long accountId, String grade)
      throws SQLException {
    String sql =
        "UPDATE account_login_card SET count=1 WHERE account_id=? AND count>1"
            + " AND card_id IN (SELECT Id FROM RandomCardInfo WHERE Grade=?)";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, grade);
      ps.executeUpdate();
    }
  }

  static boolean isCardEquipped(Connection connection, long accountId, String cardId)
      throws SQLException {
    return isCardInDeckTable(connection, "p9_card_deck_slot", accountId, cardId)
        || isCardInDeckTable(connection, "l012_card_deck_preset_slot", accountId, cardId);
  }

  private static boolean isCardInDeckTable(
      Connection connection, String tableName, long accountId, String cardId) throws SQLException {
    if (!L012AccountPointLedger.tableExists(connection, tableName)) {
      return false;
    }
    String sql = "SELECT count(*) FROM " + tableName + " WHERE account_id=? AND card_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, cardId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() && rs.getInt(1) > 0;
      }
    }
  }
}
