// 【模块职责】处理装备耐久消耗、修理及可鉴定选项。
// 【上游入口与下游输出】CraftingSync 调用；从物品规则及 character_inventory 读取等级、耐久和装备信息。
// 【线程模型与不变量】按角色与实例归属操作；修理的钱包变化和耐久恢复在同一业务提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】变动费用或选项概率先核对原配置，再测试不足余额和重复鉴定。

package org.jfzr.economy;

import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import org.jfzr.economy.zenith.ReforgeCatalystJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.w3c.dom.Element;
import static org.jfzr.economy.SdbEconomyXml.*;

/**
 * Immutable source tables; owner, price, current state and material balances checked under one
 * reservation.
 */
public final class RepairAndOptionService {
  public record Gear(
      long id,
      String item,
      String part,
      String grade,
      int level,
      double max,
      double current,
      String worn) {}

  public record Repair(long wallet, int fee, List<Gear> repaired) {}

  public record Identification(
      long wallet,
      long instance,
      String worn,
      Map<String, Double> rolls,
      List<RewardInventory.Removed> consumed) {}

  private record Stat(String id, double lo, double hi, double weight) {}

  private record Pool(Range level, Range slots, List<Stat> stats, boolean extraTypes) {}

  private record Cost(Range level, int gold, Map<String, Integer> mats) {}

  private final Database db;
  private final SalvageFormulas prices;
  private final double rate, weaponWear, armorWear, accessoryWear;
  private final Map<String, List<Pool>> pools = new HashMap<>();
  private final Map<String, List<Cost>> costs = new HashMap<>();
  private static final String SOURCE = "p3:SDB-identify";

  public RepairAndOptionService(Database db, Path resource) throws Exception {
    this.db = db;
    prices = new SalvageFormulas(resource);
    Path root = resource.resolve("Common/Database");
    var gen = only(read(root, "GeneralInfo_CN.xml"));
    rate = positiveField(gen, "RepairFeeRateOfEquipmentPrice");
    weaponWear = positiveField(gen, "WeaponDurabilityDecreasePerHit");
    armorWear = positiveField(gen, "ArmorDurabilityDecreasePerHit");
    accessoryWear = positiveField(gen, "AccessoryDurabilityDecreasePerHit");
    loadOptionPools(root);
    loadIdentifyCosts(root);
  }

  private void loadOptionPools(Path root) throws Exception {
    for (var element : kids(only(read(root, "IdentifyOptionList.xml")), "item")) {
      for (var part : kids(only(read(root, file(element))), "item")) {
        addOptionFamilies(part);
      }
    }
  }

  private void addOptionFamilies(Element part) {
    for (String kind : List.of("OptionDetails", "GoodOptionDetails")) {
      String key = value(part, "EquipPart") + "|" + value(part, "Grade") + "|" + kind;
      // Specialized equipment/categories must never accidentally select the generic pool.
      if (!value(part, "EquipCategory").isBlank() || !value(part, "Id").isBlank()) {
        continue;
      }

      for (var detail : kids(child(part, kind), "item")) {
        addOptionPool(key, detail);
      }
    }
  }

  private void addOptionPool(String key, Element detail) {
    var stats = new ArrayList<Stat>();
    boolean special = false;
    var keys = new HashSet<String>();
    for (var currentElement : kids(child(detail, "Statuses"), "item")) {
      if (!"ADD".equals(value(currentElement, "IncreaseType"))) {
        special = true;
        continue;
      }
      String id = value(currentElement, "Id");
      if (id.isBlank() || !keys.add(id)) {
        special = true;
        continue;
      }
      var pair = pair(value(currentElement, "ValueRange"));
      double w = Double.parseDouble(value(currentElement, "Probability"));
      if (w > 0 && Double.isFinite(w)) {
        stats.add(new Stat(id, pair[0], pair[1], w));
      } else if (w != 0) {
        throw new IllegalArgumentException("Invalid option weight");
      }
    }
    for (String field : List.of("EventOptionCountRange", "MasteryStatusCountRange")) {
      String currentValue = value(detail, field);
      if (!currentValue.isBlank() && ints(currentValue).hi() > 0) {
        special = true;
      }
    }
    pools
        .computeIfAbsent(key, text -> new ArrayList<>())
        .add(
            new Pool(
                ints(value(detail, "LevelRange")),
                ints(value(detail, "StatusCountRange")),
                List.copyOf(stats),
                special));
  }

