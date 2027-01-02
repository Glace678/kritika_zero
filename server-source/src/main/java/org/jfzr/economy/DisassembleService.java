/* 【模块职责】对经授权角色执行整批装备分解，按服务端配方发放材料并登记真实 UID 的双录账。
 * 【上游入口与下游输出】0x6F6B 经 DisassembleSync 到 execute，只有事务提交后才允许发布库存和钱包。
 * 【线程模型与不变量】写锁内核查未穿戴、唯一槽和完整配方，任一奖励失败将同时撤销装备删除、手续费和账本。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留原生分解上限和公式，扩展奖励前运行 ZenithLedgerProperties。
 */

package org.jfzr.economy;

import java.sql.*;
import java.util.*;
import java.util.random.RandomGenerator;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.feature.FeatureDb;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.zenith.DisassemblyJournal;
import org.jfzr.economy.zenith.UnifiedGameLedgerRepository;

/**
 * Executes an all-or-nothing command for the authenticated role. ID and recipe never come from a
 * client.
 */
public final class DisassembleService {
  public record Slot(int tab, int index) {}

  public record Result(
      long wallet, int fee, List<Slot> removed, List<FeatureDb.InventoryChange> grants) {}

  private static final Pattern RANGE = Pattern.compile("\\(\\s*(\\d+)\\s*,\\s*(\\d+)\\s*\\)");

  private record Input(long id, String definition, String key, int fee, Slot slot, long recipe) {}

  private final Database db;
  private final SalvageFormulas formulas;
  private final RandomGenerator rng;

  public DisassembleService(Database db, SalvageFormulas formulas, RandomGenerator rng) {
    this.db = db;
    this.formulas = formulas;
    this.rng = rng;
  }

  public Result execute(long owner, List<Slot> selection) throws Exception {
    return execute(owner, selection, false);
  }

  Result executePet(long owner, List<Slot> selection) throws Exception {
    if (!db.solo().enabled() || !Boolean.getBoolean("jfzr.p14.nativePetDisassembly")) {
      throw new IllegalArgumentException("Native pet disassembly is disabled");
    }
    return execute(owner, selection, true);
  }

  private Result execute(long owner, List<Slot> selection, boolean pet) throws Exception {
    if (owner <= 0 || selection == null || selection.isEmpty() || selection.size() > 32) {
      throw new IllegalArgumentException("Invalid salvage selection");
    }

    List<Slot> slots = List.copyOf(selection);
    if (new HashSet<>(slots).size() != slots.size()) {
      throw new IllegalArgumentException("Duplicate salvage slot");
    }

    try {
      return EconomyTransaction.write(db, connection -> disassembleLocked(connection, owner, slots, pet));
    } catch (BusinessRejectionException rejected) {
      throw new IllegalArgumentException("Unconfirmed salvage item identity", rejected);
    }
  }

  private Result disassembleLocked(Connection connection, long owner, List<Slot> slots, boolean pet)
      throws Exception {
    List<Input> inputs = new ArrayList<>();
    Map<String, Integer> rewards = new LinkedHashMap<>();
    int fee = 0;
    boolean vault = !pet && SalvageRecoveryVault.enabled(db);
    Map<Long, Map<String, Integer>> itemOutputs = new LinkedHashMap<>();
    List<Input> recoverableInputs = new ArrayList<>();
    for (Slot slot : slots) {
      if (slot.tab() < 0 || slot.index() < 0) {
        throw new IllegalArgumentException("Invalid bag slot");
      }

      var input = read(connection, owner, slot, pet);
      fee = Math.addExact(fee, input.fee);
      inputs.add(input);
      if (vault) {
        var planned = new LinkedHashMap<String, Integer>();
        accumulateOutputs(connection, input, planned);
        planned.forEach((key, qty) -> rewards.merge(key, qty, Math::addExact));
        if (SalvageRecoveryVault.isRecoverable(connection, owner, input.id(), planned)) {
          itemOutputs.put(input.id(), planned);
          recoverableInputs.add(input);
        }
      } else {
        accumulateOutputs(connection, input, rewards);
      }
    }
    if (pet) {
      checkPetRewards(connection, rewards, slots.size());
    }
    if (!pet && db.solo().enabled()) {
      rewards.merge("Event_Bind_EnhanceStone", slots.size(), Math::addExact);
    }

    DisassemblyJournal journal = null;
    if (UnifiedGameLedgerRepository.enabled()) {
      journal = new DisassemblyJournal(connection, owner);
      for (var input : inputs) {
        journal.capture(input.id(), input.definition());
      }
      journal.beforeRewards(rewards);
    }
    List<SalvageRecoveryVault.Staged> stagedRecovery = List.of();
    if (vault && !recoverableInputs.isEmpty()) {
      int availableSlots =
          SalvageRecoveryVault.prepareForSalvage(connection, owner, recoverableInputs.size());
      if (availableSlots > 0) {
        int start = Math.max(0, recoverableInputs.size() - availableSlots);
        stagedRecovery = stageRecoverableEquipment(
            connection, owner, recoverableInputs.subList(start, recoverableInputs.size()), itemOutputs);
      }
    }
    long wallet = EconomyTransaction.gold(connection, owner, -(long) fee);
    // 保持先发材料后删装备的既有事务顺序；低位序列唯一性现由持久化单调序列器 item_serial_seq 保证。
    List<FeatureDb.InventoryChange> grants = new ArrayList<>();
    for (var entry : rewards.entrySet()) {
      grants.addAll(RewardInventory.give(connection, owner, entry.getKey(), entry.getValue()));
    }
    consumeEquipment(connection, owner, inputs);
    if (journal != null) {
      journal.settle(fee, wallet, rewards, grants);
    }
    for (var staged : stagedRecovery) {
      SalvageRecoveryVault.commitStaged(connection, staged);
    }
    return new Result(wallet, fee, slots, List.copyOf(grants));
  }

