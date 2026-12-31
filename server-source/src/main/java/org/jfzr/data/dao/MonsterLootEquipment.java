// 【模块职责】读取物品定义，按照原有属性、强化及金币规则生成掉落。
// 【上游入口与下游输出】同一原版业务接口读取原有 SQLite 表；不改变表结构、返回码或客户端协议。
// 【线程模型与不变量】沿用每次调用的数据库连接和事务边界，不能越过角色与账号归属。
// 【安全修改指南（供人类与轻量 AI 阅读）】改结算或查询同时检查成功、拒绝和回滚路径，不使用真实存档。
package org.jfzr.data.dao;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

final class MonsterLootEquipment {
  private static final Logger log = LoggerFactory.getLogger(MonsterLootEquipment.class);
  private static final Pattern SDB_PAIR =
      Pattern.compile("\\(\\s*(-?[\\d.]+)\\s*,\\s*(-?[\\d.]+)\\s*\\)");
  private static final ConcurrentHashMap<Path, CachedPools> OPTION_CACHE =
      new ConcurrentHashMap<>();

  private record EquipmentMeta(boolean identified, String equipPart, int itemLevel) {}

  private record OptionStat(String id, double lo, double hi, double weight) {}

  private record OptionPool(
      int minLevel, int maxLevel, int minSlots, int maxSlots, List<OptionStat> stats, boolean special) {}

  private record CachedPools(String stamp, Map<String, List<OptionPool>> pools) {}
  static MonsterLootDao.Item gold(
      MonsterLootDao owner,
      Connection connection,
      QuestRulesDao.Value inputValue,
      int goldIndex,
      QuestRulesDao.Value localValue)
      throws Exception {
    long identifier;
    if (!inputValue.value("AmountRange").isBlank()) {
      identifier = (long) MonsterDropRules.between(owner, inputValue.value("AmountRange"), 0);
    } else {
      HashMap lookup = new HashMap();

      try (Statement statement = connection.createStatement();
          ResultSet rows = statement.executeQuery("SELECT key,value FROM monster_loot_gold"); ) {
        while (rows.next()) {
          lookup.put(rows.getString(1), rows.getDouble(2));
        }
      }

      String currentValue = localValue.value("ClassType");
      String value2 = localValue.value("Rank");
      double amount =
          (MonsterDropRules.required(lookup, "Basis")
                  + MonsterDropRules.required(lookup, "Increment") * (double) (goldIndex - 1))
              * MonsterDropRules.required(lookup, currentValue);

      String text =
          switch (value2) {
            case "ELITE" -> "EliteRate";
            case "CHAMPION" -> "ChampionRate";
            case "NAMED" -> "NamedRate";
            case "BOSS" -> "BossRate";
            default -> null;
          };
      if (text != null) {
        amount *= MonsterDropRules.required(lookup, text);
      }

      String currentGold = localValue.child("AbsoulteStatusValue").pairs().get("Gold");
      if (currentGold != null) {
        amount = RewardInputs.number(currentGold, 0.0);
      }

      amount *=
          RewardInputs.number(localValue.child("IncreaseStatusRate").pairs().get("Gold"), 1.0);
      identifier = (long) amount;
    }

    if (identifier >= 0L && identifier <= 2147483647L) {
      return new MonsterLootDao.Item("Gold", 1, identifier, "LOW", Map.of());
    }
    throw new IllegalArgumentException("Drop gold outside native int32");
  }

