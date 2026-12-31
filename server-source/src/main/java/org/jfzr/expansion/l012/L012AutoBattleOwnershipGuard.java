// 【模块职责】在自动对战选牌 (0x034B) 与卡组入槽前，强制校验卡牌目录白名单与账号拥有权并抛出 BusinessRejectionException。
// 【上下游】由 CardSelection (0x034B) 及 L012CardDeckPresetService 调用；兼容 RoomSql/Connection 与 AutoBattleRules/RandomCardInfo。
// 【线程模型与不变量】纯只读校验不写库；缺表、非白名单或 count<=0 一律通过 SocialBody.require 抛出 BusinessRejectionException。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更白名单来源前核对 AutoBattleInfo.xml 与 RandomCardInfo，改后运行 L012DeckPresetAndSynergyTest。
package org.jfzr.expansion.l012;

import static org.jfzr.social.community.SocialBody.require;

import java.lang.reflect.Field;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;

public final class L012AutoBattleOwnershipGuard {
  private static final Logger log = LoggerFactory.getLogger(L012AutoBattleOwnershipGuard.class);
  private static final String ROOM_SQL_CLASS = "org.jfzr.pvp.arena.autobattle.RoomSql";
  private static final Map<Path, Set<String>> AUTOBATTLE_CARD_CACHE = new ConcurrentHashMap<>();

  private L012AutoBattleOwnershipGuard() {}

  public static void clearCache() {
    AUTOBATTLE_CARD_CACHE.clear();
  }

  public static void verifySelectionAllowed(Database db, long accountId, String cardId)
      throws SQLException {
    verifySelectionAllowed(db, accountId, cardId, true);
  }

  public static void verifySelectionAllowed(
      Database db, long accountId, String cardId, boolean adding) throws SQLException {
    require(db != null, "database must not be null");
    try (Connection connection = db.open()) {
      verifySelectionAllowed(connection, accountId, cardId, adding, null);
    }
  }

  public static void verifySelectionAllowed(Connection connection, long accountId, String cardId)
      throws SQLException {
    verifySelectionAllowed(connection, accountId, cardId, true, null);
  }

  public static void verifySelectionAllowed(
      Connection connection, long accountId, String cardId, boolean adding) throws SQLException {
    verifySelectionAllowed(connection, accountId, cardId, adding, null);
  }

  public static void verifySelectionAllowed(
      Connection connection,
      long accountId,
      String cardId,
      boolean adding,
      Collection<String> autoBattleCardPool)
      throws SQLException {
    require(connection != null && accountId > 0, "invalid connection or accountId");
    require(cardId != null && !cardId.isBlank(), "cardId must not be blank");
    if (!adding) {
      return;
    }
    if (autoBattleCardPool != null) {
      require(
          autoBattleCardPool.contains(cardId),
          "card not in AutoBattleRules catalog: " + cardId);
    } else {
      require(
          isInRandomCardCatalog(connection, cardId),
          "card not in RandomCardInfo catalog: " + cardId);
    }
    require(isOwnedByAccount(connection, accountId, cardId), "account does not own card: " + cardId);
  }

  public static void verifySelectionAllowed(
      Object roomSqlOrConnection, long accountId, String cardId, boolean adding)
      throws SQLException {
    verifySelectionAllowed(roomSqlOrConnection, accountId, cardId, adding, null);
  }

  public static void verifySelectionAllowed(
      Object roomSqlOrConnection,
      long accountId,
      String cardId,
      boolean adding,
      Collection<String> autoBattleCardPool)
      throws SQLException {
    if (roomSqlOrConnection instanceof Database db) {
      try (Connection conn = db.open()) {
        verifySelectionAllowed(conn, accountId, cardId, adding, autoBattleCardPool);
      }
      return;
    }
    Connection conn = resolveConnection(roomSqlOrConnection);
    verifySelectionAllowed(conn, accountId, cardId, adding, autoBattleCardPool);
  }

  public static void verifySelectionAllowedWithResourceRoot(
      Object roomSqlOrConnection,
      long accountId,
      String cardId,
      boolean adding,
      String resourceRoot)
      throws SQLException {
    Set<String> pool = loadAutoBattleCardIds(resourceRoot);
    verifySelectionAllowed(
        roomSqlOrConnection, accountId, cardId, adding, pool.isEmpty() ? null : pool);
  }

  public static void verifyOwnedCards(
      Connection connection, long accountId, Collection<String> cardIds) throws SQLException {
    verifyOwnedCards(connection, accountId, cardIds, null);
  }

  public static void verifyOwnedCards(
      Connection connection,
      long accountId,
      Collection<String> cardIds,
      Collection<String> autoBattleCardPool)
      throws SQLException {
    require(cardIds != null, "cardIds must not be null");
    for (String cardId : cardIds) {
      verifySelectionAllowed(connection, accountId, cardId, true, autoBattleCardPool);
    }
  }

  public static void verifyOwnedCards(
      Object roomSqlOrConnection, long accountId, Collection<String> cardIds) throws SQLException {
    verifyOwnedCards(roomSqlOrConnection, accountId, cardIds, null);
  }