  private void loadIdentifyCosts(Path root) throws Exception {
    var identify = child(only(read(root, "Item/IdentifyUnsealCostInfo.xml")), "IdentifyCost");
    for (var localElement : kids(identify, "item")) {
      if (!"IDENTIFY".equals(value(localElement, "CostType"))) {
        continue;
      }

      var mats = new LinkedHashMap<String, Integer>();
      for (var element2 : kids(child(localElement, "Materials"), "item")) {
        mats.merge(value(element2, "key"), positive(value(element2, "value")), Math::addExact);
      }

      int gold = Integer.parseInt(value(localElement, "Gold"));
      if (gold < 0) {
        throw new IllegalArgumentException("Negative cost");
      }

      costs
          .computeIfAbsent(value(localElement, "Grade"), inputText -> new ArrayList<>())
          .add(new Cost(ints(value(localElement, "LevelRange")), gold, Map.copyOf(mats)));
    }
  }

  private static double positiveField(Element root, String positiveFieldKey) {
    var list = root.getElementsByTagName(positiveFieldKey);
    if (list.getLength() != 1) {
      throw new IllegalArgumentException("Missing/ambiguous " + positiveFieldKey);
    }

    double x = Double.parseDouble(((Element) list.item(0)).getAttribute("value"));
    if (x < 0 || !Double.isFinite(x)) {
      throw new IllegalArgumentException("Invalid " + positiveFieldKey);
    }
    return x;
  }

  public int repairFee(Gear inputGear) {
    if (!(inputGear.max > 0)
        || !Double.isFinite(inputGear.max)
        || !Double.isFinite(inputGear.current)
        || inputGear.current < 0
        || inputGear.current > inputGear.max) {
      throw new IllegalArgumentException("Invalid durability");
    }

    double fee =
        Math.ceil(
            prices.equipmentPrice(inputGear.level, inputGear.grade)
                * rate
                * ((inputGear.max - inputGear.current) / inputGear.max));
    if (!(fee >= 0 && fee <= Integer.MAX_VALUE)) {
      throw new IllegalArgumentException("Invalid repair fee");
    }
    return (int) fee;
  }

  private static final String GEAR =
      """
        SELECT v.id,v.item_id,i.EquipInfo_EquipPart,v.grade,CAST(i.ItemLevel AS INTEGER),CAST(i.EquipInfo_MaxDurability AS REAL),v.durability,e.slot
        FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
        LEFT JOIN character_equipment e ON e.character_id=v.character_id AND e.instance_id=v.id
        WHERE v.character_id=? AND v.stack_count=1 AND ((e.slot IS NOT NULL AND v.equipped=1) OR (e.slot IS NULL AND v.equipped=0 AND v.slot_index>=0))
        AND i.InventoryTab='EQUIPMENT_TAB' AND COALESCE(i.EquipInfo_EquipPart,'')<>'' """;

  private static Gear gear(ResultSet rows) throws SQLException {
    return new Gear(
        rows.getLong(1),
        rows.getString(2),
        rows.getString(3),
        rows.getString(4),
        rows.getInt(5),
        rows.getDouble(6),
        rows.getDouble(7),
        rows.getString(8));
  }

