// 【模块职责】根据原店铺配方扣材料或金币并生成产物。
// 【上游入口与下游输出】CraftingSync 调用；静态资源核对配方、ItemInfo 与背包标签，经角色和 FixedNpcInfo 查店铺。
// 【线程模型与不变量】配方表初始化后使用；投入与产出同事务，装备初始强化在同次创建中设置。
// 【安全修改指南（供人类与轻量 AI 阅读）】新配方需覆盖材料不足、多件与背包满回滚。

package org.jfzr.economy;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.feature.FeatureDb;
import static org.jfzr.economy.SdbEconomyXml.*;

/** The key is scoped to the canonical shop, never global or supplied as an output item. */
public final class CraftingService {
  public record Key(String shop, int id) {}

  record Recipe(
      String output,
      int count,
      int gold,
      Range level,
      Range tier,
      Map<String, Integer> materials) {}

  public record Result(
      long wallet,
      int fee,
      List<RewardInventory.Removed> consumed,
      List<FeatureDb.InventoryChange> grants) {}

  private final Database db;
  private final Map<Key, Recipe> book;
  private final Map<Key, String> recipeSources;
  private final int maxCount;

  public CraftingService(Database db, Path resource) throws Exception {
    this(db, resource, true);
  }

  static CraftingService forGameplay(Database db, Path resource) throws Exception {
    return new CraftingService(db, resource, false);
  }

  private CraftingService(Database db, Path resource, boolean requireFullCatalog) throws Exception {
    this.db = db;
    Path root = resource.resolve("Common/Database");
    var general =
        only(read(root, "GeneralInfo_CN.xml")).getElementsByTagName("MaxCraftAndBuyCount");
    if (general.getLength() != 1) {
      throw new IllegalArgumentException("Missing/ambiguous grant limit");
    }

    maxCount = positive(((org.w3c.dom.Element) general.item(0)).getAttribute("value"));
    var tracked = new LinkedHashMap<Key, String>();
    var recipes =
        readRecipeBook(
            new RecipeInput() {
              @Override
              public org.w3c.dom.Element read(String path) throws Exception {
                return SdbEconomyXml.read(root, path);
              }

              @Override
              public void bind(Key key, String path) {
                if (key == null || path == null || path.isBlank()) {
                  throw new IllegalArgumentException("Invalid recipe source binding");
                }
                if (tracked.putIfAbsent(key, path) != null) {
                  throw new IllegalArgumentException("Duplicate recipe source binding: " + key);
                }
              }
            });
    if (recipes.isEmpty()) {
      throw new IllegalArgumentException("Missing craft catalog");
    }

    if (requireFullCatalog) {
      verifyRecipeItems(db, recipes);
    }
    book = Map.copyOf(recipes);
    recipeSources = Map.copyOf(tracked);
  }

  public String sourcePathOf(Key key) {
    return key == null ? null : recipeSources.get(key);
  }

  @FunctionalInterface
  interface RecipeInput {
    org.w3c.dom.Element read(String path) throws Exception;

    default void bind(Key key, String path) {
      if (key == null || path == null || path.isBlank()) {
        throw new IllegalArgumentException("Recipe binding requires valid key and source path");
      }
    }
  }

  static Map<Key, Recipe> readRecipeBook(RecipeInput input) throws Exception {
    var recipes = new LinkedHashMap<Key, Recipe>();
    for (var ref : kids(only(input.read("ShopInfoList.xml")), "item")) {
      String path = file(ref);
      for (var shop : kids(only(input.read(path)), "item")) {
        addShopRecipes(shop, recipes, input, path);
      }
    }
    return recipes;
  }

  private static void addShopRecipes(
      org.w3c.dom.Element shop, Map<Key, Recipe> recipes, RecipeInput input, String path) {
    String shopId = value(shop, "Id");
    for (var entry : kids(child(shop, "CraftItems"), "item")) {
      input.bind(addCraftRecipe(shopId, entry, recipes), path);
    }
  }

