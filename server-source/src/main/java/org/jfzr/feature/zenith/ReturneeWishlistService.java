/* 【模块职责】读取原版 ReturneeInfo.xml 并持久化管理回归玩家加成与目标装备心愿单保底。
 * 【上游入口与下游输出】读取 Common/Database/ReturneeInfo.xml，读写幂等表 p14_returnee_wishlist。
 * 【线程模型与不变量】策略不可变；数据库写操作走显式连接，达到保底次数必出目标装备并清零进度。
 * 【安全修改指南（供人类与轻量 AI 阅读）】严禁对线上 jfzr.db 跑测试；表结构变更须保持向后兼容。
 */

package org.jfzr.feature.zenith;

import java.io.ByteArrayInputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Pattern;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.feature.WriteTxn;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

public final class ReturneeWishlistService {
  public static final int DEFAULT_PITY_THRESHOLD = 10;
  private static final Pattern CANONICAL_UINT = Pattern.compile("[0-9]{1,6}");
  private static final Pattern GIFT_ID_PATTERN = Pattern.compile("[A-Za-z0-9_]{1,160}");

  public record ReturneeGrade(
      int gradeId, int absentDays, int benefitDays, String giftItemId, int giftCount) {}

  public record ReturneePolicy(
      boolean enabled, double expBonusRate, int extraRewardBoxes, Map<Integer, ReturneeGrade> grades) {}

  public record WishlistStatus(
      long characterId, String targetItemId, int clears, int threshold, boolean guaranteedReady) {}

  public record ClaimReceipt(
      String claimToken,
      long characterId,
      String itemId,
      boolean freshlyGranted,
      long claimedAtMs) {}

  private final ReturneePolicy policy;

  private ReturneeWishlistService(ReturneePolicy policy) {
    this.policy = policy;
  }

  public static ReturneeWishlistService loadFromResourceRoot(Path resourceRoot) throws Exception {
    Path xmlPath = resourceRoot.resolve("Common").resolve("Database").resolve("ReturneeInfo.xml");
    if (!Files.isRegularFile(xmlPath)) {
      throw new IllegalArgumentException("Missing ReturneeInfo.xml: " + xmlPath);
    }
    byte[] raw = Files.readAllBytes(xmlPath);
    byte[] view = ReturneeStockXml.forParser(raw);
    var factory = DocumentBuilderFactory.newInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    var doc = factory.newDocumentBuilder().parse(new ByteArrayInputStream(view));
    var root = (Element) doc.getElementsByTagName("ReturneeInfo").item(0);
    if (root == null) {
      throw new IllegalArgumentException("Missing <ReturneeInfo> root element: " + xmlPath);
    }
    boolean enabled = parseStrictBoolean(root, "IsEnableReturneeSystem");
    double expBonus = parseBoundedDouble(root, "ExpBonusRateForReturnee", 0.0, 10.0);
    int extraBoxes = parseBoundedInt(root, "RewardItemCountForReturnee", 0, 99);
    Map<Integer, ReturneeGrade> grades = new LinkedHashMap<>();
    Element gradeArr = child(root, "ReturneeGradeInfos");
    for (Node n = gradeArr.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (!(n instanceof Element pair) || !"item".equals(pair.getTagName())) {
        continue;
      }
      ReturneeGrade grade = parseGrade(child(pair, "value"));
      if (grades.putIfAbsent(grade.gradeId(), grade) != null) {
        throw new IllegalArgumentException("Duplicate returnee grade Id: " + grade.gradeId());
      }
    }
    if (grades.isEmpty()) {
      throw new IllegalArgumentException("ReturneeGradeInfos must not be empty: " + xmlPath);
    }
    return new ReturneeWishlistService(
        new ReturneePolicy(enabled, expBonus, extraBoxes, Collections.unmodifiableMap(grades)));
  }

  public ReturneePolicy policy() {
    return policy;
  }

  public ReturneeGrade evaluateGrade(int absentDays) {
    if (!policy.enabled() || absentDays <= 0) {
      return null;
    }
    ReturneeGrade best = null;
    for (ReturneeGrade g : policy.grades().values()) {
      if (absentDays >= g.absentDays() && (best == null || g.absentDays() > best.absentDays())) {
        best = g;
      }
    }
    return best;
  }