  public static void verifyOwnedCards(
      Object roomSqlOrConnection,
      long accountId,
      Collection<String> cardIds,
      Collection<String> autoBattleCardPool)
      throws SQLException {
    if (roomSqlOrConnection instanceof Database db) {
      try (Connection conn = db.open()) {
        verifyOwnedCards(conn, accountId, cardIds, autoBattleCardPool);
      }
      return;
    }
    Connection conn = resolveConnection(roomSqlOrConnection);
    verifyOwnedCards(conn, accountId, cardIds, autoBattleCardPool);
  }

  public static boolean isCardOwnedAndWhitelisted(
      Connection connection, long accountId, String cardId) throws SQLException {
    if (connection == null || accountId <= 0 || cardId == null || cardId.isBlank()) {
      return false;
    }
    return isInRandomCardCatalog(connection, cardId)
        && isOwnedByAccount(connection, accountId, cardId);
  }

  public static Set<String> loadAutoBattleCardIds(String resourceRoot) {
    if (resourceRoot == null || resourceRoot.isBlank()) {
      return Set.of();
    }
    Path xml =
        Path.of(resourceRoot)
            .toAbsolutePath()
            .normalize()
            .resolve("Common/Database/AutoBattleInfo.xml");
    if (!Files.isRegularFile(xml)) {
      return Set.of();
    }
    return AUTOBATTLE_CARD_CACHE.computeIfAbsent(xml, L012AutoBattleOwnershipGuard::parseAutoBattleCards);
  }

  private static Set<String> parseAutoBattleCards(Path xmlPath) {
    try {
      Document doc = secureFactory().newDocumentBuilder().parse(xmlPath.toFile());
      var cardBlocks = doc.getElementsByTagName("Cards");
      Set<String> ids = new LinkedHashSet<>();
      for (int i = 0; i < cardBlocks.getLength(); i++) {
        collectAutoBattleCardKeys(cardBlocks.item(i), ids);
      }
      return Collections.unmodifiableSet(ids);
    } catch (Exception failure) {
      log.warn("[l012-autobattle] failed parsing {}: {}", xmlPath.getFileName(), failure.getMessage());
      return Set.of();
    }
  }

  private static void collectAutoBattleCardKeys(Node cardsNode, Set<String> ids) {
    for (Node child = cardsNode.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (!(child instanceof Element item) || !"item".equals(item.getTagName())) {
        continue;
      }
      for (Node field = item.getFirstChild(); field != null; field = field.getNextSibling()) {
        if (field instanceof Element keyElem && "key".equals(keyElem.getTagName())) {
          String val = keyElem.getAttribute("value");
          if (val != null && !val.isBlank()) {
            ids.add(val.trim());
          }
        }
      }
    }
  }

  private static Connection resolveConnection(Object roomSqlOrConnection) {
    require(roomSqlOrConnection != null, "connection or RoomSql must not be null");
    if (roomSqlOrConnection instanceof Connection conn) {
      return conn;
    }
    require(
        ROOM_SQL_CLASS.equals(roomSqlOrConnection.getClass().getName()),
        "unsupported connection holder: " + roomSqlOrConnection.getClass().getName());
    try {
      Field field = roomSqlOrConnection.getClass().getDeclaredField("connection");
      field.setAccessible(true);
      Object value = field.get(roomSqlOrConnection);
      require(value instanceof Connection, "RoomSql connection is unavailable");
      return (Connection) value;
    } catch (ReflectiveOperationException ex) {
      require(false, "cannot inspect RoomSql connection");
      return null;
    }
  }

  private static boolean isInRandomCardCatalog(Connection connection, String cardId)
      throws SQLException {
    if (!tableExists(connection, "RandomCardInfo")) {
      return false;
    }
    return countMatch(connection, "SELECT count(*) FROM RandomCardInfo WHERE Id=?", cardId) > 0;
  }

  private static boolean isOwnedByAccount(Connection connection, long accountId, String cardId)
      throws SQLException {
    if (!tableExists(connection, "account_login_card")) {
      return false;
    }
    String sql =
        "SELECT count(*) FROM account_login_card WHERE account_id=? AND card_id=? AND count>0";
    return countMatch(connection, sql, accountId, cardId) == 1;
  }

  private static long countMatch(Connection connection, String sql, Object... args)
      throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static boolean tableExists(Connection connection, String tableName) throws SQLException {
    try (PreparedStatement ps =
        connection.prepareStatement(
            "SELECT 1 FROM sqlite_master WHERE type='table' AND name=? LIMIT 1")) {
      ps.setString(1, tableName);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next();
      }
    }
  }

  private static DocumentBuilderFactory secureFactory() {
    DocumentBuilderFactory dbf = DocumentBuilderFactory.newDefaultInstance();
    try {
      dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      dbf.setXIncludeAware(false);
      dbf.setExpandEntityReferences(false);
      dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    } catch (ParserConfigurationException | IllegalArgumentException invalid) {
      throw new IllegalStateException("Cannot restrict AutoBattle XML parser", invalid);
    }
    return dbf;
  }
}