  private static void checkPetRewards(Connection db, Map<String, Integer> rewards, int pets)
      throws SQLException {
    String item = "Token_PetCoin_01_ACBind";
    if (!rewards.equals(Map.of(item, Math.multiplyExact(2, pets)))) {
      throw new IllegalArgumentException("Unverified original pet reward");
    }
    try (var query = db.prepareStatement("""
        SELECT count(*) FROM ItemInfo i JOIN inventory_tab_map m ON m.code=i.InventoryTab
        WHERE i.Id=? AND i.src_file='Item/CN_Material.xml'
          AND (SELECT count(*) FROM ItemInfo j WHERE j.Id=i.Id)=1
          AND (SELECT count(*) FROM inventory_tab_map n WHERE n.code=m.code)=1
          AND m.code='PET_MATERIAL_TAB' AND m.scope='PET' AND m.tab_value=8
        """)) {
      query.setString(1, item);
      try (var rows = query.executeQuery()) {
        if (!rows.next() || rows.getInt(1) != 1) {
          throw new IllegalArgumentException("No canonical pet material bag");
        }
      }
    }
  }

  private static List<SalvageRecoveryVault.Staged> stageRecoverableEquipment(
      Connection connection, long owner, List<Input> inputs, Map<Long, Map<String, Integer>> itemOutputs)
      throws SQLException {
    var staged = new ArrayList<SalvageRecoveryVault.Staged>(inputs.size());
    for (var input : inputs) {
      Map<String, Integer> output = itemOutputs.get(input.id());
      // 启用保险箱要求单机模式；逐物冻结额外材料的实际归还数量。
      output.merge("Event_Bind_EnhanceStone", 1, Math::addExact);
      staged.add(SalvageRecoveryVault.stage(connection, owner, input.id(), input.fee(), output));
    }
    return staged;
  }

  private static void consumeEquipment(Connection connection, long owner, List<Input> inputs) throws SQLException {
    for (Input currentInput : inputs) {
      if (EconomyTransaction.change(
              connection,
              "DELETE FROM character_inventory WHERE id=? AND character_id=? AND equipped=0 AND stack_count=1 AND NOT EXISTS(SELECT 1 FROM character_equipment e WHERE e.instance_id=character_inventory.id)",
              currentInput.id,
              owner)
          != 1) {
        throw new IllegalArgumentException("Item no longer in bag");
      }

      EconomyTransaction.change(
          connection, "DELETE FROM equipment_instance_status WHERE instance_id=?", currentInput.id);
      EconomyTransaction.change(
          connection,
          "DELETE FROM solo_enhance_blessing WHERE instance_id=? AND character_id=?",
          currentInput.id,
          owner);
      cleanupExtendedAttributes(connection, owner, currentInput.id);
    }
  }

