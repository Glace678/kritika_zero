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
      List<RewardInventory.Removed> consumed,
      boolean pending) {}

  public enum PendingConfirmStatus {
    APPLIED,
    CANCELLED,
    STALE_CLEARED
  }

  public record PendingConfirm(
      long instance,
      String worn,
      boolean confirmed,
      PendingConfirmStatus status,
      Map<String, Double> appliedOptions) {}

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

  private static String expireFilter(Connection connection) throws SQLException {
    return TradeModels.columnExists(connection, "character_inventory", "expire_time")
        ? " AND (COALESCE(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))"
        : "";
  }

  private static Gear findOwnedGear(Connection connection, long owner, long instance)
      throws SQLException {
    try (var statement =
        connection.prepareStatement(GEAR + expireFilter(connection) + " AND v.id=?")) {
      statement.setLong(1, owner);
      statement.setLong(2, instance);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          return null;
        }
        var currentGear = gear(rows);
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous equipment");
        }
        return currentGear;
      }
    }
  }

  private static Gear one(Connection connection, long owner, long instance) throws SQLException {
    var currentGear = findOwnedGear(connection, owner, instance);
    if (currentGear == null) {
      throw new IllegalArgumentException("Not owned equipment");
    }
    return currentGear;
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
          ensureNotInActiveEscrow(connection, owner, List.of(instance));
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
          ensureNotInActiveEscrow(
              connection, owner, selected == null ? List.of() : List.of(selected));
          var items = repairItems(connection, owner, selected, includeBag);
          if (selected == null && !items.isEmpty()) {
            var targetIds = new ArrayList<Long>(items.size());
            for (var item : items) {
              targetIds.add(item.id);
            }
            ensureNotInActiveEscrow(connection, owner, targetIds);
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

          recordOrdinaryRepair(connection, owner, fee, wallet);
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
    try (var statement = connection.prepareStatement(GEAR + expireFilter(connection) + filter)) {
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
      Connection connection, long owner, int fee, long wallet) throws SQLException {
    if (fee > 0 && UnifiedGameLedgerRepository.enabled()) {
      var journal = new UnifiedGameLedgerRepository(connection, 0xD1E1, null);
      journal.consume(owner, "repair", "GOLD", 0, fee, wallet);
    }
  }

  private record CatalystRef(Long id, Integer slot, String itemId) {}

  public Identification identify(long owner, long instance, Long catalyst, long seed)
      throws Exception {
    var ref = catalyst == null ? null : new CatalystRef(catalyst, null, null);
    return identify(owner, instance, null, null, ref, seed, false);
  }

  public Identification identify(long owner, long instance, String catalystItemId, long seed)
      throws Exception {
    if (catalystItemId == null || catalystItemId.isBlank()) {
      throw new IllegalArgumentException("Missing reforge catalyst itemId");
    }
    return identify(owner, instance, null, null, new CatalystRef(null, null, catalystItemId), seed, false);
  }

  public Identification reassignNative(long owner, long instance, long catalyst, long seed)
      throws Exception {
    return identify(owner, instance, null, null, new CatalystRef(catalyst, null, null), seed, true);
  }

  public Identification identifyBag(long owner, int tab, int slot, long seed) throws Exception {
    if (tab < 0 || slot < 0) {
      throw new IllegalArgumentException("Invalid bag location");
    }
    return identify(owner, 0L, tab, slot, null, seed, false);
  }

  public Identification reidentifyBag(
      long owner, int tab, int slot, String catalystItemId, long seed) throws Exception {
    if (tab < 0 || slot < 0 || catalystItemId == null || catalystItemId.isBlank()) {
      throw new IllegalArgumentException("Invalid reidentify bag request");
    }
    return identify(owner, 0L, tab, slot, new CatalystRef(null, null, catalystItemId), seed, false);
  }

  public PendingReidentify reidentifyWithModifiers(
      long owner, int tab, int slot, String catalystItemId, ReidentifyModifiers modifiers, long seed)
      throws Exception {
    return reidentifyWithModifiers(owner, tab, slot, catalystItemId, modifiers, seed, 0xDAFF);
  }

  public PendingReidentify reidentifyWithModifiers(
      long owner, int tab, int slot, String catalystItemId,
      ReidentifyModifiers modifiers, long seed, int opcode)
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
                connection, owner, tab, slot, catalystItemId, protectorId, evaluationId,
                mods.changeOptions(), seed, opcode));
  }

  private PendingReidentify stageReidentifyTx(
      Connection connection, long owner, int tab, int slot, String catalystItemId,
      String protectorId, String evaluationId, Map<Integer, String> changeOptions,
      long seed, int opcode)
      throws SQLException {
    ensureNotInActiveEscrow(connection, owner, List.of());
    long targetId = equipmentInstance(connection, owner, 0L, tab, slot);
    ensureNotInActiveEscrow(connection, owner, List.of(targetId));
    Gear gear = one(connection, owner, targetId);
    if (gear.worn != null) {
      throw new IllegalArgumentException("Equipped gear cannot be reforged");
    }
    var details = EquipmentIdentificationValues.read(connection, owner, gear.id);
    checkIdentifyState(details, true);
    ensureSingleActivePending(connection, owner, gear.id);
    var existing = EquipmentIdentificationValues.readIdentifiedOptions(connection, gear.id);
    var consumed = new ArrayList<RewardInventory.Removed>();
    var lockedIndices = new ArrayList<Integer>();
    boolean journal = UnifiedGameLedgerRepository.enabled();
    try {
      var bundle = EquipmentIdentificationValues.consumeReidentifyBundle(
          connection, owner, gear, details, catalystItemId, protectorId, evaluationId,
          existing, changeOptions, journal, opcode, lockedIndices, consumed);
      var rolledUnlocked = options.rollWithLocks(
          gear.part, gear.grade, gear.level, details.equipCategory(), details.specificTableId(),
          bundle.goodPool(), seed, bundle.locked().keySet());
      var candidate = new LinkedHashMap<String, Double>(bundle.locked());
      candidate.putAll(EquipmentIdentificationValues.resolveValues(connection, gear, rolledUnlocked, details.stats()));
      long wallet = EconomyTransaction.gold(connection, owner, 0L);
      boolean hasProtector = !protectorId.isBlank();
      if (hasProtector) {
        EquipmentIdentificationValues.savePending(
            connection, owner,
            new EquipmentIdentificationValues.PendingRecord(
                gear.id,
                candidate,
                existing,
                lockedIndices,
                protectorId,
                evaluationId,
                catalystItemId,
                System.currentTimeMillis()));
      } else {
        EquipmentIdentificationValues.writeResolved(connection, gear.id, candidate);
        persistIdentifyFlag(connection, owner, gear.id);
        EquipmentIdentificationValues.deletePending(connection, owner, gear.id);
      }
      return new PendingReidentify(
          wallet, gear.id, gear.worn, Collections.unmodifiableMap(candidate),
          List.copyOf(lockedIndices), List.copyOf(consumed), hasProtector);
    } catch (P12WaveStateDao.BusinessRejectionException rejected) {
      throw new IllegalArgumentException(rejected.getMessage(), rejected);
    }
  }

  private static void ensureSingleActivePending(Connection connection, long owner, long targetGearId)
      throws SQLException {
    for (long pendingId : EquipmentIdentificationValues.listPendingInstanceIds(connection, owner)) {
      if (pendingId == targetGearId) {
        continue;
      }
      if (findOwnedGear(connection, owner, pendingId) == null) {
        EquipmentIdentificationValues.deletePending(connection, owner, pendingId);
        continue;
      }
      throw new IllegalArgumentException(
          "Another equipment has a pending reidentify; please confirm or cancel it first");
    }
  }

  public PendingConfirm confirmPendingReidentify(long owner, Long instanceId, boolean confirm)
      throws Exception {
    return EconomyTransaction.write(
        db, connection -> confirmPendingReidentifyTx(connection, owner, instanceId, confirm));
  }

  private PendingConfirm confirmPendingReidentifyTx(
      Connection connection, long owner, Long instanceId, boolean confirm) throws SQLException {
    ensureNotInActiveEscrow(
        connection, owner, instanceId == null ? List.of() : List.of(instanceId));
    var pending = EquipmentIdentificationValues.loadPending(connection, owner, instanceId);
    if (pending == null) {
      return null;
    }
    if (instanceId == null || !instanceId.equals(pending.instanceId())) {
      ensureNotInActiveEscrow(connection, owner, List.of(pending.instanceId()));
    }
    Gear gear = findOwnedGear(connection, owner, pending.instanceId());
    if (gear == null) {
      deletePendingStrictly(connection, owner, pending.instanceId());
      return new PendingConfirm(
          pending.instanceId(), null, false, PendingConfirmStatus.STALE_CLEARED, Map.of());
    }
    if (confirm && hasBaselineDrifted(connection, gear.id, pending.baselineOptions())) {
      deletePendingStrictly(connection, owner, gear.id);
      return new PendingConfirm(
          gear.id, gear.worn, false, PendingConfirmStatus.STALE_CLEARED, Map.of());
    }
    if (confirm) {
      EquipmentIdentificationValues.writeResolved(connection, gear.id, pending.candidateOptions());
      persistIdentifyFlag(connection, owner, gear.id);
    }
    deletePendingStrictly(connection, owner, gear.id);
    if (confirm) {
      return new PendingConfirm(
          gear.id,
          gear.worn,
          true,
          PendingConfirmStatus.APPLIED,
          Collections.unmodifiableMap(pending.candidateOptions()));
    }
    return new PendingConfirm(
        gear.id, gear.worn, false, PendingConfirmStatus.CANCELLED, Map.of());
  }

  private static boolean hasBaselineDrifted(
      Connection connection, long gearId, Map<String, Double> baselineOptions) throws SQLException {
    if (baselineOptions == null || baselineOptions.isEmpty()) {
      return false;
    }
    var currentOptions = EquipmentIdentificationValues.readIdentifiedOptions(connection, gearId);
    return !currentOptions.equals(baselineOptions);
  }

  private static void deletePendingStrictly(Connection connection, long owner, long instanceId)
      throws SQLException {
    if (EquipmentIdentificationValues.deletePending(connection, owner, instanceId) != 1) {
      throw new SQLException("Pending reidentify record not removed");
    }
  }

  public void clearPendingIfExists(long owner, long instanceId) throws Exception {
    clearPendingIfExists(db, owner, List.of(instanceId));
  }

  static void clearPendingIfExists(Database db, long owner, Collection<Long> instanceIds)
      throws Exception {
    if (instanceIds == null || instanceIds.isEmpty()) {
      return;
    }
    EconomyTransaction.write(
        db,
        connection -> {
          for (long instanceId : instanceIds) {
            EquipmentIdentificationValues.deletePending(connection, owner, instanceId);
          }
          return null;
        });
  }

  public Identification reidentifyBag(
      long owner, int targetTab, int targetSlot, Integer catalystSlot,
      String catalystItemId, long seed) throws Exception {
    return reforgeBag(owner, targetTab, targetSlot, catalystSlot, catalystItemId, seed, false);
  }

  public Identification reassignNativeBag(
      long owner, int targetTab, int targetSlot, Integer catalystSlot,
      String catalystItemId, long seed) throws Exception {
    return reforgeBag(owner, targetTab, targetSlot, catalystSlot, catalystItemId, seed, true);
  }

  private Identification reforgeBag(
      long owner, int targetTab, int targetSlot, Integer catalystSlot,
      String catalystItemId, long seed, boolean reassign) throws Exception {
    if (targetTab < 0 || targetSlot < 0) {
      throw new IllegalArgumentException("Invalid bag location");
    }
    if (catalystSlot != null && catalystSlot < 0) {
      throw new IllegalArgumentException("Invalid catalyst bag location");
    }
    boolean hasItemId = catalystItemId != null && !catalystItemId.isBlank();
    if (catalystSlot == null && !hasItemId) {
      throw new IllegalArgumentException("Missing eligible reforge catalyst");
    }
    var ref = new CatalystRef(null, catalystSlot, hasItemId ? catalystItemId : null);
    return identify(owner, 0L, targetTab, targetSlot, ref, seed, reassign);
  }

  private Identification identify(
      long owner, long instance, Integer tab, Integer slot,
      CatalystRef catalyst, long seed, boolean reassign) throws Exception {
    return EconomyTransaction.write(
        db,
        connection -> {
          ensureNotInActiveEscrow(
              connection, owner, instance > 0L ? List.of(instance) : List.of());
          long target = equipmentInstance(connection, owner, instance, tab, slot);
          if (tab != null) {
            ensureNotInActiveEscrow(connection, owner, List.of(target));
          }
          Gear currentGear = one(connection, owner, target);
          boolean reforge = catalyst != null;
          if (reforge && currentGear.worn != null) {
            throw new IllegalArgumentException("Equipped gear cannot be reforged");
          }
          var details = EquipmentIdentificationValues.read(connection, owner, currentGear.id);
          checkIdentifyState(details, reforge);
          var selected = reforge
              ? EquipmentIdentificationValues.findCatalyst(
                  connection, owner, currentGear, details,
                  catalyst.id(), catalyst.slot(), catalyst.itemId())
              : null;
          var rolled = options.roll(
              currentGear.part, currentGear.grade, currentGear.level,
              details.equipCategory(), details.specificTableId(),
              selected != null && selected.goodPool(), seed);
          var consumed = new ArrayList<RewardInventory.Removed>();
          int fee = selected != null
              ? consumeReforgeCatalyst(connection, owner, selected.before(), reassign, consumed)
              : chargeIdentifyMaterials(connection, owner, currentGear, consumed);
          long wallet = EconomyTransaction.gold(connection, owner, -(long) fee);
          EquipmentIdentificationValues.replace(connection, currentGear, rolled, details.stats());
          persistIdentifyFlag(connection, owner, currentGear.id);
          EquipmentIdentificationValues.deletePending(connection, owner, currentGear.id);
          if (!reforge) {
            recordIdentifyGold(connection, owner, fee, wallet);
          }
          return new Identification(
              wallet, currentGear.id, currentGear.worn, toRollMap(rolled), List.copyOf(consumed));
        });
  }

  private int consumeReforgeCatalyst(
      Connection connection, long owner, org.jfzr.feature.FeatureDb.InvRow before,
      boolean reassign, List<RewardInventory.Removed> consumed) throws SQLException {
    boolean journal = UnifiedGameLedgerRepository.enabled();
    int opcode = reassign ? 0xCA0C : 0xDAFF;
    try {
      consumed.add(
          EquipmentIdentificationValues.decrementRow(connection, owner, before, journal, opcode));
    } catch (P12WaveStateDao.BusinessRejectionException rejected) {
      throw new IllegalArgumentException(rejected.getMessage(), rejected);
    }
    return 0;
  }

  private static void persistIdentifyFlag(Connection connection, long owner, long gearId)
      throws SQLException {
    if (EconomyTransaction.change(
            connection,
            "UPDATE character_inventory SET option_choice=? WHERE id=? AND character_id=?",
            SOURCE, gearId, owner) != 1) {
      throw new SQLException("Identification state not persisted");
    }
  }

  private static Map<String, Double> toRollMap(List<NativeEquipmentOptions.RolledOption> rolled) {
    var out = new LinkedHashMap<String, Double>(rolled.size());
    for (var option : rolled) {
      out.put(option.id(), option.value());
    }
    return Collections.unmodifiableMap(out);
  }

  private void recordIdentifyGold(Connection connection, long owner, int fee, long wallet)
      throws SQLException {
    if (fee > 0 && UnifiedGameLedgerRepository.enabled()) {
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

  private static void checkIdentifyState(EquipmentIdentificationValues.Base details, boolean reforge) {
    String known = details.known();
    boolean marked = SOURCE.equals(known) || "true".equalsIgnoreCase(details.flag());
    if ((known != null && !known.isBlank() && !SOURCE.equals(known)) || marked != reforge) {
      throw new IllegalArgumentException("Wrong identify state");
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

  static void ensureNotInActiveEscrow(
      Connection conn, long owner, Collection<Long> targetInstanceIds) throws SQLException {
    checkActiveP12TradeEscrow(conn, owner);
    checkActiveTradeSession(conn, owner);
    checkHeldTradeEscrowItems(conn, owner, targetInstanceIds);
    checkMarketEscrowedEnchants(conn, targetInstanceIds);
  }

  private static void checkActiveP12TradeEscrow(Connection conn, long owner) throws SQLException {
    if (!TradeModels.tableExists(conn, "p12_trade_escrow")) {
      return;
    }
    String sql =
        "SELECT 1 FROM p12_trade_escrow"
            + " WHERE (initiator_id=? OR partner_id=?)"
            + " AND state IN ('OPEN','LOCKED','ESCROW') LIMIT 1";
    if (existsTwoLongs(conn, sql, owner, owner)) {
      throw new IllegalArgumentException("Active p12 trade escrow blocks repair/option operation");
    }
  }

  private static void checkActiveTradeSession(Connection conn, long owner) throws SQLException {
    if (!TradeModels.tableExists(conn, "trade_sessions")) {
      return;
    }
    String sql =
        "SELECT 1 FROM trade_sessions"
            + " WHERE (initiator_id=? OR partner_id=?)"
            + " AND status IN ('OPEN','FIRST_CONFIRMED') LIMIT 1";
    if (existsTwoLongs(conn, sql, owner, owner)) {
      throw new IllegalArgumentException("Active trade session blocks repair/option operation");
    }
  }

  private static void checkHeldTradeEscrowItems(
      Connection conn, long owner, Collection<Long> targetInstanceIds) throws SQLException {
    if (!TradeModels.tableExists(conn, "trade_escrow_items")) {
      return;
    }
    String ownerSql =
        "SELECT 1 FROM trade_escrow_items WHERE owner_id=? AND state='HELD' LIMIT 1";
    if (existsOneLong(conn, ownerSql, owner)) {
      throw new IllegalArgumentException("Held trade escrow item blocks repair/option operation");
    }
    if (targetInstanceIds == null || targetInstanceIds.isEmpty()) {
      return;
    }
    boolean hasSerial = TradeModels.columnExists(conn, "character_inventory", "item_serial");
    boolean hasSerialHi =
        hasSerial && TradeModels.columnExists(conn, "character_inventory", "item_serial_hi");
    String itemSql =
        "SELECT 1 FROM trade_escrow_items"
            + " WHERE state='HELD' AND (item_uid=? OR origin_uid=?) LIMIT 1";
    for (Long instanceId : targetInstanceIds) {
      if (instanceId == null || instanceId <= 0L) {
        continue;
      }
      long canonicalUid = resolveCanonicalUid(conn, instanceId, hasSerial, hasSerialHi);
      if (existsTwoLongs(conn, itemSql, instanceId, instanceId)
          || (canonicalUid != instanceId && existsTwoLongs(conn, itemSql, canonicalUid, canonicalUid))) {
        throw new IllegalArgumentException("Target item is held in trade escrow: " + instanceId);
      }
    }
  }

  private static long resolveCanonicalUid(
      Connection conn, long instanceId, boolean hasSerial, boolean hasSerialHi)
      throws SQLException {
    if (!hasSerial) {
      return instanceId;
    }
    String sql = hasSerialHi
        ? "SELECT item_serial, item_serial_hi FROM character_inventory WHERE id=? LIMIT 1"
        : "SELECT item_serial, 0 FROM character_inventory WHERE id=? LIMIT 1";
    try (var stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, instanceId);
      try (var rows = stmt.executeQuery()) {
        if (!rows.next()) {
          return instanceId;
        }
        return TradeModels.canonicalUid(instanceId, rows.getLong(1), rows.getLong(2));
      }
    }
  }

  private static void checkMarketEscrowedEnchants(
      Connection conn, Collection<Long> targetInstanceIds) throws SQLException {
    if (targetInstanceIds == null
        || targetInstanceIds.isEmpty()
        || !TradeModels.tableExists(conn, "character_item_enchants")
        || !TradeModels.columnExists(conn, "character_item_enchants", "market_product_id")) {
      return;
    }
    String sql =
        "SELECT 1 FROM character_item_enchants"
            + " WHERE inventory_id=? AND market_product_id!=0 LIMIT 1";
    for (Long instanceId : targetInstanceIds) {
      if (instanceId != null && instanceId > 0L && existsOneLong(conn, sql, instanceId)) {
        throw new IllegalArgumentException(
            "Market-escrowed item blocks repair/option operation: " + instanceId);
      }
    }
  }

  private static boolean existsOneLong(Connection conn, String sql, long arg) throws SQLException {
    try (var stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, arg);
      try (var rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static boolean existsTwoLongs(Connection conn, String sql, long arg1, long arg2)
      throws SQLException {
    try (var stmt = conn.prepareStatement(sql)) {
      stmt.setLong(1, arg1);
      stmt.setLong(2, arg2);
      try (var rows = stmt.executeQuery()) {
        return rows.next();
      }
    }
  }

}