  private static Key addCraftRecipe(
      String shopId, org.w3c.dom.Element entry, Map<Key, Recipe> recipes) {
    var item = child(entry, "value");
    if (item == null || !item.getAttribute("type").equals("Apple::Sdb::ShopInfo::CraftItem")) {
      throw new IllegalArgumentException("Invalid CraftItem");
    }

    if (!Set.of(
            "OutputItemId",
            "OutputItemStackCount",
            "Order",
            "RequiredItems",
            "RequiredGold",
            "RequiredLevelRange",
            "RequiredTierAttackPowerRange")
        .containsAll(kids(item, null).stream().map(element -> element.getTagName()).toList())) {
      throw new IllegalArgumentException("Unsupported crafting rule");
    }

    var mats = new LinkedHashMap<String, Integer>();
    for (var pair : kids(child(item, "RequiredItems"), "item")) {
      String id = value(pair, "key");
      int n = positive(value(pair, "value"));
      if (id.isEmpty() || mats.putIfAbsent(id, n) != null) {
        throw new IllegalArgumentException("Invalid recipe ingredient");
      }
    }
    String out = value(item, "OutputItemId"), currentValue = value(item, "RequiredGold");
    int fee = currentValue.isEmpty() ? 0 : Integer.parseInt(currentValue);
    if (fee < 0 || out.isBlank() || mats.isEmpty() || shopId.isBlank()) {
      throw new IllegalArgumentException("Unsupported recipe");
    }

    var currentKey = new Key(shopId, positive(value(entry, "key")));
    var recipe =
        new Recipe(
            out,
            positive(value(item, "OutputItemStackCount")),
            fee,
            ints(value(item, "RequiredLevelRange")),
            ints(value(item, "RequiredTierAttackPowerRange")),
            Collections.unmodifiableMap(mats));
    if (recipes.putIfAbsent(currentKey, recipe) != null) {
      throw new IllegalArgumentException("Duplicate craft ID in shop");
    }
    return currentKey;
  }

  private static void verifyRecipeItems(Database db, Map<Key, Recipe> recipes) throws Exception {
    // Audit all references against actual usable item definitions, not just distinct names in XML.
    try (var connection = db.open();
        var statement = connection.createStatement();
        var rows =
            statement.executeQuery(
                "SELECT DISTINCT i.Id FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab AND m.code<>'PENDING' WHERE i.Id IS NOT NULL")) {
      var ids = new HashSet<String>();
      while (rows.next()) {
        ids.add(rows.getString(1));
      }
      for (var currentRecipe : recipes.values()) {
        if (!ids.contains(currentRecipe.output)
            || !ids.containsAll(currentRecipe.materials.keySet())) {
          throw new IllegalArgumentException(
              "Unresolved craft definition: " + currentRecipe.output);
        }
      }
    }
  }

  private static boolean verifySelectedRecipe(Connection connection, Recipe recipe)
      throws SQLException {
    try (var definition = connection.prepareStatement(
        """
        SELECT COUNT(*), COUNT(m.tab_value), COALESCE(SUM(m.scope='ROLE'),0), MIN(i.InventoryTab)
        FROM ItemInfo i LEFT JOIN inventory_tab_map m
          ON m.code=i.InventoryTab AND m.code<>'PENDING'
        WHERE i.Id=?
        """)) {
      String outputTab = verifySelectedItem(definition, recipe.output);
      for (String material : recipe.materials.keySet()) {
        verifySelectedItem(definition, material);
      }
      return "EQUIPMENT_TAB".equals(outputTab);
    }
  }

  private static String verifySelectedItem(PreparedStatement definition, String item)
      throws SQLException {
    definition.setString(1, item);
    try (var rows = definition.executeQuery()) {
      if (!rows.next() || rows.getInt(1) != 1 || rows.getInt(2) != 1 || rows.getInt(3) != 1) {
        throw new IllegalArgumentException("Unavailable craft definition: " + item);
      }
      return rows.getString(4);
    }
  }

  public int recipeCount() {
    return book.size();
  }