  static void cleanupExtendedAttributes(Connection connection, long owner, long instanceId)
      throws SQLException {
    if (TradeModels.tableExists(connection, "character_item_enchants")) {
      EconomyTransaction.change(
          connection, "DELETE FROM character_item_enchants WHERE inventory_id=?", instanceId);
    }
    deleteOwnedIfPresent(connection, "p12_item_jewel_sockets", "item_row_id", owner, instanceId);
    deleteOwnedIfPresent(connection, "p12_item_star_engrave", "item_row_id", owner, instanceId);
    deleteOwnedIfPresent(
        connection, "p12_item_star_engrave_pieces", "item_row_id", owner, instanceId);
    deleteOwnedIfPresent(connection, "p12_base_status_state", "instance_id", owner, instanceId);
    deleteOwnedIfPresent(connection, "p12_dice_reforge_state", "instance_id", owner, instanceId);
    deleteOwnedIfPresent(connection, "pending_reidentify_options", "instance_id", owner, instanceId);
  }

  private static void deleteOwnedIfPresent(
      Connection connection, String table, String idColumn, long owner, long instanceId)
      throws SQLException {
    if (TradeModels.tableExists(connection, table)) {
      EconomyTransaction.change(
          connection,
          "DELETE FROM " + table + " WHERE character_id=? AND " + idColumn + "=?",
          owner,
          instanceId);
    }
  }

