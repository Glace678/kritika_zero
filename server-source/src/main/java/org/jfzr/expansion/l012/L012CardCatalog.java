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
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.random.RandomGenerator;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.expansion.l012.L012AccountPointLedger.PointTrack;
import org.jfzr.expansion.l012.L012CardEconomyGuard.GradeRule;
import org.jfzr.protocol.OpcodeHash;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;

/** Read-only grade rule catalog and card SQL helpers for {@link L012CardEconomyGuard}. */
final class L012CardCatalog {
  record PendingCard(long cardHash, String expirationTime, int redrawCount) {}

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
      Path cardsXml = resourceRoot.resolve("Common/Database/Cards.xml");
      if (Files.isRegularFile(cardsXml)) {
        loadXmlOverrides(cardsXml, merged);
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

  static PendingCard loadPendingCard(
      Connection connection, long accountId, long oidCard, Instant now) throws SQLException {
    String nowIso = L012CardExpirationCodec.formatUtcIso(now);
    String sql =
        "SELECT card_hash, expiration_time, redraw_count FROM account_login_redraw_card"
            + " WHERE account_id=? AND oid_card=? AND "
            + L012CardExpirationCodec.SQL_ACTIVE_FILTER;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, oidCard);
      ps.setString(3, nowIso);
      try (ResultSet rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalArgumentException("Pending redraw card not found: " + oidCard);
        }
        String rawExpiration = rs.getString(2);
        if (!L012CardExpirationCodec.isActive(rawExpiration, now)) {
          throw new IllegalArgumentException("Pending redraw card expired: " + oidCard);
        }
        return new PendingCard(Integer.toUnsignedLong(rs.getInt(1)), rawExpiration, rs.getInt(3));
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
      Map<String, String> cardGrades,
      String grade,
      String excludeCardId,
      RandomGenerator rng,
      boolean requireAlternative) {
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
    if (requireAlternative && alternatives.isEmpty()) {
      throw new IllegalStateException(
          "No alternative card available in RandomCardInfo for grade " + grade);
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
      Connection connection,
      long accountId,
      long oidCard,
      long newHash,
      int maxRedraw,
      Instant now)
      throws SQLException {
    String nowIso = L012CardExpirationCodec.formatUtcIso(now);
    String sql =
        "UPDATE account_login_redraw_card SET card_hash=?, redraw_count=redraw_count+1"
            + " WHERE account_id=? AND oid_card=? AND redraw_count<? AND "
            + L012CardExpirationCodec.SQL_ACTIVE_FILTER;
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, newHash);
      ps.setLong(2, accountId);
      ps.setLong(3, oidCard);
      ps.setInt(4, maxRedraw);
      ps.setString(5, nowIso);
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
    // INV-06: 无论卡牌是否装配，统一强制 count > count，保留至少 1 张底卡且禁止归零 DELETE。
    String sql =
        "UPDATE account_login_card SET count=count-? WHERE account_id=? AND card_id=? AND count>?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setInt(1, count);
      ps.setLong(2, accountId);
      ps.setString(3, cardId);
      ps.setInt(4, count);
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Insufficient owned cards to preserve base copy: " + cardId);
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

  static List<String> loadStrictGradePool(Connection connection, String grade) throws SQLException {
    String normalized = grade == null ? "" : grade.trim().toUpperCase(Locale.ROOT);
    if (normalized.isEmpty()) {
      throw new IllegalArgumentException("Card grade must not be blank");
    }
    String sql = "SELECT DISTINCT Id FROM RandomCardInfo WHERE upper(trim(Grade))=? ORDER BY Id";
    List<String> pool = new ArrayList<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, normalized);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String id = rs.getString(1);
          if (id != null && !id.isBlank()) {
            pool.add(id);
          }
        }
      }
    }
    return pool;
  }

  static Map<Long, String> loadCardHashMap(Connection connection, String grade)
      throws SQLException {
    String sql = "SELECT DISTINCT Id FROM RandomCardInfo WHERE ? IS NULL OR upper(trim(Grade))=?";
    Map<Long, String> map = new LinkedHashMap<>();
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setString(1, grade);
      ps.setString(2, grade);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          String id = rs.getString(1);
          if (id != null && !id.isBlank()) {
            if (map.put(OpcodeHash.hash(id), id) != null) {
              throw new IllegalStateException("Duplicate card hash in RandomCardInfo: " + id);
            }
          }
        }
      }
    }
    return map;
  }

  static long maxPendingOid(Connection connection, long accountId) throws SQLException {
    String sql = "SELECT coalesce(max(oid_card),0) FROM account_login_redraw_card WHERE account_id=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  static void deletePending(Connection connection, long accountId, long oidCard)
      throws SQLException {
    String sql = "DELETE FROM account_login_redraw_card WHERE account_id=? AND oid_card=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setLong(2, oidCard);
      if (ps.executeUpdate() != 1) {
        throw new IllegalArgumentException("Pending redraw card not found to delete: " + oidCard);
      }
    }
  }
}
