// 【模块职责】解析图鉴条目分类、强化等级门槛，并在调用方事务内计算分类进度与里程碑发放。
// 【上下游】由 L013ItemCollectionRegisterHandler 与 L013ItemEligibilityValidator 调用；读写 p4_account_collection、p9_collection_milestone_claim 与 p9_goods。
// 【线程模型与不变量】目录强化门槛按规范化路径缓存；里程碑写操作必须在既有 WriteTxn 内执行，严禁自行提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更 XML 解析或里程碑口径后运行 L013ItemCollectionRegisterTest 与 LoopG07CollectionSoulRegression。
package org.jfzr.expansion.l013;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.CollectionPassiveService.Category;
import org.jfzr.feature.CollectionPassiveService.Entry;
import org.jfzr.feature.EquipmentCollectionSupport.CategoryProgress;
import org.jfzr.feature.EquipmentCollectionSupport.MilestoneRule;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.xml.sax.InputSource;

final class L013CollectionMetadata {
  private static final Logger LOG = LoggerFactory.getLogger(L013CollectionMetadata.class);
  private static final Map<Path, Map<String, Integer>> ENHANCE_REQ_CACHE =
      new ConcurrentHashMap<>();

  private L013CollectionMetadata() {}

  static Category tryParseCategory(String raw) {
    if (raw == null || raw.isBlank()) {
      return null;
    }
    String normalized = raw.trim().toUpperCase(Locale.ROOT);
    for (Category category : Category.values()) {
      if (category.name().equals(normalized)) {
        return category;
      }
    }
    return null;
  }

  static Entry resolveEntry(String resourceRoot, String collectionId, Category explicitCategory) {
    if (collectionId == null || collectionId.isBlank()) {
      throw new L013ItemEligibilityValidator.ValidationException(
          "invalid_collection_id", "Collection ID must not be blank");
    }
    Map<String, Entry> catalog = CollectionPassiveService.catalog(resourceRoot);
    if (explicitCategory != null) {
      Entry entry = catalog.get(explicitCategory.name() + ":" + collectionId);
      if (entry == null) {
        throw new L013ItemEligibilityValidator.ValidationException(
            "unknown_collection",
            "Unknown collection entry: " + explicitCategory.name() + ":" + collectionId);
      }
      return entry;
    }
    List<Entry> matches =
        catalog.values().stream().filter(e -> e.id().equals(collectionId)).toList();
    if (matches.size() != 1) {
      throw new L013ItemEligibilityValidator.ValidationException(
          "unknown_collection",
          "Collection entry not uniquely found: " + collectionId);
    }
    return matches.getFirst();
  }

  static int requiredEnhanceLevel(String resourceRoot, Entry entry, int explicitMinimum) {
    int fromXml = 0;
    if (resourceRoot != null && !resourceRoot.isBlank() && entry != null) {
      Path root = Path.of(resourceRoot).toAbsolutePath().normalize();
      Map<String, Integer> map =
          ENHANCE_REQ_CACHE.computeIfAbsent(root, L013CollectionMetadata::loadEnhanceRequirements);
      String key = entry.category().name() + ":" + entry.id();
      fromXml = map.getOrDefault(key, 0);
    }
    return Math.max(fromXml, Math.max(0, explicitMinimum));
  }

  static CategoryProgress computeProgress(
      Connection connection, String resourceRoot, long accountId, Category category)
      throws SQLException {
    Map<String, Entry> catalog = CollectionPassiveService.catalog(resourceRoot);
    List<Entry> entries = new ArrayList<>();
    for (Entry entry : catalog.values()) {
      if (entry.category() == category) {
        entries.add(entry);
      }
    }
    if (entries.isEmpty()) {
      return new CategoryProgress(category, 0, 0, 0.0);
    }
    Set<String> registered = readRegisteredInCategory(connection, accountId, category);
    int unlocked = 0;
    for (Entry entry : entries) {
      if (isEntryComplete(entry, registered)) {
        unlocked++;
      }
    }
    double pct = Math.round((unlocked * 10000.0) / entries.size()) / 100.0;
    return new CategoryProgress(category, unlocked, entries.size(), pct);
  }