  private static Gear one(Connection connection, long owner, long instance) throws SQLException {
    try (var statement = connection.prepareStatement(GEAR + " AND v.id=?")) {
      statement.setLong(1, owner);
      statement.setLong(2, instance);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Not owned equipment");
        }
        var currentGear = gear(rows);
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous equipment");
        }
        return currentGear;
      }
    }
  }

  public enum Wear {
    WEAPON_HIT,
    ARMOR_HIT,
    ACCESSORY_HIT
  }

  /** Server gameplay hook only. Never accepts client wear amounts, not exposed as a packet. */
  public double wear(long owner, long instance, Wear event) throws Exception {
    return EconomyTransaction.write(
        db,
        connection -> {
          var currentGear = one(connection, owner, instance);
          if (currentGear.worn == null) {
            throw new IllegalArgumentException("Not worn");
          }

          boolean weapon = currentGear.part.equals("MAIN_WEAPON"),
              accessory = Set.of("NECKLACE", "EARRING", "RING").contains(currentGear.part);
          Wear expectedSlot;
          if (weapon) {
            expectedSlot = Wear.WEAPON_HIT;
          } else {
            if (accessory) {
              expectedSlot = Wear.ACCESSORY_HIT;
            } else {
              expectedSlot = Wear.ARMOR_HIT;
            }
          }
          if (event != (expectedSlot)) {
            throw new IllegalArgumentException("Invalid wear event");
          }

          repairFee(currentGear);
          double next =
              Math.max(
                  0,
                  currentGear.current
                      - switch (event) {
                        case WEAPON_HIT -> weaponWear;
                        case ARMOR_HIT -> armorWear;
                        case ACCESSORY_HIT -> accessoryWear;
                      });
          EconomyTransaction.change(
              connection,
              "UPDATE character_inventory SET durability=? WHERE id=? AND character_id=?",
              next,
              instance,
              owner);
          return next;
        });
  }

  public Repair repair(long owner, Long selected) throws Exception {
    return repairScope(owner, selected, false);
  }

  /** Repairs ALL worn and bag equipment (0xD1E1 IsEquipmentRepair == 0). */
  public Repair repairAll(long owner) throws Exception {
    return repairScope(owner, null, true);
  }

  private Repair repairScope(long owner, Long selected, boolean includeBag) throws Exception {
    return EconomyTransaction.write(
        db,
        connection -> {
          var items = new ArrayList<Gear>();
          if (selected != null) {
            items.add(one(connection, owner, selected));
          } else {
            String filter =
                includeBag
                    ? " AND CAST(i.EquipInfo_MaxDurability AS REAL)>0 ORDER BY v.id"
                    : " AND e.slot IS NOT NULL AND CAST(i.EquipInfo_MaxDurability AS REAL)>0 ORDER BY v.id";
            try (var statement = connection.prepareStatement(GEAR + filter)) {
              statement.setLong(1, owner);
              try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                  items.add(gear(rows));
                }
              }
            }
          }
          var changed = new ArrayList<Gear>();
          int fee = 0;
          for (var currentGear : items) {
            fee = Math.addExact(fee, repairFee(currentGear));
            if (currentGear.current < currentGear.max) {
              changed.add(currentGear);
            }
          }
          long wallet = EconomyTransaction.gold(connection, owner, -(long) fee);
          for (var localGear : changed) {
            if (EconomyTransaction.change(
                    connection,
                    "UPDATE character_inventory SET durability=? WHERE id=? AND character_id=? AND durability=?",
                    localGear.max,
                    localGear.id,
                    owner,
                    localGear.current)
                != 1) {
              throw new SQLException("Repair target changed");
            }
          }

          recordOrdinaryRepair(connection, owner, fee, wallet, selected);
          return new Repair(wallet, fee, List.copyOf(changed));
        });
  }

  private void recordOrdinaryRepair(
      Connection connection, long owner, int fee, long wallet, Long selected) throws SQLException {
    if (selected == null && fee > 0 && db.solo().enabled() && UnifiedGameLedgerRepository.enabled()) {
      var journal = new UnifiedGameLedgerRepository(connection, 0xD1E1, null);
      journal.consume(owner, "repair", "GOLD", 0, fee, wallet);
    }
  }

  /**
   * Only the server selects the seed. Stable list order and SplittableRandom make a saved seed
   * reproducible.
   */
  static Map<String, Double> roll(Pool inputPool, long seed) {
    if (inputPool.extraTypes || inputPool.slots.hi() > inputPool.stats.size()) {
      throw new IllegalArgumentException("Unverified non-status option family");
    }

    var rng = new SplittableRandom(seed);
    int n = rng.nextInt(inputPool.slots.lo(), inputPool.slots.hi() + 1);
    var remaining = new ArrayList<>(inputPool.stats);
    var roll = new LinkedHashMap<String, Double>();
    for (int i = 0; i < n; i++) {
      double total = 0;
      for (var stat : remaining) {
        total += stat.weight;
      }
      double draw = rng.nextDouble(total);
      int pick = remaining.size() - 1;
      for (int j = 0; j < remaining.size(); j++) {
        draw -= remaining.get(j).weight;
        if (draw < 0) {
          pick = j;
          break;
        }
      }
      var currentStat = remaining.remove(pick);
      double v =
          currentStat.lo == currentStat.hi
              ? currentStat.lo
              : rng.nextDouble(currentStat.lo, currentStat.hi);
      roll.put(currentStat.id, v);
    }
    return Collections.unmodifiableMap(roll);
  }

  private static <T> T unique(List<T> values) {
    if (values.size() != 1) {
      throw new IllegalArgumentException("Absent or ambiguous option rule");
    }
    return values.get(0);
  }

  public Identification identify(long owner, long instance, Long catalyst, long seed)
      throws Exception {
    return identify(owner, instance, null, null, catalyst, seed, false);
  }

  Identification reassignNative(long owner, long instance, long catalyst, long seed) throws Exception {
    return identify(owner, instance, null, null, catalyst, seed, true);
  }

  public Identification identifyBag(long owner, int tab, int slot, long seed) throws Exception {
    if (tab < 0 || slot < 0) {
      throw new IllegalArgumentException("Invalid bag location");
    }

    return identify(owner, 0L, tab, slot, null, seed, false);
  }

  private Identification identify(
      long owner, long instance, Integer tab, Integer slot, Long catalyst, long seed, boolean reassign)
      throws Exception {
    return EconomyTransaction.write(
        db,
        connection -> {
          long target = equipmentInstance(connection, owner, instance, tab, slot);
          Gear currentGear = one(connection, owner, target);
          boolean good = catalyst != null;
          IdentificationBase details = readIdentificationBase(connection, owner, currentGear.id);
          var rolled = rollOptions(currentGear, details, good, seed);
          var consumed = new ArrayList<RewardInventory.Removed>();
          int fee = 0;
          if (good) {
            boolean journal = reassign && db.solo().enabled() && UnifiedGameLedgerRepository.enabled();
            consumed.add(useCatalyst(connection, owner, catalyst, journal));
          } else {
            fee = chargeIdentifyMaterials(connection, owner, currentGear, consumed);
          }
          long wallet = EconomyTransaction.gold(connection, owner, -(long) fee);
          EconomyTransaction.change(
              connection,
              "DELETE FROM equipment_instance_status WHERE instance_id=? AND kind='STATUS' AND source=?",
              currentGear.id,
              SOURCE);
          saveRolledStats(connection, currentGear, rolled, details.stats());
          EconomyTransaction.change(
              connection,
              "UPDATE character_inventory SET option_choice=? WHERE id=? AND character_id=?",
              SOURCE,
              currentGear.id,
              owner);
          if (tab != null) {
            recordIdentifyGold(connection, owner, fee, wallet);
          }
          return new Identification(
              wallet, currentGear.id, currentGear.worn, rolled, List.copyOf(consumed));
        });
  }

  private void recordIdentifyGold(Connection connection, long owner, int fee, long wallet)
      throws SQLException {
    if (fee > 0 && db.solo().enabled() && UnifiedGameLedgerRepository.enabled()) {
      var journal = new UnifiedGameLedgerRepository(connection, 0x2845, null);
      journal.consume(owner, "identify", "GOLD", 0, fee, wallet);
    }
  }

  private record IdentificationBase(String flag, String known, Map<String, Double> stats) {}

  private static long equipmentInstance(
      Connection connection, long owner, long instance, Integer tab, Integer slot)
      throws SQLException {
    long target = instance;
    if (tab != null) {
      try (var findCharacterInventory =
          connection.prepareStatement(
              "SELECT id FROM character_inventory WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0")) {
        findCharacterInventory.setLong(1, owner);
        findCharacterInventory.setInt(2, tab);
        findCharacterInventory.setInt(3, slot);
        try (var rows = findCharacterInventory.executeQuery()) {
          if (!rows.next()) {
            throw new IllegalArgumentException("No equipment in bag position");
          }
          target = rows.getLong(1);
          if (rows.next()) {
            throw new IllegalArgumentException("Ambiguous bag location");
          }
        }
      }
    }
    return target;
  }

  private static IdentificationBase readIdentificationBase(
      Connection connection, long owner, long instance) throws SQLException {
    String flag, known;
    Map<String, Double> base = new HashMap<>();
    try (var currentFindCharacterInventory =
        connection.prepareStatement(
            """
         SELECT i.EquipInfo_Identified,v.option_choice,i.EquipInfo_Status_key,i.EquipInfo_Status_value,d.attack_power,
                i.EquipInfo_SpecificIdentifyTableId FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id
         LEFT JOIN item_detail d ON d.equip_id=i.row_id WHERE v.character_id=? AND v.id=?""")) {
      currentFindCharacterInventory.setLong(1, owner);
      currentFindCharacterInventory.setLong(2, instance);
      try (var currentRows = currentFindCharacterInventory.executeQuery()) {
        currentRows.next();
        flag = currentRows.getString(1);
        known = currentRows.getString(2);
        if (currentRows.getString(6) != null && !currentRows.getString(6).isBlank()) {
          throw new IllegalArgumentException("Special identify table");
        }

        if (currentRows.getString(3) != null) {
          String[] split = currentRows.getString(3).split("\\|"),
              currentSplit = currentRows.getString(4).split("\\|");
          if (split.length != currentSplit.length) {
            throw new IllegalArgumentException("Invalid base stats");
          }
          for (int i = 0; i < split.length; i++) {
            base.put(split[i].trim(), Double.parseDouble(currentSplit[i].trim()));
          }
        }
        if (currentRows.getObject(5) instanceof Number number) {
          base.put("AttackPower", number.doubleValue());
        }
      }
    }
    return new IdentificationBase(flag, known, base);
  }

  private Map<String, Double> rollOptions(
      Gear currentGear, IdentificationBase details, boolean good, long seed) {
    String known = details.known();
    boolean marked = SOURCE.equals(known) || "true".equalsIgnoreCase(details.flag());
    if ((known != null && !known.isBlank() && !SOURCE.equals(known)) || marked != good) {
      throw new IllegalArgumentException("Wrong identify state");
    }

    String kind = good ? "GoodOptionDetails" : "OptionDetails";
    var pool =
        unique(
            pools
                .getOrDefault(currentGear.part + "|" + currentGear.grade + "|" + kind, List.of())
                .stream()
                .filter(inputPool -> inputPool.level.has(currentGear.level))
                .toList());
    var rolled = roll(pool, seed);
    return rolled;
  }

  private static RewardInventory.Removed useCatalyst(
      Connection connection, long owner, long catalyst, boolean journal)
      throws SQLException {
    // Only the unrestricted single consumable family: no paid locks, choices, pet tables,
    // or level-restricted variants.
    try (var localFindCharacterInventory =
        connection.prepareStatement(
            """
          SELECT v.id,v.stack_count,v.item_id,v.slot_index,v.tab,v.item_row_id,v.option_choice FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id
          WHERE v.id=? AND v.character_id=? AND v.equipped=0 AND v.slot_index>=0 AND v.stack_count>0 AND i.UsableInfo_UseEffect='REIDENTIFY_ALL_GOOD'
            AND i.UsableInfo_Params_key='TargetItemType' AND i.UsableInfo_Params_value='ALL'
            AND replace(i.UsableInfo_TargetLimitGrade,' ','')='(0,0)' AND replace(i.UsableInfo_TargetLimitItemLevel,' ','')='(0,0)'
            AND replace(i.UsableInfo_LimitLevel,' ','')='(0,0)'""")) {
      localFindCharacterInventory.setLong(1, catalyst);
      localFindCharacterInventory.setLong(2, owner);
      try (var localRows = localFindCharacterInventory.executeQuery()) {
        if (!localRows.next()) {
          throw new IllegalArgumentException("Missing eligible reforge catalyst");
        }

        var before =
            new org.jfzr.feature.FeatureDb.InvRow(
                localRows.getLong(1),
                localRows.getInt(4),
                localRows.getInt(5),
                localRows.getLong(6),
                localRows.getString(3),
                localRows.getInt(2),
                false,
                localRows.getString(7));
        var after =
            before.count() == 1
                ? null
                : new org.jfzr.feature.FeatureDb.InvRow(
                    before.id(),
                    before.slot(),
                    before.tab(),
                    before.itemRowId(),
                    before.itemId(),
                    before.count() - 1,
                    false,
                    before.optionChoice());
        return consumeCatalyst(connection, owner, before, after, journal);
      }
    }
  }

  private static RewardInventory.Removed consumeCatalyst(
      Connection db, long owner, org.jfzr.feature.FeatureDb.InvRow before,
      org.jfzr.feature.FeatureDb.InvRow after, boolean journal) throws SQLException {
    ReforgeCatalystJournal proof = null;
    if (journal) {
      proof = ReforgeCatalystJournal.begin(db, owner, before);
    }
    String sql = after == null
        ? "DELETE FROM character_inventory WHERE id=? AND character_id=?"
        : "UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=? AND character_id=?";
    if (EconomyTransaction.change(db, sql, before.id(), owner) != 1) {
      throw new SQLException("Reforge catalyst was not consumed");
    }
    if (proof != null) {
      proof.consumed(db, after == null ? 0 : after.count());
    }
    return new RewardInventory.Removed(before, after);
  }

  private int chargeIdentifyMaterials(
      Connection connection, long owner, Gear currentGear, List<RewardInventory.Removed> consumed)
      throws Exception {
    var cost =
        unique(
            costs.getOrDefault(currentGear.grade, List.of()).stream()
                .filter(inputCost -> inputCost.level.has(currentGear.level))
                .toList());
    int fee = cost.gold;
    for (var entry : cost.mats.entrySet()) {
      consumed.addAll(RewardInventory.remove(connection, owner, entry.getKey(), entry.getValue()));
    }
    return fee;
  }

  private static void saveRolledStats(
      Connection connection, Gear currentGear, Map<String, Double> rolled, Map<String, Double> base)
      throws SQLException {
    for (var currentEntry : rolled.entrySet()) {
      double factor = statusFactor(connection, currentGear.level, currentEntry.getKey());
      double finalValue =
          (base.getOrDefault(currentEntry.getKey(), 0d) + currentEntry.getValue()) * factor;
      if (!Double.isFinite(finalValue)) {
        throw new IllegalArgumentException("Invalid resolved status");
      }

      // Do not replace a status owned by an independent subsystem; the transaction rolls back
      // on conflict.
      EconomyTransaction.change(
          connection,
          "INSERT INTO equipment_instance_status(instance_id,kind,status_key,value,source) VALUES(?,'STATUS',?,?,?)",
          currentGear.id,
          currentEntry.getKey(),
          finalValue,
          SOURCE);
    }
  }

  private static double statusFactor(Connection connection, int level, String key)
      throws SQLException {
    double factor = 1;
    try (var findEquipmentLevelStatus =
        connection.prepareStatement(
            "SELECT factor FROM equipment_level_status WHERE level=? AND status_key=?")) {
      findEquipmentLevelStatus.setInt(1, level);
      findEquipmentLevelStatus.setString(2, key);
      try (var rows2 = findEquipmentLevelStatus.executeQuery()) {
        if (rows2.next()) {
          factor = rows2.getDouble(1);
        } else if (key.equals("AttackPower")) {
          factor = nativeAttackPowerFactor(connection, level);
        }
      }
    }
    return factor;
  }

  private static double nativeAttackPowerFactor(Connection connection, int level)
      throws SQLException {
    try (var findItemStatusByLevel =
        connection.prepareStatement(
            "SELECT attack_power FROM item_status_by_level WHERE level=?")) {
      findItemStatusByLevel.setInt(1, level);
      try (var rows3 = findItemStatusByLevel.executeQuery()) {
        if (rows3.next()) {
          return rows3.getDouble(1);
        }
      }
    }
    return 1.0;
  }
}
