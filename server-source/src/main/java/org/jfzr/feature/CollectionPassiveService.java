// 【模块职责】用原收藏目录计算账号已解锁集合的被动属性。
// 【上游入口与下游输出】资源 SDB 建目录；p4_account_collection 记录解锁，角色属性读取账号集合。
// 【线程模型与不变量】账号归属决定范围；重复解锁不会叠加另一个持久记录。
// 【安全修改指南（供人类与轻量 AI 阅读）】补收藏条目先核对原有 ID 与属性，不凭展示奖励发放。

package org.jfzr.feature;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

/**
 * Authoritative account-wide passive collection bonuses parsed directly from native CN SDB
 * collection definitions (Pet / Crest / NpcSummon / Transform).
 */
public final class CollectionPassiveService {
  private static final Logger log = LoggerFactory.getLogger(CollectionPassiveService.class);

  public enum Category {
    PET("PetCollectionInfo_CN.xml"),
    CREST("CrestCollectionInfo_CN.xml"),
    NPC_SUMMON("NpcSummonCollectionInfo_CN.xml"),
    TRANSFORM("TransformCollectionInfo_CN.xml");

    public final String fileName;

    Category(String fileName) {
      this.fileName = fileName;
    }
  }

  public record Entry(
      Category category,
      String id,
      Set<String> targetItems,
      Map<String, Double> rewardStatus,
      Set<String> registrations) {

    public Entry(Category category, String id, Set<String> targetItems, Map<String, Double> rewardStatus) {
      this(category, id, targetItems, rewardStatus, Set.of());
    }
  }

  private static final Map<Path, Map<String, Entry>> CATALOG_CACHE = new ConcurrentHashMap<>();
  private static final Map<Path, Map<String, Map<String, Double>>> CARD_CATALOG_CACHE =
      new ConcurrentHashMap<>();

  private CollectionPassiveService() {}

  public static Map<String, Entry> catalog(String resourceRoot) {
    if (resourceRoot == null || resourceRoot.isBlank()) {
      return Map.of();
    }

    Path key = Path.of(resourceRoot).toAbsolutePath().normalize();
    return CATALOG_CACHE.computeIfAbsent(key, CollectionPassiveService::loadCatalog);
  }

  public static Map<String, Map<String, Double>> cardCatalog(String resourceRoot) {
    if (resourceRoot == null || resourceRoot.isBlank()) {
      return Map.of();
    }

    Path key = Path.of(resourceRoot).toAbsolutePath().normalize();
    return CARD_CATALOG_CACHE.computeIfAbsent(key, CollectionPassiveService::loadCardCatalog);
  }

  public static void invalidateAccount(long accountId) {
    CollectionPassiveCache.invalidateAccount(accountId);
  }

  static void invalidateForCharacter(Connection connection, long characterId) throws SQLException {
    CollectionPassiveCache.invalidateForCharacter(connection, characterId);
  }

  public static void invalidateAll() {
    CollectionPassiveCache.invalidateAll();
  }

  public static long cacheHits() {
    return CollectionPassiveCache.hits();
  }

  public static long cacheMisses() {
    return CollectionPassiveCache.misses();
  }

  private static void appendCollectionStatus(Element item, Map<String, Double> status) {
    Element reward = firstChild(item, "RewardStatus");
    if (reward == null) {
      return;
    }
    for (Node rn = reward.getFirstChild(); rn != null; rn = rn.getNextSibling()) {
      if (!(rn instanceof Element pair) || !"item".equals(pair.getTagName())) {
        continue;
      }

      appendStatusPair(pair, status);
    }
  }

  private static void appendStatusPair(Element pair, Map<String, Double> status) {
    String name = childAttr(pair, "key");
    String literal = childAttr(pair, "value");
    if (name == null || name.isBlank() || literal == null || literal.isBlank()) {
      return;
    }
    double amount;
    try {
      amount = Double.parseDouble(literal.trim());
    } catch (NumberFormatException invalid) {
      throw new IllegalArgumentException("Invalid collection status", invalid);
    }
    if (!Double.isFinite(amount)) {
      throw new IllegalArgumentException("Non-finite collection status");
    }
    if (amount != 0.0) {
      status.merge(name, amount, CollectionPassiveService::finiteSum);
    }
  }