  /**
   * Canonical data-only snapshot for an independent full-catalog check, not an API for choosing
   * outputs.
   */
  public String auditSha256() throws java.security.NoSuchAlgorithmException {
    var digest = java.security.MessageDigest.getInstance("SHA-256");
    var lines = new ArrayList<String>();
    for (var entry : book.entrySet()) {
      var currentKey = entry.getKey();
      var currentRecipe = entry.getValue();
      var parts = new ArrayList<String>();
      new TreeMap<>(currentRecipe.materials).forEach((id, n) -> parts.add(id + ":" + n));
      lines.add(
          String.join(
              "\t",
              currentKey.shop,
              Integer.toString(currentKey.id),
              currentRecipe.output,
              Integer.toString(currentRecipe.count),
              Integer.toString(currentRecipe.gold),
              currentRecipe.level.lo() + ":" + currentRecipe.level.hi(),
              currentRecipe.tier.lo() + ":" + currentRecipe.tier.hi(),
              String.join(",", parts)));
    }
    Collections.sort(lines);
    for (var line : lines) {
      digest.update((line + "\n").getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    return HexFormat.of().formatHex(digest.digest());
  }

  /**
   * fixedNpc is a server-validated visible village NPC; tier comes from the authoritative session
   * panel.
   */
  public Result craft(long owner, String fixedNpc, int recipeId, int count, double tier)
      throws Exception {
    if (owner <= 0 || count <= 0 || count > maxCount || !Double.isFinite(tier)) {
      throw new IllegalArgumentException("Invalid craft selection");
    }

    return EconomyTransaction.write(
        db,
        connection -> craftLocked(connection, owner, fixedNpc, recipeId, count, tier));
  }

  private Result craftLocked(
      Connection connection, long owner, String fixedNpc, int recipeId, int count, double tier)
      throws Exception {
    Recipe recipe = eligibleRecipe(connection, owner, fixedNpc, recipeId, tier);
    boolean equipment = verifySelectedRecipe(connection, recipe);
    int output = Math.multiplyExact(recipe.count, count);
    int fee = Math.multiplyExact(recipe.gold, count);
    long wallet = EconomyTransaction.gold(connection, owner, -(long) fee);
    var spent = consumeMaterials(connection, owner, recipe, count);
    // Check slots AFTER consumed stacks free their slots, still within the same reservation.
    var grants = RewardInventory.give(connection, owner, recipe.output, output);
    if (equipment) {
      initializeEquipment(connection, owner, grants);
    }
    recordGold(connection, owner, fee, wallet);
    return new Result(wallet, fee, List.copyOf(spent), List.copyOf(grants));
  }

  private Recipe eligibleRecipe(
      Connection connection, long owner, String fixedNpc, int recipeId, double tier)
      throws SQLException {
    try (var findGameCharacter =
        connection.prepareStatement(
            "SELECT ch.level,s.Id FROM game_character ch "
                + "JOIN FixedNpcInfo f ON f.Id=? AND f.Shop_table='ShopInfo' "
                + "JOIN ShopInfo s ON s.row_id=f.Shop_row_id AND s.IsCanonical=1 WHERE ch.id=?"
                + EconomyTransaction.activeCharacterClause(connection, "ch")
                + " GROUP BY ch.level,s.Id")) {
      findGameCharacter.setString(1, fixedNpc);
      findGameCharacter.setLong(2, owner);
      try (var rows = findGameCharacter.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Not a configured crafting NPC");
        }
        int level = rows.getInt(1);
        Recipe recipe = book.get(new Key(rows.getString(2), recipeId));
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous crafting NPC");
        }
        if (recipe == null || !recipe.level.has(level) || !recipe.tier.has(tier)) {
          throw new IllegalArgumentException("Not eligible for this recipe");
        }
        return recipe;
      }
    }
  }

  private static List<RewardInventory.Removed> consumeMaterials(
      Connection connection, long owner, Recipe recipe, int count) throws Exception {
    var spent = new ArrayList<RewardInventory.Removed>();
    for (var ingredient : recipe.materials.entrySet()) {
      var used = removeUnexpiredMaterials(
          connection, owner, ingredient.getKey(), Math.multiplyExact(ingredient.getValue(), count));
      for (var removed : used) {
        if (removed.after() != null) {
          continue;
        }
        cleanupDeletedEquipment(connection, owner, removed.before().id());
      }
      spent.addAll(used);
    }
    return spent;
  }

  private static void initializeEquipment(
      Connection connection, long owner, List<FeatureDb.InventoryChange> grants)
      throws SQLException {
    for (var grant : grants) {
      // The existing inventory allocator has already initialized the unique serial, grade and
      // max durability.
      // Fixed base/initial options are read from the template by EquipmentDao; do not roll
      // unidentified loot.
      var row = grant.item();
      if (grant.added() == 1 && row.count() == 1) {
        initializeNewEquipment(connection, owner, row.id(), row.itemRowId());
      }
    }
  }

  private static void initializeNewEquipment(
      Connection connection, long owner, long instance, long item) throws SQLException {
    String initial = """
        SELECT CAST(COALESCE(NULLIF(EquipInfo_InitialEnhanceLevel,''),
          NULLIF(EnhanceInfo_InitialEnhanceLevel,''),'0') AS INTEGER)
        FROM ItemInfo WHERE row_id=? AND InventoryTab='EQUIPMENT_TAB'
        """;
    int written = EconomyTransaction.change(
        connection,
        "UPDATE character_inventory SET enhance_level=(" + initial
            + ") WHERE id=? AND character_id=? AND EXISTS(SELECT 1 FROM ItemInfo"
            + " WHERE row_id=? AND InventoryTab='EQUIPMENT_TAB')",
        item, instance, owner, item);
    if (written != 1) {
      throw new SQLException("Crafted equipment initialization failed");
    }
    // AFTER triggers or a failed write must not commit the ingredients and a wrong initial level.
    try (var readback = connection.prepareStatement(
        "SELECT 1 FROM character_inventory WHERE id=? AND character_id=?"
            + " AND enhance_level=(" + initial + ")")) {
      readback.setLong(1, instance);
      readback.setLong(2, owner);
      readback.setLong(3, item);
      try (var rows = readback.executeQuery()) {
        if (!rows.next()) {
          throw new SQLException("Crafted equipment initial level did not persist");
        }
      }
    }
  }