  public void ensureSchema(Connection conn) throws SQLException {
    try (var st = conn.createStatement()) {
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_returnee_wishlist ("
              + "character_id INTEGER PRIMARY KEY, "
              + "target_item_id TEXT NOT NULL, "
              + "clears INTEGER NOT NULL DEFAULT 0, "
              + "threshold INTEGER NOT NULL DEFAULT 10, "
              + "updated_at_ms INTEGER NOT NULL)");
      st.execute(
          "CREATE TABLE IF NOT EXISTS p14_returnee_wishlist_claim ("
              + "claim_token TEXT PRIMARY KEY, "
              + "character_id INTEGER NOT NULL, "
              + "target_item_id TEXT NOT NULL, "
              + "clears_consumed INTEGER NOT NULL, "
              + "claimed_at_ms INTEGER NOT NULL)");
    }
  }

  @FunctionalInterface
  private interface SqlAction<T> {
    T run() throws SQLException;
  }

  private <T> T inWriteTxn(Connection conn, SqlAction<T> action) throws SQLException {
    if (!conn.getAutoCommit()) {
      return action.run();
    }
    try (WriteTxn tx = WriteTxn.withFiveSecondWait(conn)) {
      T result = action.run();
      tx.commit();
      return result;
    }
  }

  public WishlistStatus setWishlist(
      Connection conn, long characterId, String targetItemId, int threshold, long nowMs)
      throws SQLException {
    if (characterId <= 0 || targetItemId == null || targetItemId.isBlank()
        || threshold < 1 || nowMs < 0) {
      throw new IllegalArgumentException("Invalid wishlist parameters");
    }
    String cleanItem = targetItemId.strip();
    return inWriteTxn(conn, () -> {
      ensureSchema(conn);
      try (var ps = conn.prepareStatement(
          "INSERT INTO p14_returnee_wishlist(character_id,target_item_id,clears,threshold,updated_at_ms) "
              + "VALUES(?,?,0,?,?) ON CONFLICT(character_id) DO UPDATE SET "
              + "clears = CASE WHEN p14_returnee_wishlist.target_item_id = excluded.target_item_id "
              + "THEN p14_returnee_wishlist.clears ELSE 0 END, "
              + "target_item_id = excluded.target_item_id, "
              + "threshold = excluded.threshold, "
              + "updated_at_ms = excluded.updated_at_ms")) {
        ps.setLong(1, characterId);
        ps.setString(2, cleanItem);
        ps.setInt(3, threshold);
        ps.setLong(4, nowMs);
        ps.executeUpdate();
      }
      return readStatus(conn, characterId);
    });
  }

  public WishlistStatus recordStageClear(
      Connection conn, long characterId, boolean isReturnee, long nowMs) throws SQLException {
    if (characterId <= 0 || nowMs < 0) {
      throw new IllegalArgumentException("Invalid stage clear parameters");
    }
    int increment = isReturnee && policy.enabled() ? 2 : 1;
    return inWriteTxn(conn, () -> {
      ensureSchema(conn);
      try (var ps = conn.prepareStatement(
          "UPDATE p14_returnee_wishlist SET clears = clears + ?, updated_at_ms = ? WHERE character_id = ?")) {
        ps.setInt(1, increment);
        ps.setLong(2, nowMs);
        ps.setLong(3, characterId);
        if (ps.executeUpdate() == 0) {
          throw new IllegalStateException("Wishlist not set for character: " + characterId);
        }
      }
      return readStatus(conn, characterId);
    });
  }

  public String claimGuaranteedItem(Connection conn, long characterId, long nowMs) throws SQLException {
    if (characterId <= 0 || nowMs < 0) {
      throw new IllegalArgumentException("Invalid claim parameters");
    }
    String auditToken = "legacy-" + characterId + "-" + nowMs + "-" + UUID.randomUUID();
    return inWriteTxn(conn, () -> {
      ensureSchema(conn);
      return executeFreshClaim(conn, characterId, auditToken, nowMs).itemId();
    });
  }