  private long selectRecipe(Connection connection, String key) throws SQLException {
    try (var read = connection.prepareStatement("SELECT row_id FROM ItemDisassemblyInfo WHERE Id=?")) {
      read.setString(1, key);
      try (var rows = read.executeQuery()) {
        long first = requireRecipeRow(rows);
        if (!rows.next()) {
          return first;
        }
      }
    }
    try (var read = connection.prepareStatement(
        "SELECT row_id FROM ItemDisassemblyInfo WHERE Id=? AND src_file=?")) {
      read.setString(1, key);
      read.setString(2, formulas.disassemblySource());
      try (var rows = read.executeQuery()) {
        long selected = requireRecipeRow(rows);
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous recipe in the declared disassembly source");
        }
        return selected;
      }
    }
  }

  private static long requireRecipeRow(ResultSet rows) throws SQLException {
    if (!rows.next()) {
      throw new IllegalArgumentException("Unmapped salvage recipe");
    }
    return rows.getLong(1);
  }

  private void accumulateOutputs(Connection connection, Input input, Map<String, Integer> rewards)
      throws SQLException {
    long recipe = input.recipe > 0 ? input.recipe : selectRecipe(connection, input.key);
    try (var findItemDisassemblyInfo =
        connection.prepareStatement(
            """
            SELECT ItemId,QuantityRange FROM DisassemblyOutput
            WHERE CAST(_parent_row_id AS INTEGER)=? AND _parent_table='ItemDisassemblyInfo'
            ORDER BY CAST(_ordinal AS INTEGER),row_id""")) {
      findItemDisassemblyInfo.setLong(1, recipe);
      try (var rows = findItemDisassemblyInfo.executeQuery()) {
        int n = 0;
        while (rows.next()) {
          var range = RANGE.matcher(rows.getString(2));
          if (!range.matches()) {
            throw new IllegalArgumentException("Unrecognized salvage quantity");
          }

          int lo = Integer.parseInt(range.group(1)), hi = Integer.parseInt(range.group(2));
          if (lo < 0 || hi < lo || hi > 10000) {
            throw new IllegalArgumentException("Invalid salvage range");
          }

          int qty = lo == hi ? lo : rng.nextInt(lo, hi + 1);
          if (qty > 0) {
            rewards.merge(rows.getString(1), qty, Math::addExact);
          }
          n++;
        }
        if (n == 0) {
          throw new IllegalArgumentException("Unmapped salvage recipe");
        }
      }
    }
  }

  private Input read(Connection connection, long owner, Slot slot, boolean pet) throws SQLException {
    if (pet) {
      return readPet(connection, owner, slot);
    }
    StringBuilder sql = new StringBuilder(
        """
        SELECT v.id,v.item_id,i.ItemLevel,i.Grade,i.InventoryTab,i.EquipInfo_EquipPart,i.Disassemblable
        FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
        JOIN inventory_tab_map m ON m.code=i.InventoryTab AND m.tab_value=v.tab AND m.code='EQUIPMENT_TAB' AND m.scope='ROLE'
        WHERE v.character_id=? AND v.equipped=0 AND v.stack_count=1 AND v.tab=? AND v.slot_index=?""");
    if (TradeModels.columnExists(connection, "character_inventory", "expire_time")) {
      sql.append(" AND (COALESCE(v.expire_time,'')='' OR julianday(v.expire_time)>julianday('now'))");
    }
    if (TradeModels.tableExists(connection, "character_equipment")) {
      sql.append(" AND NOT EXISTS(SELECT 1 FROM character_equipment e WHERE e.instance_id=v.id)");
    }
    if (TradeModels.tableExists(connection, "p3_worn")) {
      sql.append(" AND NOT EXISTS(SELECT 1 FROM p3_worn w WHERE w.instance=v.id)");
    }
    try (var statement = connection.prepareStatement(sql.toString())) {
      statement.setLong(1, owner);
      statement.setInt(2, slot.tab);
      statement.setInt(3, slot.index);
      try (var rows = statement.executeQuery()) {
        if (!rows.next()
            || !"true".equalsIgnoreCase(rows.getString(7))
            || !"EQUIPMENT_TAB".equals(rows.getString(5))
            || rows.getString(6) == null
            || rows.getString(6).isBlank()) {
          throw new IllegalArgumentException("Not an eligible bag equipment");
        }

        var quote =
            formulas.quote(
                rows.getString(2),
                rows.getInt(3),
                rows.getString(4),
                rows.getString(5),
                rows.getString(6),
                rng);
        var in = new Input(rows.getLong(1), rows.getString(2), quote.outputKey(), quote.fee(), slot, 0);
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous occupied slot");
        }
        return in;
      }
    }
  }

  private Input readPet(Connection db, long owner, Slot slot) throws SQLException {
    StringBuilder sql = new StringBuilder("""
        SELECT v.id,v.item_id,i.ItemLevel,i.Grade
        FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
        JOIN inventory_tab_map m ON m.tab_value=v.tab AND m.code='PET_TAB' AND m.scope='PET'
        WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.tab=6
          AND v.equipped=0 AND v.stack_count=1
          AND ((coalesce(v.item_serial_hi,0)<<32)|(v.item_serial&4294967295))<>0
          AND i.Id='CN_PET_Nor_WarriorBaby_01_Bind' AND i.src_file='Item/CN_Pet.xml'
          AND i.InventoryTab='PET_TAB' AND i.EquipInfo_EquipPart='PET'
          AND lower(i.Disassemblable)='true'
          AND NOT EXISTS(SELECT 1 FROM character_equipment e WHERE e.instance_id=v.id)
          AND NOT EXISTS(SELECT 1 FROM p3_worn w WHERE w.instance=v.id)""");
    if (hasExpireTime(db)) {
      sql.append(" AND coalesce(v.expire_time,'')=''");
    }
    try (var query = db.prepareStatement(sql.toString())) {
      query.setLong(1, owner);
      query.setInt(2, slot.tab());
      query.setInt(3, slot.index());
      try (var rows = query.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("Not an eligible unequipped native pet");
        }
        String item = rows.getString(2);
        var quote = formulas.quote(item, rows.getInt(3), rows.getString(4), "PET_TAB", "PET", rng);
        long id = rows.getLong(1);
        if (rows.next() || !"PetCoin_Base".equals(quote.outputKey())) {
          throw new IllegalArgumentException("Unverified pet recipe");
        }
        long recipe = selectPetRecipe(db, quote.outputKey());
        return new Input(id, item, quote.outputKey(), quote.fee(), slot, recipe);
      }
    }
  }

  private static boolean hasExpireTime(Connection db) throws SQLException {
    try (var statement = db.createStatement();
        var rows = statement.executeQuery("PRAGMA table_info(character_inventory)")) {
      while (rows.next()) {
        if ("expire_time".equalsIgnoreCase(rows.getString("name"))) {
          return true;
        }
      }
    }
    return false;
  }

  private long selectPetRecipe(Connection db, String key) throws SQLException {
    try (var query = db.prepareStatement("SELECT row_id FROM ItemDisassemblyInfo WHERE Id=? AND src_file=?")) {
      query.setString(1, key);
      query.setString(2, formulas.disassemblySource());
      try (var found = query.executeQuery()) {
        long row = requireRecipeRow(found);
        if (found.next()) {
          throw new IllegalArgumentException("Ambiguous original pet recipe");
        }
        return row;
      }
    }
  }

}