  static MonsterLootDao.Item equipment(
      MonsterLootDao owner,
      Connection connection,
      QuestRulesDao.Value inputValue,
      String equipmentKey)
      throws Exception {
    String part = chooseField(owner, inputValue.child("EquipPartProbabilities"), "EquipPart");
    String grade = chooseField(owner, inputValue.child("GradeProbability"), "ItemGrade");
    if (part == null || part.isBlank() || grade == null || grade.isBlank()) {
      log.warn("[monster-loot] skipping equipment drop with empty part/grade distribution");
      return null;
    }
    var createTypes = inputValue.child("CreateTypeProbabilities");
    double randomWeight =
        Math.max(0.0, MonsterCategoryDrops.parseLooseNumber(createTypes.value("RandomType"), 0.0));
    double uniqueWeight =
        Math.max(0.0, MonsterCategoryDrops.parseLooseNumber(createTypes.value("UniqueType"), 0.0));
    int modeIndex = MonsterCategoryDrops.chooseWeighted(owner.random, List.of(randomWeight, uniqueWeight));
    if (modeIndex < 0) {
      log.warn("[monster-loot] skipping equipment drop with zero CreateTypeProbabilities for {}/{}",
          part, grade);
      return null;
    }
    boolean randomTemplate = modeIndex == 0;
    String rawLevels =
        inputValue.value("LevelRange").isBlank() ? equipmentKey : inputValue.value("LevelRange");
    if (rawLevels == null || rawLevels.isBlank()) {
      log.warn("[monster-loot] skipping equipment drop with missing level range for {}/{}", part, grade);
      return null;
    }
    int[] levels = MonsterLootDao.range(rawLevels);
    var candidates = candidateEquipment(connection, part, grade, levels, randomTemplate);
    if (candidates.isEmpty() && (randomTemplate ? uniqueWeight : randomWeight) > 0.0) {
      randomTemplate = !randomTemplate;
      candidates = candidateEquipment(connection, part, grade, levels, randomTemplate);
    }
    if (candidates.isEmpty()) {
      log.warn("[monster-loot] empty equipment pool for {}/{}/{}, skipping drop",
          part, grade, Arrays.toString(levels));
      return null;
    }
    String item = candidates.get(owner.random.nextInt(candidates.size()));
    Map<String, Double> statuses = Map.of();
    if (randomTemplate) {
      statuses =
          resolveIdentifiedTemplateStatuses(
              owner, connection, item, part, grade, levels[0], null);
      if (statuses == null) {
        log.warn("[monster-loot] skipping template equipment {} ({}) due to missing SDB status factors",
            item, grade);
        return null;
      }
    }
    var drop = new MonsterLootDao.Item(item, 1, 0L, grade, statuses);
    return enhance(owner, connection, drop, inputValue.value("RandomEnhanceInfoId"));
  }

  static Map<String, Double> resolveIdentifiedTemplateStatuses(
      MonsterLootDao owner,
      Connection connection,
      String itemId,
      String fallbackPart,
      String grade,
      int fallbackLevel,
      Map<String, Double> baseStats)
      throws Exception {
    EquipmentMeta meta = readEquipmentMeta(connection, itemId, fallbackPart, fallbackLevel);
    if (!meta.identified()) {
      return Map.of();
    }
    var statuses = new TreeMap<String, Double>();
    if (baseStats != null && !baseStats.isEmpty()) {
      copyValidStatuses(baseStats, statuses);
    }
    if (statuses.isEmpty()
        && !mergeSettlementTemplateStatuses(connection, grade, itemId, statuses)) {
      return null;
    }
    mergeRandomIdentifyAffixes(owner, connection, meta, grade, statuses);
    return Map.copyOf(statuses);
  }

  private static void copyValidStatuses(
      Map<String, Double> source, TreeMap<String, Double> target) {
    for (var entry : source.entrySet()) {
      String key = entry.getKey();
      Double value = entry.getValue();
      if (key != null && !key.isBlank() && value != null && Double.isFinite(value)) {
        target.put(key, value);
      }
    }
  }

  private static String chooseField(
      MonsterLootDao owner, QuestRulesDao.Value table, String field) {
    var rows = table.children();
    if (rows.isEmpty()) {
      return null;
    }
    var weights = new ArrayList<Double>(rows.size());
    for (var row : rows) {
      weights.add(Math.max(0.0, MonsterCategoryDrops.parseLooseNumber(row.value("Probability"), 0.0)));
    }
    int index = MonsterCategoryDrops.chooseWeighted(owner.random, weights);
    return index < 0 ? null : rows.get(index).value(field);
  }