  static List<String> claimEligibleMilestonesInTxn(
      Connection connection,
      long accountId,
      long characterId,
      Category category,
      CategoryProgress progress,
      List<MilestoneRule> milestones,
      long nowSec)
      throws SQLException {
    if (milestones == null || milestones.isEmpty()) {
      return List.of();
    }
    ensureMilestoneTables(connection);
    List<String> granted = new ArrayList<>();
    for (MilestoneRule rule : milestones) {
      if (rule == null || progress.percentage() < rule.thresholdPercent()) {
        continue;
      }
      if (tryClaimMilestoneInTxn(connection, accountId, characterId, category, rule, nowSec)) {
        granted.add(rule.milestoneKey());
      }
    }
    return List.copyOf(granted);
  }

  private static void ensureMilestoneTables(Connection connection) throws SQLException {
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_collection_milestone_claim("
            + "account_id INTEGER NOT NULL,"
            + "category TEXT NOT NULL,"
            + "milestone_key TEXT NOT NULL,"
            + "threshold_percent INTEGER NOT NULL CHECK(threshold_percent BETWEEN 1 AND 100),"
            + "reward_item TEXT NOT NULL,"
            + "reward_count INTEGER NOT NULL CHECK(reward_count>0),"
            + "claimed_at INTEGER NOT NULL DEFAULT 0,"
            + "PRIMARY KEY(account_id,category,milestone_key))");
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS p9_goods("
            + "owner INTEGER,item TEXT,n INTEGER CHECK(n>=0),PRIMARY KEY(owner,item))");
  }

  private static boolean tryClaimMilestoneInTxn(
      Connection connection,
      long accountId,
      long characterId,
      Category category,
      MilestoneRule rule,
      long nowSec)
      throws SQLException {
    int inserted =
        exec(
            connection,
            "INSERT OR IGNORE INTO p9_collection_milestone_claim("
                + "account_id,category,milestone_key,threshold_percent,"
                + "reward_item,reward_count,claimed_at)"
                + " VALUES(?,?,?,?,?,?,?)",
            accountId,
            category.name(),
            rule.milestoneKey(),
            rule.thresholdPercent(),
            rule.rewardItem(),
            rule.rewardCount(),
            nowSec);
    if (inserted == 0) {
      return false;
    }
    exec(
        connection,
        "INSERT INTO p9_goods(owner,item,n) VALUES(?,?,?)"
            + " ON CONFLICT(owner,item) DO UPDATE SET n=n+excluded.n",
        characterId,
        rule.rewardItem(),
        rule.rewardCount());
    return true;
  }