  private static Entry readCollectionEntry(Element item, Category cat, String id) {
    Set<String> targets = collectionTargets(firstChild(item, "TargetItemIds"));
    Map<String, Double> status = new LinkedHashMap<>();
    appendCollectionStatus(item, status);
    return new Entry(cat, id, targets, Map.copyOf(status));
  }

  private static Set<String> collectionTargets(Element targetList) {
    if (targetList == null) {
      return Set.of();
    }
    Set<String> targets = new LinkedHashSet<>();
    for (Node node = targetList.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (!(node instanceof Element element) || !"item".equals(element.getTagName())) {
        continue;
      }
      String attribute = element.getAttribute("value");
      if (attribute != null && !attribute.isBlank()) {
        targets.add(attribute);
      }
    }
    return Set.copyOf(targets);
  }

  private static void readCollectionCategory(
      org.w3c.dom.Document doc, Category cat, Map<String, Entry> out) {
    var collections = doc.getElementsByTagName("Collections");
    for (int index = 0; index < collections.getLength(); index++) {
      readCollectionItems(collections.item(index), cat, out);
    }
  }

  private static void readCollectionItems(Node parent, Category category, Map<String, Entry> out) {
    for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (!(child instanceof Element item) || !"item".equals(item.getTagName())) {
        continue;
      }
      String id = childAttr(item, "Id");
      if (id != null && !id.isBlank()) {
        out.put(category.name() + ":" + id, readCollectionEntry(item, category, id));
      }
    }
  }

  private static String readCollectionXml(Path xmlPath) throws Exception {
    byte[] raw = Files.readAllBytes(xmlPath);
    String text;
    if ((raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE)) {
      text = new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
    } else {
      if ((raw.length >= 3
          && (raw[0] & 0xFF) == 0xEF
          && (raw[1] & 0xFF) == 0xBB
          && (raw[2] & 0xFF) == 0xBF)) {
        text = new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
      } else {
        text = new String(raw, StandardCharsets.UTF_8);
      }
    }

    int lt = text.indexOf('<');
    if (lt > 0) {
      text = text.substring(lt);
    }
    return text;
  }

  private static double finiteSum(double current, double next) {
    double sum = current + next;
    if (!Double.isFinite(sum)) {
      throw new IllegalArgumentException("Collection total exceeds finite range");
    }
    return sum;
  }

  private static DocumentBuilderFactory definitionReader() {
    DocumentBuilderFactory dbf = DocumentBuilderFactory.newDefaultInstance();
    try {
      dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      dbf.setXIncludeAware(false);
      dbf.setExpandEntityReferences(false);
      dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    } catch (ParserConfigurationException | IllegalArgumentException invalid) {
      throw new IllegalStateException("Cannot restrict collection parser to local XML", invalid);
    }
    return dbf;
  }

  private static Map<String, Map<String, Double>> loadCardCatalog(Path root) {
    Path xmlPath = root.resolve("Common/Database/CardCollectionInfo_CN.xml");
    if (!Files.isRegularFile(xmlPath)) {
      return Map.of();
    }
    Map<String, Map<String, Double>> out = new LinkedHashMap<>();
    try {
      String text = readCollectionXml(xmlPath);
      var doc = definitionReader().newDocumentBuilder().parse(new InputSource(new StringReader(text)));
      var collections = doc.getElementsByTagName("Collections");
      for (int i = 0; i < collections.getLength(); i++) {
        readCardCollectionItems(collections.item(i), out);
      }
    } catch (Exception ex) {
      log.warn("[collection] failed reading {}: {}", xmlPath.getFileName(), ex.getMessage());
      return Map.of();
    }
    return Collections.unmodifiableMap(out);
  }

  private static void readCardCollectionItems(Node parent, Map<String, Map<String, Double>> out) {
    for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (!(child instanceof Element item) || !"item".equals(item.getTagName())) {
        continue;
      }
      String id = childAttr(item, "Id");
      if (id == null || id.isBlank()) {
        continue;
      }
      Map<String, Double> status = new LinkedHashMap<>();
      appendCollectionStatus(item, status);
      if (!status.isEmpty()) {
        out.put(id, Map.copyOf(status));
      }
    }
  }

  private static Map<String, Entry> loadCatalog(Path root) {
    Path dbDir = root.resolve("Common/Database");
    Map<String, Entry> out = new LinkedHashMap<>();
    DocumentBuilderFactory dbf = definitionReader();
    for (Category cat : Category.values()) {
      Path xmlPath = dbDir.resolve(cat.fileName);
      if (!Files.isRegularFile(xmlPath)) {
        continue;
      }

      try {
        String text = readCollectionXml(xmlPath);
        var doc = dbf.newDocumentBuilder().parse(new InputSource(new StringReader(text)));
        if (cat == Category.CREST) {
          out.putAll(CrestCatalogue.parse(doc));
          continue;
        }
        Map<String, Entry> entries = new LinkedHashMap<>();
        readCollectionCategory(doc, cat, entries);
        out.putAll(entries);
      } catch (Exception ex) {
        log.warn("[collection] failed reading {}: {}", xmlPath.getFileName(), ex.getMessage());
      }
    }
    return Collections.unmodifiableMap(out);
  }

  private static Element firstChild(Element parent, String tag) {
    for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element element && tag.equals(element.getTagName())) {
        return element;
      }
    }
    return null;
  }

  private static String childAttr(Element parent, String tag) {
    Element element = firstChild(parent, tag);
    return element == null ? null : element.getAttribute("value");
  }

  /** Idempotently unlocks a verified SDB collection for an account inside a BEGIN IMMEDIATE txn. */
  public static boolean unlock(
      Database db, String resourceRoot, long accountId, Category category, String collectionId) {
    if (accountId <= 0 || category == null || collectionId == null || collectionId.isBlank()) {
      return false;
    }

    String key = category.name() + ":" + collectionId;
    Entry definition = catalog(resourceRoot).get(key);
    if (definition == null || !definition.registrations().isEmpty()) {
      return false;
    }

    try (Connection connection = db.open();
        WriteTxn tx = new WriteTxn(connection);
        PreparedStatement ps =
            connection.prepareStatement(
                "INSERT OR IGNORE INTO p4_account_collection(account_id,category,collection_id)"
                    + " VALUES(?,?,?)")) {
      ps.setLong(1, accountId);
      ps.setString(2, category.name());
      ps.setString(3, collectionId);
      int changed = ps.executeUpdate();
      tx.commit();
      if (changed > 0) {
        invalidateAccount(accountId);
      }
      return changed > 0;
    } catch (SQLException ex) {
      throw new IllegalStateException("Unlock collection failed: " + key, ex);
    }
  }

  /** Returns all unlocked collection keys ("CATEGORY:id") for the account owning characterId. */
  public static List<String> unlockedForCharacter(Database db, long characterId) {
    if (characterId <= 0) {
      return List.of();
    }

    var out = new java.util.ArrayList<String>();
    try (Connection connection = db.open();
        PreparedStatement ps =
            connection.prepareStatement(
                "SELECT col.category, col.collection_id FROM p4_account_collection col "
                    + "JOIN game_character ch ON ch.account_id = col.account_id "
                    + "WHERE ch.id = ? ORDER BY col.category, col.collection_id")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          out.add(rs.getString(1) + ":" + rs.getString(2));
        }
      }
    } catch (SQLException ex) {
      // Table may not exist in older minimal test fixtures.
      return List.of();
    }
    return out;
  }

  /**
   * Aggregates authoritative passive status bonuses for all unlocked collections on this
   * character's account.
   */
  public static Map<String, Double> bonuses(Database db, String resourceRoot, long characterId) {
    if (db == null || !db.solo().enabled() || characterId <= 0) {
      return Map.of();
    }

    return CollectionPassiveCache.resolveBonuses(db, resourceRoot, characterId);
  }

  static Map<String, Double> bonusesForKeys(String resourceRoot, List<String> unlocked) {
    if (unlocked.isEmpty()) {
      return Map.of();
    }

    Map<String, Entry> cat = catalog(resourceRoot);
    if (cat.isEmpty()) {
      return Map.of();
    }

    Map<String, Double> totals = new HashMap<>();
    Set<String> registered = Set.copyOf(unlocked);
    for (String key : unlocked) {
      Entry entry = cat.get(key);
      if (entry == null || !complete(entry, registered)) {
        continue;
      }

      entry.rewardStatus().forEach(
          (name, amount) -> totals.merge(name, amount, CollectionPassiveService::finiteSum));
    }
    return totals;
  }

  private static boolean complete(Entry entry, Set<String> registered) {
    for (String id : entry.registrations()) {
      if (!registered.contains(entry.category().name() + ":" + id)) {
        return false;
      }
    }
    return true;
  }
}