  private void recordGold(Connection connection, long owner, int fee, long wallet)
      throws SQLException {
    if (fee > 0 && UnifiedGameLedgerRepository.enabled()) {
      var ledger = new UnifiedGameLedgerRepository(connection, 0xE4E4, null);
      ledger.consume(owner, "craft", "GOLD", 0, fee, wallet);
    }
  }

  private static void cleanupDeletedEquipment(Connection connection, long owner, long instanceId)
      throws SQLException {
    EconomyTransaction.change(connection, "DELETE FROM equipment_instance_status WHERE instance_id=?", instanceId);
    EconomyTransaction.change(connection, "DELETE FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?", instanceId, owner);
    DisassembleService.cleanupExtendedAttributes(connection, owner, instanceId);
    if (TradeModels.tableExists(connection, "character_item_enchants")) {
      EconomyTransaction.change(connection, "DELETE FROM character_item_enchants WHERE inventory_id=?", instanceId);
    }
    if (TradeModels.tableExists(connection, "p12_item_jewel_sockets")) {
      EconomyTransaction.change(connection, "DELETE FROM p12_item_jewel_sockets WHERE character_id=? AND item_row_id=?", owner, instanceId);
    }
    if (TradeModels.tableExists(connection, "pending_reidentify_options")) {
      EconomyTransaction.change(
          connection,
          "DELETE FROM pending_reidentify_options WHERE character_id=? AND instance_id=?",
          owner,
          instanceId);
    }
  }

  static List<RewardInventory.Removed> removeUnexpiredMaterials(
      Connection connection, long owner, String item, int quantity) throws SQLException {
    if (quantity < 0) {
      throw new IllegalArgumentException("Required reward item missing: " + item);
    }
    var candidates = readUnexpiredMaterialRows(connection, owner, item);
    long total = 0L;
    for (var row : candidates) {
      total += row.count();
    }
    if (total < quantity) {
      throw new IllegalArgumentException("Required reward item missing: " + item);
    }
    var changes = new ArrayList<RewardInventory.Removed>();
    int remaining = quantity;
    for (var row : candidates) {
      if (remaining == 0) {
        break;
      }
      int taken = Math.min(remaining, row.count());
      changes.add(new RewardInventory.Removed(row, removeMaterialStack(connection, owner, row, taken)));
      remaining -= taken;
    }
    if (remaining != 0) {
      throw new IllegalArgumentException("Required unequipped items missing: " + item);
    }
    return changes;
  }

  private static List<FeatureDb.InvRow> readUnexpiredMaterialRows(
      Connection connection, long owner, String item) throws SQLException {
    String expireFilter = TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? " AND (COALESCE(expire_time,'')='' OR julianday(expire_time)>julianday('now'))" : "";
    String sql = "SELECT id,slot_index,tab,item_row_id,item_id,stack_count,equipped,option_choice"
        + " FROM character_inventory WHERE character_id=? AND item_id=? AND equipped=0 AND slot_index>=0"
        + expireFilter + " ORDER BY tab,slot_index,id";
    var entries = new ArrayList<FeatureDb.InvRow>();
    try (var query = connection.prepareStatement(sql)) {
      query.setLong(1, owner);
      query.setString(2, item);
      try (var rows = query.executeQuery()) {
        while (rows.next()) {
          entries.add(new FeatureDb.InvRow(
              rows.getLong(1), rows.getInt(2), rows.getInt(3), rows.getLong(4),
              rows.getString(5), rows.getInt(6), rows.getInt(7) != 0, rows.getString(8)));
        }
      }
    }
    return entries;
  }

  private static FeatureDb.InvRow removeMaterialStack(
      Connection connection, long owner, FeatureDb.InvRow row, int taken) throws SQLException {
    if (taken == row.count()) {
      if (EconomyTransaction.change(connection, "DELETE FROM character_inventory WHERE id=? AND character_id=?", row.id(), owner) != 1) {
        throw new SQLException("Material inventory removal was not persisted");
      }
      return null;
    }
    if (EconomyTransaction.change(connection, "UPDATE character_inventory SET stack_count=stack_count-? WHERE id=? AND character_id=?", taken, row.id(), owner) != 1) {
      throw new SQLException("Material inventory removal was not persisted");
    }
    return new FeatureDb.InvRow(
        row.id(), row.slot(), row.tab(), row.itemRowId(), row.itemId(),
        row.count() - taken, false, row.optionChoice());
  }
}