  private static List<String> candidateEquipment(
      Connection connection, String part, String grade, int[] levels, boolean randomTemplate)
      throws Exception {
    if (randomTemplate
        && !MonsterCategoryDrops.tableExists(connection, "stage_settlement_template_status")) {
      return List.of();
    }
    String sql = buildCandidateSql(connection, randomTemplate);
    var items = new ArrayList<String>();
    try (var statement = connection.prepareStatement(sql)) {
      statement.setString(1, part);
      statement.setInt(2, levels[0]);
      statement.setInt(3, levels[1]);
      if (!randomTemplate) {
        statement.setString(4, grade);
      }
      readStringColumn(statement, items);
    }
    return items;
  }

  private static void readStringColumn(PreparedStatement statement, List<String> target)
      throws Exception {
    try (var rows = statement.executeQuery()) {
      while (rows.next()) {
        target.add(rows.getString(1));
      }
    }
  }

  private static String buildCandidateSql(Connection connection, boolean randomTemplate)
      throws Exception {
    if (randomTemplate) {
      String statusCond = hasItemInfoColumn(connection, "StatusCondition_key")
          ? " AND COALESCE(trim(StatusCondition_key),'')=''"
          : "";
      return "SELECT Id FROM ItemInfo WHERE src_file='Item/Equipment_Random.xml'"
          + " AND EquipInfo_EquipPart=? AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ?"
          + statusCond
          + " AND EXISTS(SELECT 1 FROM stage_settlement_template_status st"
          + " WHERE st.item_id=ItemInfo.Id) ORDER BY row_id";
    }
    String tabFilter = hasItemInfoColumn(connection, "InventoryTab")
        ? " AND InventoryTab='EQUIPMENT_TAB'"
        : "";
    return "SELECT DISTINCT Id FROM ItemInfo WHERE EquipInfo_EquipPart=?"
        + " AND CAST(ItemLevel AS INTEGER) BETWEEN ? AND ? AND Grade=?"
        + tabFilter
        + " AND COALESCE(lower(NoDropFromNpc),'false') NOT IN ('true','1')"
        + " AND COALESCE(lower(EquipInfo_IsTemplateItem),'false') NOT IN ('true','1') ORDER BY Id";
  }

  private static boolean hasItemInfoColumn(Connection connection, String columnName)
      throws SQLException {
    try (Statement statement = connection.createStatement();
        ResultSet rows = statement.executeQuery("PRAGMA table_info(ItemInfo)")) {
      while (rows.next()) {
        if (columnName.equalsIgnoreCase(rows.getString(2))) {
          return true;
        }
      }
    }
    return false;
  }

