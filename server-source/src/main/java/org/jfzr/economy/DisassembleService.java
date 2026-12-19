/*
 * 【模块职责】对经授权角色执行整批装备分解，按服务端配方发放材料并登记真实 UID 的双录账。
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

  private record Input(long id, String definition, String key, int fee, Slot slot) {}

  private final Database db;
  private final SalvageFormulas formulas;
  private final RandomGenerator rng;

  public DisassembleService(Database db, SalvageFormulas formulas, RandomGenerator rng) {
    this.db = db;
    this.formulas = formulas;
    this.rng = rng;
  }

  public Result execute(long owner, List<Slot> selection) throws Exception {
    if (owner <= 0 || selection == null || selection.isEmpty() || selection.size() > 32) {
      throw new IllegalArgumentException("Invalid salvage selection");
    }

    List<Slot> slots = List.copyOf(selection);
    if (new HashSet<>(slots).size() != slots.size()) {
      throw new IllegalArgumentException("Duplicate salvage slot");
    }

    try {
      return EconomyTransaction.write(db, connection -> disassembleLocked(connection, owner, slots));
    } catch (BusinessRejectionException rejected) {
      throw new IllegalArgumentException("Unconfirmed salvage item identity", rejected);
    }
  }

  private Result disassembleLocked(Connection connection, long owner, List<Slot> slots)
      throws Exception {
    List<Input> inputs = new ArrayList<>();
    Map<String, Integer> rewards = new LinkedHashMap<>();
    int fee = 0;
    boolean vault = SalvageRecoveryVault.enabled(db);
    if (vault) {
      SalvageRecoveryVault.prepare(connection, owner, slots.size());
    }
    Map<Long, Map<String, Integer>> itemOutputs = new LinkedHashMap<>();
    for (Slot slot : slots) {
      if (slot.tab() < 0 || slot.index() < 0) {
        throw new IllegalArgumentException("Invalid bag slot");
      }

      var input = read(connection, owner, slot);
      fee = Math.addExact(fee, input.fee);
      inputs.add(input);
      if (vault) {
        var planned = new LinkedHashMap<String, Integer>();
        accumulateOutputs(connection, input, planned);
        itemOutputs.put(input.id(), planned);
        planned.forEach((key, qty) -> rewards.merge(key, qty, Math::addExact));
      } else {
        accumulateOutputs(connection, input, rewards);
      }
    }
    if (db.solo().enabled()) {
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
    if (vault) {
      retainRecoverableEquipment(connection, owner, inputs, itemOutputs);
    }
    long wallet = EconomyTransaction.gold(connection, owner, -(long) fee);
    // 先分配材料，防止旧版分配器把刚销毁的最大序列号重新分配给新材料。
    List<FeatureDb.InventoryChange> grants = new ArrayList<>();
    for (var entry : rewards.entrySet()) {
      grants.addAll(RewardInventory.give(connection, owner, entry.getKey(), entry.getValue()));
    }
    consumeEquipment(connection, owner, inputs);
    if (journal != null) {
      journal.settle(fee, wallet, rewards, grants);
    }
    return new Result(wallet, fee, slots, List.copyOf(grants));
  }

  private static void retainRecoverableEquipment(
      Connection connection, long owner, List<Input> inputs, Map<Long, Map<String, Integer>> itemOutputs)
      throws SQLException {
    for (var input : inputs) {
      Map<String, Integer> output = itemOutputs.get(input.id());
      // 启用保险箱要求单机模式；逐物冻结额外材料的实际归还数量。
      output.merge("Event_Bind_EnhanceStone", 1, Math::addExact);
      SalvageRecoveryVault.store(connection, owner, input.id(), input.fee(), output);
    }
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
    long recipe = selectRecipe(connection, input.key);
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

  private Input read(Connection connection, long owner, Slot slot) throws SQLException {
    try (var statement =
        connection.prepareStatement(
            """
            SELECT v.id,v.item_id,i.ItemLevel,i.Grade,i.InventoryTab,i.EquipInfo_EquipPart,i.Disassemblable
            FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
            WHERE v.character_id=? AND v.equipped=0 AND v.stack_count=1 AND v.tab=? AND v.slot_index=?""")) {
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
        var in = new Input(rows.getLong(1), rows.getString(2), quote.outputKey(), quote.fee(), slot);
        if (rows.next()) {
          throw new IllegalArgumentException("Ambiguous occupied slot");
        }
        return in;
      }
    }
  }
}