  private static Set<String> readRegisteredInCategory(
      Connection connection, long accountId, Category category) throws SQLException {
    Set<String> ids = new LinkedHashSet<>();
    String sql =
        "SELECT collection_id FROM p4_account_collection WHERE account_id=? AND category=?";
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      ps.setLong(1, accountId);
      ps.setString(2, category.name());
      try (ResultSet rs = ps.executeQuery()) {
        while (rs.next()) {
          ids.add(rs.getString(1));
        }
      }
    }
    return ids;
  }

  private static boolean isEntryComplete(Entry entry, Set<String> registeredIds) {
    if (!registeredIds.contains(entry.id())) {
      return false;
    }
    for (String member : entry.registrations()) {
      if (!registeredIds.contains(member)) {
        return false;
      }
    }
    return true;
  }

  private static Map<String, Integer> loadEnhanceRequirements(Path root) {
    Path dbDir = root.resolve("Common/Database");
    Map<String, Integer> out = new LinkedHashMap<>();
    DocumentBuilderFactory dbf = secureXmlFactory();
    for (Category category : Category.values()) {
      Path xmlPath = dbDir.resolve(category.fileName);
      if (!Files.isRegularFile(xmlPath)) {
        continue;
      }
      parseCategoryEnhanceRequirements(dbf, xmlPath, category, out);
    }
    return Collections.unmodifiableMap(out);
  }

  private static void parseCategoryEnhanceRequirements(
      DocumentBuilderFactory dbf, Path xmlPath, Category category, Map<String, Integer> out) {
    try {
      String text = readXmlText(xmlPath);
      Document doc = dbf.newDocumentBuilder().parse(new InputSource(new StringReader(text)));
      var collections = doc.getElementsByTagName("Collections");
      for (int i = 0; i < collections.getLength(); i++) {
        collectEnhanceItems(collections.item(i), category, out);
      }
    } catch (Exception ex) {
      LOG.warn("[l013] failed reading enhance requirements from {}: {}", xmlPath, ex.getMessage());
    }
  }

  private static void collectEnhanceItems(
      Node parent, Category category, Map<String, Integer> out) {
    for (Node child = parent.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (!(child instanceof Element item) || !"item".equals(item.getTagName())) {
        continue;
      }
      String id = childAttr(item, "Id");
      int minEnhance = parseEnhanceAttr(item);
      if (id != null && !id.isBlank() && minEnhance > 0) {
        out.put(category.name() + ":" + id, minEnhance);
      }
    }
  }

  private static int parseEnhanceAttr(Element item) {
    for (String tag : List.of("MinEnhanceLevel", "RequiredEnhanceLevel", "EnhanceLevel")) {
      String raw = childAttr(item, tag);
      if (raw != null && !raw.isBlank()) {
        int parsed = Integer.parseInt(raw.trim());
        return Math.max(0, parsed);
      }
    }
    return 0;
  }

  private static String childAttr(Element parent, String tag) {
    for (Node node = parent.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element el && tag.equals(el.getTagName())) {
        return el.getAttribute("value");
      }
    }
    return null;
  }

  private static String readXmlText(Path xmlPath) throws Exception {
    byte[] raw = Files.readAllBytes(xmlPath);
    String text;
    if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
      text = new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
    } else if (raw.length >= 3
        && (raw[0] & 0xFF) == 0xEF
        && (raw[1] & 0xFF) == 0xBB
        && (raw[2] & 0xFF) == 0xBF) {
      text = new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
    } else {
      text = new String(raw, StandardCharsets.UTF_8);
    }
    int lt = text.indexOf('<');
    return lt > 0 ? text.substring(lt) : text;
  }

  private static DocumentBuilderFactory secureXmlFactory() {
    DocumentBuilderFactory dbf = DocumentBuilderFactory.newDefaultInstance();
    try {
      dbf.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
      dbf.setXIncludeAware(false);
      dbf.setExpandEntityReferences(false);
      dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
      dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
      dbf.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    } catch (ParserConfigurationException | IllegalArgumentException ex) {
      throw new IllegalStateException("Cannot configure secure XML parser", ex);
    }
    return dbf;
  }

  static void recordFallbackConsumeLedger(
      Connection connection,
      long accountId,
      long characterId,
      Entry entry,
      L013ItemEligibilityValidator.ValidatedSlotItem slotItem,
      int remaining,
      long nowSec)
      throws SQLException {
    exec(
        connection,
        "CREATE TABLE IF NOT EXISTS l013_collection_consume_ledger("
            + "id INTEGER PRIMARY KEY AUTOINCREMENT,"
            + "account_id INTEGER NOT NULL,character_id INTEGER NOT NULL,"
            + "category TEXT NOT NULL,collection_id TEXT NOT NULL,"
            + "item_uid INTEGER NOT NULL,item_id TEXT NOT NULL,"
            + "tab INTEGER NOT NULL,slot_index INTEGER NOT NULL,"
            + "consumed INTEGER NOT NULL,remaining INTEGER NOT NULL,"
            + "created_at INTEGER NOT NULL)");
    exec(
        connection,
        "INSERT INTO l013_collection_consume_ledger("
            + "account_id,character_id,category,collection_id,item_uid,item_id,"
            + "tab,slot_index,consumed,remaining,created_at) VALUES(?,?,?,?,?,?,?,?,1,?,?)",
        accountId,
        characterId,
        entry.category().name(),
        entry.id(),
        slotItem.itemUid(),
        slotItem.itemId(),
        slotItem.tab(),
        slotItem.slotIndex(),
        remaining,
        nowSec);
  }

  static long bumpAccountStatusRevision(
      Connection connection, long accountId, long characterId) throws SQLException {
    if (!org.jfzr.economy.TradeModels.tableExists(connection, "p3_status_revision")) {
      exec(
          connection,
          "CREATE TABLE IF NOT EXISTS p3_status_revision("
              + "character_id INTEGER PRIMARY KEY REFERENCES game_character(id) ON DELETE CASCADE,"
              + "revision INTEGER NOT NULL)");
    }
    exec(
        connection,
        "INSERT INTO p3_status_revision(character_id,revision)"
            + " SELECT ch.id,1 FROM game_character ch WHERE ch.account_id=?"
            + " ON CONFLICT(character_id) DO UPDATE SET revision=revision+1",
        accountId);
    try (PreparedStatement ps =
        connection.prepareStatement("SELECT revision FROM p3_status_revision WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getLong(1) : 0L;
      }
    }
  }

  private static int exec(Connection connection, String sql, Object... args) throws SQLException {
    try (PreparedStatement ps = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        ps.setObject(i + 1, args[i]);
      }
      return ps.executeUpdate();
    }
  }
}