  static boolean mergeSettlementTemplateStatuses(
      Connection connection,
      String grade,
      String itemId,
      TreeMap<String, Double> sortedLookup)
      throws Exception {
    String sql = "SELECT t.status_key,t.weight,l.factor,"
        + "CAST(i.ItemLevel AS INTEGER)+CAST(g.BonusItemLevel AS INTEGER)"
        + " FROM stage_settlement_template_status t"
        + " JOIN ItemInfo i ON i.Id=t.item_id AND i.src_file='Item/Equipment_Random.xml'"
        + " JOIN ItemGrade g ON g.Id=? AND g.src_file='Item/ItemGrade.xml'"
        + " LEFT JOIN equipment_level_status l ON l.status_key=t.status_key"
        + " AND l.level=CAST(i.ItemLevel AS INTEGER)+CAST(g.BonusItemLevel AS INTEGER)"
        + " WHERE t.item_id=?";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, grade);
      query.setString(2, itemId);
      return readTemplateStatusRows(connection, query, sortedLookup);
    }
  }

  private static boolean readTemplateStatusRows(
      Connection connection, PreparedStatement query, Map<String, Double> sortedLookup)
      throws Exception {
    try (ResultSet rows = query.executeQuery()) {
      while (rows.next()) {
        if (!addTemplateStatus(connection, rows, sortedLookup)) {
          sortedLookup.clear();
          return false;
        }
      }
    }
    return !sortedLookup.isEmpty();
  }

  private static boolean addTemplateStatus(
      Connection connection, ResultSet row, Map<String, Double> statuses) throws Exception {
    String statusKey = row.getString(1);
    double weight = row.getDouble(2);
    double factor = row.getDouble(3);
    if (row.wasNull()) {
      Double fallback = resolveTemplateFactor(connection, statusKey, row.getInt(4));
      if (fallback == null) {
        return false;
      }
      factor = fallback;
    }
    double resolved = weight * factor;
    if (!Double.isFinite(resolved)) {
      return false;
    }
    statuses.put(statusKey, resolved);
    return true;
  }

  private static Double resolveTemplateFactor(
      Connection connection, String statusKey, int effectiveLevel) throws Exception {
    if ("AttackPower".equals(statusKey)) {
      Double attackPower = queryAttackPowerFallback(connection, effectiveLevel);
      if (attackPower != null) {
        return attackPower;
      }
    }
    return queryMaxLevelFactor(connection, statusKey, effectiveLevel);
  }

  private static Double queryAttackPowerFallback(Connection connection, int effectiveLevel)
      throws Exception {
    if (!MonsterCategoryDrops.tableExists(connection, "item_status_by_level")) {
      return null;
    }
    String sql = "SELECT attack_power FROM item_status_by_level"
        + " WHERE level<=? ORDER BY level DESC LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setInt(1, effectiveLevel);
      return readSingleFiniteDouble(query);
    }
  }

  private static Double queryMaxLevelFactor(
      Connection connection, String statusKey, int effectiveLevel) throws Exception {
    String sql = "SELECT factor FROM equipment_level_status"
        + " WHERE status_key=? AND level<=? ORDER BY level DESC LIMIT 1";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, statusKey);
      query.setInt(2, effectiveLevel);
      return readSingleFiniteDouble(query);
    }
  }

  private static Double readSingleFiniteDouble(PreparedStatement query) throws Exception {
    try (ResultSet rows = query.executeQuery()) {
      if (!rows.next()) {
        return null;
      }
      double value = rows.getDouble(1);
      return !rows.wasNull() && Double.isFinite(value) ? value : null;
    }
  }

  static EquipmentMeta readEquipmentMeta(
      Connection connection, String itemId, String fallbackPart, int fallbackLevel)
      throws SQLException {
    if (!hasItemInfoColumn(connection, "EquipInfo_Identified")) {
      return new EquipmentMeta(false, fallbackPart, fallbackLevel);
    }
    String sql =
        "SELECT EquipInfo_Identified,EquipInfo_EquipPart,CAST(ItemLevel AS INTEGER)"
            + " FROM ItemInfo WHERE Id=? AND src_file='Item/Equipment_Random.xml' ORDER BY row_id LIMIT 1";
    try (var stmt = connection.prepareStatement(sql)) {
      stmt.setString(1, itemId);
      try (var rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return new EquipmentMeta(false, fallbackPart, fallbackLevel);
        }
        String flag = Objects.requireNonNullElse(rows.getString(1), "").trim();
        boolean identified = "true".equalsIgnoreCase(flag) || "1".equals(flag);
        String part = Objects.requireNonNullElse(rows.getString(2), "").trim();
        String resolvedPart = part.isEmpty() ? fallbackPart : part;
        int level = rows.getInt(3);
        int resolvedLevel = rows.wasNull() ? fallbackLevel : level;
        return new EquipmentMeta(identified, resolvedPart, resolvedLevel);
      }
    }
  }

  private static void mergeRandomIdentifyAffixes(
      MonsterLootDao owner, Connection connection, EquipmentMeta meta, String grade,
      TreeMap<String, Double> statuses) throws Exception {
    Path sdbRoot = resolveIdentifyOptionRoot(owner.db.file());
    if (sdbRoot == null) {
      log.debug("[monster-loot] IdentifyOptionList.xml not found near {}; keeping base statuses",
          owner.db.file());
      return;
    }
    OptionPool pool = matchUniquePool(loadOptionPoolsCached(sdbRoot), meta.equipPart(), grade, meta.itemLevel());
    if (pool == null) {
      log.debug("[monster-loot] No unique SDB OptionDetails pool for {}/{}/lv{}",
          meta.equipPart(), grade, meta.itemLevel());
      return;
    }
    rollPoolAffixes(owner, connection, meta.itemLevel(), pool, statuses);
  }

  private static OptionPool matchUniquePool(
      Map<String, List<OptionPool>> pools, String part, String grade, int level) {
    OptionPool matched = null;
    for (var pool : pools.getOrDefault(part + "|" + grade, List.of())) {
      if (level < pool.minLevel || level > pool.maxLevel) {
        continue;
      }
      if (matched != null) {
        return null;
      }
      matched = pool;
    }
    if (matched == null || matched.special || matched.maxSlots <= 0
        || matched.maxSlots > matched.stats.size()) {
      return null;
    }
    return matched;
  }

  private static void rollPoolAffixes(
      MonsterLootDao owner, Connection connection, int itemLevel, OptionPool pool,
      TreeMap<String, Double> statuses) throws Exception {
    int slots = pool.minSlots == pool.maxSlots
        ? pool.minSlots : owner.random.nextInt(pool.minSlots, pool.maxSlots + 1);
    var remaining = new ArrayList<>(pool.stats);
    for (int slot = 0; slot < slots && !remaining.isEmpty(); slot++) {
      var weights = remaining.stream().map(OptionStat::weight).toList();
      OptionStat stat = remaining.remove(owner.choose(weights));
      double raw = stat.lo == stat.hi ? stat.lo : owner.random.nextDouble(stat.lo, stat.hi);
      double scaled = raw * statusFactor(connection, itemLevel, stat.id);
      if (Double.isFinite(scaled)) {
        statuses.merge(stat.id, scaled, Double::sum);
      }
    }
  }

  private static double statusFactor(Connection connection, int level, String key) throws Exception {
    if (EquipmentDefinitionStatus.hasTable(connection, "equipment_level_status")) {
      try (var stmt = connection.prepareStatement(
          "SELECT factor FROM equipment_level_status WHERE level=? AND status_key=?")) {
        stmt.setInt(1, level);
        stmt.setString(2, key);
        try (var row = stmt.executeQuery()) {
          if (row.next()) {
            return row.getDouble(1);
          }
        }
      }
    }
    Double attack = "AttackPower".equals(key) ? queryAttackPowerFactor(connection, level) : null;
    return attack != null ? attack : 1.0;
  }

  private static Double queryAttackPowerFactor(Connection connection, int level) throws Exception {
    if (!EquipmentDefinitionStatus.hasTable(connection, "item_status_by_level")) {
      return null;
    }
    try (var stmt = connection.prepareStatement("SELECT attack_power FROM item_status_by_level WHERE level=?")) {
      stmt.setInt(1, level);
      try (var row = stmt.executeQuery()) {
        return row.next() ? row.getDouble(1) : null;
      }
    }
  }

  private static Path resolveIdentifyOptionRoot(Path dbFile) {
    Path dir = dbFile == null ? null : dbFile.toAbsolutePath().normalize().getParent();
    for (int depth = 0; dir != null && depth <= 3; depth++, dir = dir.getParent()) {
      Path found = findOptionRootUnder(dir);
      if (found != null) {
        return found;
      }
    }
    for (String prop : List.of("jfzr.test.resources", "jfzr.resource.root")) {
      String configured = System.getProperty(prop);
      Path found = configured == null || configured.isBlank()
          ? null : findOptionRootUnder(Path.of(configured).toAbsolutePath().normalize());
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private static Path findOptionRootUnder(Path base) {
    for (String rel : List.of("", "Common/Database", "Resource/Common/Database")) {
      Path root = rel.isEmpty() ? base : base.resolve(rel);
      if (Files.isRegularFile(root.resolve("IdentifyOptionList.xml"))) {
        return root;
      }
    }
    return null;
  }

  private static Map<String, List<OptionPool>> loadOptionPoolsCached(Path sdbRoot) {
    try {
      Path realRoot = sdbRoot.toRealPath();
      Path indexFile = realRoot.resolve("IdentifyOptionList.xml");
      String stamp = Files.getLastModifiedTime(indexFile).toMillis() + ":" + Files.size(indexFile);
      CachedPools cached = OPTION_CACHE.get(realRoot);
      if (cached != null && cached.stamp.equals(stamp)) {
        return cached.pools;
      }
      Map<String, List<OptionPool>> parsed = parseOptionPools(realRoot);
      OPTION_CACHE.put(realRoot, new CachedPools(stamp, parsed));
      return parsed;
    } catch (Exception ex) {
      log.debug("[monster-loot] Failed loading SDB IdentifyOptionList.xml from {}: {}",
          sdbRoot, ex.getMessage());
      return Map.of();
    }
  }

  private static Map<String, List<OptionPool>> parseOptionPools(Path realRoot) throws Exception {
    var pools = new HashMap<String, List<OptionPool>>();
    for (var entry : readSdbList(realRoot, "IdentifyOptionList.xml").children()) {
      String attr = entry.text().trim();
      if (!"item".equals(entry.name()) || !attr.startsWith("/Database/")) {
        throw new IllegalArgumentException("Invalid SDB resource reference: " + attr);
      }
      for (var part : readSdbList(realRoot, attr.substring(10)).children()) {
        if ("item".equals(part.name())) {
          addPartOptionPools(part, pools);
        }
      }
    }
    return Map.copyOf(pools);
  }

  private static QuestRulesDao.Value readSdbList(Path realRoot, String relative) throws Exception {
    Path resolved = realRoot.resolve(relative).normalize().toRealPath();
    if (!resolved.startsWith(realRoot)) {
      throw new IllegalArgumentException("SDB path escapes Database root");
    }
    QuestRulesDao.Value root = QuestRulesDao.read(QuestRulesDao.document(resolved).getDocumentElement());
    if (root.children().size() != 1) {
      throw new IllegalArgumentException("Invalid SDB root: " + relative);
    }
    return root.children().get(0);
  }

  private static void addPartOptionPools(
      QuestRulesDao.Value part, Map<String, List<OptionPool>> pools) {
    if (!part.value("EquipCategory").trim().isBlank() || !part.value("Id").trim().isBlank()) {
      return;
    }
    String key = part.value("EquipPart").trim() + "|" + part.value("Grade").trim();
    for (var detail : part.child("OptionDetails").children()) {
      if ("item".equals(detail.name())) {
        pools.computeIfAbsent(key, unused -> new ArrayList<>()).add(parseOptionPool(detail));
      }
    }
  }

  private static OptionPool parseOptionPool(QuestRulesDao.Value detail) {
    var stats = new ArrayList<OptionStat>();
    var seenKeys = new HashSet<String>();
    String eventRange = detail.value("EventOptionCountRange").trim();
    String masteryRange = detail.value("MasteryStatusCountRange").trim();
    boolean special = (!eventRange.isBlank() && MonsterLootDao.range(eventRange)[1] > 0)
        || (!masteryRange.isBlank() && MonsterLootDao.range(masteryRange)[1] > 0);
    for (var statElem : detail.child("Statuses").children()) {
      if ("item".equals(statElem.name()) && !parseStatusEntry(statElem, seenKeys, stats)) {
        special = true;
      }
    }
    int[] levels = MonsterLootDao.range(detail.value("LevelRange").trim());
    int[] slots = MonsterLootDao.range(detail.value("StatusCountRange").trim());
    return new OptionPool(levels[0], levels[1], slots[0], slots[1], List.copyOf(stats), special);
  }

  private static boolean parseStatusEntry(
      QuestRulesDao.Value statElem, HashSet<String> seenKeys, List<OptionStat> stats) {
    if (!"ADD".equals(statElem.value("IncreaseType").trim())) {
      return false;
    }
    String id = statElem.value("Id").trim();
    if (id.isBlank() || !seenKeys.add(id)) {
      return false;
    }
    double[] range = parseDoublePair(statElem.value("ValueRange").trim());
    double weight = Double.parseDouble(statElem.value("Probability").trim());
    if (weight > 0 && Double.isFinite(weight)) {
      stats.add(new OptionStat(id, range[0], range[1], weight));
    } else if (weight != 0) {
      throw new IllegalArgumentException("Invalid SDB option weight: " + weight);
    }
    return true;
  }

  private static double[] parseDoublePair(String raw) {
    var matcher = SDB_PAIR.matcher(raw);
    if (!matcher.matches()) {
      throw new IllegalArgumentException("Invalid SDB range: " + raw);
    }
    double lo = Double.parseDouble(matcher.group(1));
    double hi = Double.parseDouble(matcher.group(2));
    if (lo > hi || !Double.isFinite(lo) || !Double.isFinite(hi)) {
      throw new IllegalArgumentException("Invalid SDB bounds: " + raw);
    }
    return new double[] {lo, hi};
  }

  static MonsterLootDao.Item enhance(
      MonsterLootDao owner, Connection connection, MonsterLootDao.Item inputItem, String enhanceKey)
      throws Exception {
    if (enhanceKey == null || enhanceKey.isBlank() || inputItem.id().equals("Gold")) {
      return inputItem;
    }
    if (!MonsterCategoryDrops.tableExists(connection, "RandomEnhanceInfo")
        || !MonsterCategoryDrops.tableExists(connection, "EnhanceProbability")) {
      log.warn("[monster-loot] missing enhancement tables for {}, keeping unenhanced item {}",
          enhanceKey, inputItem.id());
      return inputItem;
    }
    var levels = new ArrayList<Integer>();
    var weights = new ArrayList<Double>();
    loadEnhanceDistribution(connection, enhanceKey, levels, weights);
    if (levels.isEmpty()) {
      log.warn("[monster-loot] missing random enhancement distribution {}, keeping unenhanced item {}",
          enhanceKey, inputItem.id());
      return inputItem;
    }
    int pick = MonsterCategoryDrops.chooseWeighted(owner.random, weights);
    if (pick < 0) {
      log.warn("[monster-loot] zero-weight enhancement distribution {}, keeping unenhanced item {}",
          enhanceKey, inputItem.id());
      return inputItem;
    }
    int currentNumber = levels.get(pick);
    if (currentNumber < 0) {
      log.warn("[monster-loot] negative enhancement level {} for {}, keeping unenhanced item {}",
          currentNumber, enhanceKey, inputItem.id());
      return inputItem;
    }
    return new MonsterLootDao.Item(
        inputItem.id(),
        inputItem.count(),
        inputItem.gold(),
        inputItem.grade(),
        inputItem.status(),
        currentNumber);
  }

  private static void loadEnhanceDistribution(
      Connection connection, String enhanceKey, List<Integer> levels, List<Double> weights)
      throws Exception {
    String sql = "SELECT p.EnhanceLevel,p.Probability FROM RandomEnhanceInfo i"
        + " JOIN EnhanceProbability p ON p._parent_table='RandomEnhanceInfo'"
        + " AND p._parent_row_id=CAST(i.row_id AS TEXT)"
        + " WHERE i.Id=? ORDER BY CAST(p._ordinal AS INTEGER),p.row_id";
    try (PreparedStatement query = connection.prepareStatement(sql)) {
      query.setString(1, enhanceKey);
      try (ResultSet rows = query.executeQuery()) {
        while (rows.next()) {
          levels.add(rows.getInt(1));
          weights.add(Math.max(0.0, MonsterCategoryDrops.parseLooseNumber(rows.getString(2), 0.0)));
        }
      }
    }
  }

  static MonsterLootDao.Item specific(Connection connection, String specificKey, int specificIndex)
      throws Exception {
    MonsterLootDao.Item currentItem;
    try (PreparedStatement findItemInfo =
        connection.prepareStatement(
            "SELECT Grade FROM ItemInfo WHERE Id=? ORDER BY row_id LIMIT 1")) {
      findItemInfo.setString(1, specificKey);

      try (ResultSet rows = findItemInfo.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Unknown loot item: " + specificKey);
        }

        currentItem =
            new MonsterLootDao.Item(
                specificKey,
                specificIndex,
                0L,
                Objects.requireNonNullElse(rows.getString(1), ""),
                Map.of());
      }
    }

    return currentItem;
  }

  static QuestRulesDao.Value definition(
      Connection connection,
      String definitionKey,
      String inputDefinitionKey,
      String localDefinitionKey)
      throws Exception {
    QuestRulesDao.Value currentValue;
    try (PreparedStatement statement =
        connection.prepareStatement(
            "SELECT definition_xml FROM "
                + definitionKey
                + " WHERE "
                + inputDefinitionKey
                + "=?")) {
      statement.setString(1, localDefinitionKey);

      try (ResultSet rows = statement.executeQuery()) {
        currentValue = rows.next() ? QuestRulesDao.parse(rows.getString(1)) : QuestRulesDao.EMPTY;
      }
    }

    return currentValue;
  }
}