  public ClaimReceipt claimGuaranteedItemIdempotent(
      Connection conn, long characterId, String claimToken, long nowMs) throws SQLException {
    if (characterId <= 0 || claimToken == null || claimToken.isBlank() || nowMs < 0) {
      throw new IllegalArgumentException("Invalid idempotent claim parameters");
    }
    String token = claimToken.strip();
    return inWriteTxn(conn, () -> claimInsideTxn(conn, characterId, token, nowMs));
  }

  private ClaimReceipt claimInsideTxn(
      Connection conn, long characterId, String token, long nowMs) throws SQLException {
    ensureSchema(conn);
    ClaimReceipt existing = findClaimReceipt(conn, token);
    if (existing != null) {
      return verifyReceiptOwner(existing, characterId, token);
    }
    try {
      return executeFreshClaim(conn, characterId, token, nowMs);
    } catch (SQLException e) {
      if (!isConstraintViolation(e)) {
        throw e;
      }
      ClaimReceipt raced = findClaimReceipt(conn, token);
      if (raced != null) {
        return verifyReceiptOwner(raced, characterId, token);
      }
      throw e;
    } catch (IllegalStateException e) {
      ClaimReceipt raced = findClaimReceipt(conn, token);
      if (raced != null) {
        return verifyReceiptOwner(raced, characterId, token);
      }
      throw e;
    }
  }

  private static ClaimReceipt verifyReceiptOwner(
      ClaimReceipt receipt, long characterId, String token) {
    if (receipt.characterId() != characterId) {
      throw new IllegalArgumentException("Claim token belongs to another character: " + token);
    }
    return receipt;
  }

  private static boolean isConstraintViolation(SQLException e) {
    if ((e.getErrorCode() & 0xFF) == 19) {
      return true;
    }
    String message = e.getMessage();
    return message != null && message.contains("SQLITE_CONSTRAINT");
  }

