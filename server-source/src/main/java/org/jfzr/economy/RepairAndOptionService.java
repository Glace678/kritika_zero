// 【模块职责】处理装备耐久消耗、修理及可鉴定选项。
// 【上游入口与下游输出】CraftingSync 调用；从物品规则及 character_inventory 读取等级、耐久和装备信息。
// 【线程模型与不变量】按角色与实例归属操作；修理的钱包变化和耐久恢复在同一业务提交。
// 【安全修改指南（供人类与轻量 AI 阅读）】变动费用或选项概率先核对原配置，再测试不足余额和重复鉴定。

package org.jfzr.economy;

import static org.jfzr.economy.EquipmentIdentificationValues.SOURCE;
import java.nio.file.Path;
import java.sql.*;
import java.util.*;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao;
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

  public record ReidentifyModifiers(
      String protectorItemId, String evaluationItemId, Map<Integer, String> changeOptions) {}

  public record PendingReidentify(
      long wallet,
      long instance,
      String worn,
      Map<String, Double> candidateOptions,
      List<Integer> lockedIndices,
      List<RewardInventory.Removed> consumed) {}

  public record PendingConfirm(
      long instance, String worn, boolean confirmed, Map<String, Double> appliedOptions) {}

  private final Database db;
  private final SalvageFormulas prices;
  private final double rate, weaponWear, armorWear, accessoryWear;
  private final NativeEquipmentOptions options;

  public RepairAndOptionService(Database db, Path resource) throws Exception {
    this.db = db;
    prices = new SalvageFormulas(resource);
    Path root = resource.resolve("Common/Database");
    var gen = only(read(root, "GeneralInfo_CN.xml"));
    rate = positiveField(gen, "RepairFeeRateOfEquipmentPrice");
    weaponWear = positiveField(gen, "WeaponDurabilityDecreasePerHit");
    armorWear = positiveField(gen, "ArmorDurabilityDecreasePerHit");
    accessoryWear = positiveField(gen, "AccessoryDurabilityDecreasePerHit");
    options = new NativeEquipmentOptions(root);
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
            expectedSlot = accessory ? Wear.ACCESSORY_HIT : Wear.ARMOR_HIT;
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
          if (EconomyTransaction.change(
                  connection,
                  "UPDATE character_inventory SET durability=? WHERE id=? AND character_id=?",
                  next, instance, owner) != 1) {
            throw new SQLException("Wear durability not persisted");
          }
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
          var items = repairItems(connection, owner, selected, includeBag);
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

  private static List<Gear> repairItems(
      Connection connection, long owner, Long selected, boolean includeBag) throws SQLException {
    if (selected != null) {
      return List.of(one(connection, owner, selected));
    }
    String filter = includeBag
        ? " AND CAST(i.EquipInfo_MaxDurability AS REAL)>0 ORDER BY v.id"
        : " AND e.slot IS NOT NULL AND CAST(i.EquipInfo_MaxDurability AS REAL)>0 ORDER BY v.id";
    var items = new ArrayList<Gear>();
    try (var statement = connection.prepareStatement(GEAR + filter)) {
      statement.setLong(1, owner);
      try (var rows = statement.executeQuery()) {
        while (rows.next()) {
          items.add(gear(rows));
        }
      }
    }
    return items;
  }

  private void recordOrdinaryRepair(
      Connection connection, long owner, int fee, long wallet, Long selected) throws SQLException {
    if (selected == null && fee > 0 && db.solo().enabled() && UnifiedGameLedgerRepository.enabled()) {
      var journal = new UnifiedGameLedgerRepository(connection, 0xD1E1, null);
      journal.consume(owner, "repair", "GOLD", 0, fee, wallet);
    }
  }

  public Identification identify(long owner, long instance, Long catalyst, long seed)
      throws Exception {
    return identify(owner, instance, null, null, catalyst, seed, false);
  }

  public Identification reassignNative(long owner, long instance, long catalyst, long seed) throws Exception {
    return identify(owner, instance, null, null, catalyst, seed, true);
  }

  public Identification identifyBag(long owner, int tab, int slot, long seed) throws Exception {
    if (tab < 0 || slot < 0) {
      throw new IllegalArgumentException("Invalid bag location");
    }

    return identify(owner, 0L, tab, slot, null, seed, false);
  }

  public PendingReidentify reidentifyWithModifiers(
      long owner, int tab, int slot, String catalystItemId, ReidentifyModifiers modifiers, long seed)
      throws Exception {
    if (tab < 0 || slot < 0 || catalystItemId == null || catalystItemId.isBlank()) {
      throw new IllegalArgumentException("Invalid reidentify target or catalyst");
    }
    var mods = modifiers != null ? modifiers : new ReidentifyModifiers("", "", Map.of());
    String protectorId = mods.protectorItemId() == null ? "" : mods.protectorItemId().trim();
    String evaluationId = mods.evaluationItemId() == null ? "" : mods.evaluationItemId().trim();
    return EconomyTransaction.write(
        db,
        connection ->
            stageReidentifyTx(
                connection, owner, tab, slot, catalystItemId, protectorId, evaluationId, mods.changeOptions(), seed));
  }

  private PendingReidentify stageReidentifyTx(
      Connection connection, long owner, int tab, int slot, String catalystItemId,
      String protectorId, String evaluationId, Map<Integer, String> changeOptions, long seed)
      throws SQLException {
    Gear gear = one(connection, owner, equipmentInstance(connection, owner, 0L, tab, slot));
    var details = EquipmentIdentificationValues.read(connection, owner, gear.id);
    assertIdentifiedState(details, true);
    var existing = EquipmentIdentificationValues.readIdentifiedOptions(connection, gear.id);
    var consumed = new ArrayList<RewardInventory.Removed>();
    var lockedIndices = new ArrayList<Integer>();
    boolean journal = db.solo().enabled() && UnifiedGameLedgerRepository.enabled();
    try {
      var locked = EquipmentIdentificationValues.consumeReidentifyBundle(
          connection, owner, catalystItemId, protectorId, evaluationId,
          existing, changeOptions, journal, lockedIndices, consumed);
      var rolledUnlocked = options.rollWithLocks(gear.part, gear.grade, gear.level, true, seed, locked.keySet());
      var candidate = new LinkedHashMap<String, Double>(locked);
      candidate.putAll(EquipmentIdentificationValues.resolveValues(connection, gear, rolledUnlocked, details.stats()));
      long wallet = EconomyTransaction.gold(connection, owner, 0L);
      EquipmentIdentificationValues.savePending(
          connection, owner,
          new EquipmentIdentificationValues.PendingRecord(
              gear.id, candidate, lockedIndices, protectorId, evaluationId, catalystItemId, System.currentTimeMillis()));
      return new PendingReidentify(
          wallet, gear.id, gear.worn, Collections.unmodifiableMap(candidate),
          List.copyOf(lockedIndices), List.copyOf(consumed));
    } catch (P12WaveStateDao.BusinessRejectionException rejected) {
      throw new IllegalArgumentException(rejected.getMessage(), rejected);
    }
  }

  public PendingConfirm confirmPendingReidentify(long owner, Long instanceId, boolean confirm)
      throws Exception {
    return EconomyTransaction.write(
        db,
        connection -> {
          var pending = EquipmentIdentificationValues.loadPending(connection, owner, instanceId);
          if (pending == null) {
            return null;
          }
          Gear gear = one(connection, owner, pending.instanceId());
          if (confirm) {
            EquipmentIdentificationValues.writeResolved(connection, gear.id, pending.candidateOptions());
            if (EconomyTransaction.change(
                    connection,
                    "UPDATE character_inventory SET option_choice=? WHERE id=? AND character_id=?",
                    SOURCE, gear.id, owner) != 1) {
              throw new SQLException("Identification state not persisted");
            }
          }
          if (EquipmentIdentificationValues.deletePending(connection, owner, gear.id) != 1) {
            throw new SQLException("Pending reidentify record not removed");
          }
          return new PendingConfirm(
              gear.id, gear.worn, confirm,
              confirm ? Collections.unmodifiableMap(pending.candidateOptions()) : Map.of());
        });
  }

  public void clearPendingIfExists(long owner, long instanceId) throws Exception {
    EconomyTransaction.write(
        db,
        connection -> {
          EquipmentIdentificationValues.deletePending(connection, owner, instanceId);
          return null;
        });
  }

  private static void assertIdentifiedState(EquipmentIdentificationValues.Base details, boolean good) {
    String known = details.known();
    boolean marked = SOURCE.equals(known) || "true".equalsIgnoreCase(details.flag());
    if ((known != null && !known.isBlank() && !SOURCE.equals(known)) || marked != good) {
      throw new IllegalArgumentException("Wrong identify state");
    }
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
          var details = EquipmentIdentificationValues.read(connection, owner, currentGear.id);
          var rolled = rollOptions(currentGear, details, good, seed);
          var consumed = new ArrayList<RewardInventory.Removed>();
          int fee = 0;
          if (good) {
            boolean journal = db.solo().enabled() && UnifiedGameLedgerRepository.enabled();
            int opcode = reassign ? 0xCA0C : 0xDAFF;
            try {
              consumed.add(useCatalyst(connection, owner, catalyst, journal, opcode));
            } catch (P12WaveStateDao.BusinessRejectionException rejected) {
              throw new IllegalArgumentException(rejected.getMessage(), rejected);
            }
          } else {
            fee = chargeIdentifyMaterials(connection, owner, currentGear, consumed);
          }
          long wallet = EconomyTransaction.gold(connection, owner, -(long) fee);
          EquipmentIdentificationValues.replace(connection, currentGear, rolled, details.stats());
          if (EconomyTransaction.change(
                  connection,
                  "UPDATE character_inventory SET option_choice=? WHERE id=? AND character_id=?",
                  SOURCE, currentGear.id, owner) != 1) {
            throw new SQLException("Identification state not persisted");
          }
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

  private static long equipmentInstance(
      Connection connection, long owner, long instance, Integer tab, Integer slot)
      throws SQLException {
    if (tab == null) {
      return instance;
    }
    String sql = "SELECT id FROM character_inventory "
        + "WHERE character_id=? AND tab=? AND slot_index=? AND equipped=0";
    try (var find = connection.prepareStatement(sql)) {
      find.setLong(1, owner);
      find.setInt(2, tab);
      find.setInt(3, slot);
      try (var rows = find.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("No equipment in bag position");
        }
        long target = rows.getLong(1);
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous bag location");
        }
        return target;
      }
    }
  }

  private Map<String, Double> rollOptions(
      Gear currentGear, EquipmentIdentificationValues.Base details, boolean good, long seed) {
    String known = details.known();
    boolean marked = SOURCE.equals(known) || "true".equalsIgnoreCase(details.flag());
    if ((known != null && !known.isBlank() && !SOURCE.equals(known)) || marked != good) {
      throw new IllegalArgumentException("Wrong identify state");
    }

    return options.roll(currentGear.part, currentGear.grade, currentGear.level, good, seed);
  }

  private static RewardInventory.Removed useCatalyst(
      Connection connection, long owner, long catalyst, boolean journal, int opcode)
      throws SQLException {
    // Only the unrestricted single consumable family: no paid locks, choices, pet tables,
    // or level-restricted variants.
    String expireFilter = TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? " AND (COALESCE(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))"
        : "";
    try (var localFindCharacterInventory =
        connection.prepareStatement(
            """
          SELECT v.id,v.stack_count,v.item_id,v.slot_index,v.tab,v.item_row_id,v.option_choice FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
          WHERE v.id=? AND v.character_id=? AND v.equipped=0 AND v.slot_index>=0 AND v.stack_count>0 AND i.UsableInfo_UseEffect='REIDENTIFY_ALL_GOOD'
            AND i.UsableInfo_Params_key='TargetItemType' AND i.UsableInfo_Params_value='ALL'
            AND replace(i.UsableInfo_TargetLimitGrade,' ','')='(0,0)' AND replace(i.UsableInfo_TargetLimitItemLevel,' ','')='(0,0)'
            AND replace(i.UsableInfo_LimitLevel,' ','')='(0,0)'""" + expireFilter)) {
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
        return EquipmentIdentificationValues.decrementRow(connection, owner, before, journal, opcode);
      }
    }
  }

  private int chargeIdentifyMaterials(
      Connection connection, long owner, Gear currentGear, List<RewardInventory.Removed> consumed)
      throws Exception {
    var cost = options.price(currentGear.grade, currentGear.level);
    int fee = cost.gold();
    for (var entry : cost.mats().entrySet()) {
      consumed.addAll(
          CraftingService.removeUnexpiredMaterials(connection, owner, entry.getKey(), entry.getValue()));
    }
    return fee;
  }

}