  public List<ClaimReceipt> listClaimReceipts(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0) {
      throw new IllegalArgumentException("Positive characterId required");
    }
    if (!tableExists(conn, "p14_returnee_wishlist_claim")) {
      return List.of();
    }
    List<ClaimReceipt> out = new ArrayList<>();
    try (var ps = conn.prepareStatement(
        "SELECT claim_token, target_item_id, claimed_at_ms FROM p14_returnee_wishlist_claim "
            + "WHERE character_id = ? ORDER BY claimed_at_ms ASC, claim_token ASC")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(new ClaimReceipt(rs.getString(1), characterId, rs.getString(2), false, rs.getLong(3)));
        }
      }
    }
    return List.copyOf(out);
  }

  private ClaimReceipt findClaimReceipt(Connection conn, String token) throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT character_id, target_item_id, claimed_at_ms "
            + "FROM p14_returnee_wishlist_claim WHERE claim_token = ?")) {
      ps.setString(1, token);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          return null;
        }
        return new ClaimReceipt(token, rs.getLong(1), rs.getString(2), false, rs.getLong(3));
      }
    }
  }

  private ClaimReceipt executeFreshClaim(
      Connection conn, long characterId, String token, long nowMs) throws SQLException {
    WishlistStatus st = readStatus(conn, characterId);
    if (!st.guaranteedReady()) {
      throw new IllegalStateException("Wishlist pity threshold not yet reached");
    }
    resetPityAtomic(conn, characterId, nowMs);
    try (var ins = conn.prepareStatement(
        "INSERT INTO p14_returnee_wishlist_claim"
            + "(claim_token,character_id,target_item_id,clears_consumed,claimed_at_ms) "
            + "VALUES(?,?,?,?,?)")) {
      ins.setString(1, token);
      ins.setLong(2, characterId);
      ins.setString(3, st.targetItemId());
      ins.setInt(4, st.clears());
      ins.setLong(5, nowMs);
      ins.executeUpdate();
    }
    return new ClaimReceipt(token, characterId, st.targetItemId(), true, nowMs);
  }

  private void resetPityAtomic(Connection conn, long characterId, long nowMs) throws SQLException {
    try (var ps = conn.prepareStatement(
        "UPDATE p14_returnee_wishlist SET clears = 0, updated_at_ms = ? "
            + "WHERE character_id = ? AND clears >= threshold")) {
      ps.setLong(1, nowMs);
      ps.setLong(2, characterId);
      if (ps.executeUpdate() != 1) {
        throw new IllegalStateException("Wishlist pity threshold not yet reached");
      }
    }
  }

  public WishlistStatus readStatus(Connection conn, long characterId) throws SQLException {
    if (characterId <= 0) {
      throw new IllegalArgumentException("Positive characterId required");
    }
    if (!tableExists(conn, "p14_returnee_wishlist")) {
      throw new IllegalStateException("Wishlist missing for character: " + characterId);
    }
    try (var ps = conn.prepareStatement(
        "SELECT target_item_id, clears, threshold FROM p14_returnee_wishlist WHERE character_id = ?")) {
      ps.setLong(1, characterId);
      try (var rs = ps.executeQuery()) {
        if (!rs.next()) {
          throw new IllegalStateException("Wishlist missing for character: " + characterId);
        }
        String item = rs.getString(1);
        int clears = rs.getInt(2);
        int threshold = rs.getInt(3);
        return new WishlistStatus(characterId, item, clears, threshold, clears >= threshold);
      }
    }
  }

  private static boolean tableExists(Connection conn, String tableName) throws SQLException {
    try (var ps = conn.prepareStatement(
        "SELECT 1 FROM sqlite_master WHERE type = 'table' AND name = ?")) {
      ps.setString(1, tableName);
      try (var rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static Element child(Element parent, String tag) {
    for (Node n = parent.getFirstChild(); n != null; n = n.getNextSibling()) {
      if (n instanceof Element e && tag.equals(e.getTagName())) {
        return e;
      }
    }
    throw new IllegalArgumentException("Missing tag <" + tag + ">");
  }

  private static ReturneeGrade parseGrade(Element val) {
    int id = parseBoundedInt(val, "Id", 1, 64);
    int absentDays = parseBoundedInt(val, "ReturneePeriod", 1, 3650);
    int benefitDays = parseBoundedInt(val, "ReturneePreferentialDate", 1, 365);
    String giftItemId = parseGiftId(val, "ReturneeGift");
    int giftCount = parseBoundedInt(val, "ReturneeGiftValue", 1, 10000);
    return new ReturneeGrade(id, absentDays, benefitDays, giftItemId, giftCount);
  }

  private static boolean parseStrictBoolean(Element parent, String tag) {
    String raw = attr(parent, tag);
    if ("true".equals(raw)) {
      return true;
    }
    if ("false".equals(raw)) {
      return false;
    }
    throw new IllegalArgumentException("Invalid boolean for <" + tag + ">: " + raw);
  }

  private static double parseBoundedDouble(Element parent, String tag, double min, double max) {
    String raw = attr(parent, tag);
    double value = Double.parseDouble(raw);
    if (!Double.isFinite(value) || value < min || value > max) {
      throw new IllegalArgumentException("Out-of-range double for <" + tag + ">: " + raw);
    }
    return value;
  }

  private static int parseBoundedInt(Element parent, String tag, int min, int max) {
    String raw = attr(parent, tag);
    if (!CANONICAL_UINT.matcher(raw).matches()) {
      throw new IllegalArgumentException("Invalid integer for <" + tag + ">: " + raw);
    }
    int value = Integer.parseInt(raw);
    if (value < min || value > max) {
      throw new IllegalArgumentException("Out-of-range integer for <" + tag + ">: " + raw);
    }
    return value;
  }

  private static String parseGiftId(Element parent, String tag) {
    String gift = attr(parent, tag);
    if (!GIFT_ID_PATTERN.matcher(gift).matches()) {
      throw new IllegalArgumentException("Invalid gift id for <" + tag + ">: " + gift);
    }
    return gift;
  }

  private static String attr(Element parent, String tag) {
    Element el = child(parent, tag);
    String val = el.getAttribute("value");
    if (!el.hasAttribute("value") || val.isBlank()) {
      throw new IllegalArgumentException("Missing or blank value attribute on <" + tag + ">");
    }
    return val;
  }
}
