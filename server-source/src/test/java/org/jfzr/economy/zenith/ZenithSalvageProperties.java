/* 【模块职责】用真实四份公式和两条特定等级分解配方，验证合法材料产出及最后一笔失败时的整单回滚。
 * 【上游入口与下游输出】ZenithLedgerProperties 每轮传入独立种子，经 DisassembleService.execute 返回装备与材料变化。
 * 【线程模型与不变量】仅在本测试全新库插入角色；每百轮一位角色，分解后检查三种输出、手续费、原装备和账本。
 * 【安全修改指南（供人类与轻量 AI 阅读）】两条配方来自静态目录 34/49；若脚本变动先比对实际输出，禁止伪造配方名。
 */

package org.jfzr.economy.zenith;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.SQLException;
import java.util.List;
import java.util.SplittableRandom;
import org.jfzr.economy.DisassembleService;
import org.jfzr.economy.SalvageFormulas;

final class ZenithSalvageProperties {
  private static final String GEAR = "quest_reward_equip_Ep02Stage06_007_WA";
  private static final String SHARD = "material_Lapisium_Shard";
  private static final String CRYSTAL = "material_GreenLapis_Crystal";
  private static final String STONE = "Event_Bind_EnhanceStone";
  private final LedgerFixture fx;
  private final ZenithLedgerProperties trial;
  private final SalvageFormulas formulas;
  private long inputUid;
  private int owner;
  private int wallet;
  private int shards;
  private int crystals;
  private int stones;

  ZenithSalvageProperties(LedgerFixture fixture, ZenithLedgerProperties trial, SalvageFormulas formulas)
      throws SQLException {
    fx = fixture;
    this.trial = trial;
    this.formulas = formulas;
    schema();
    recipes();
  }

  private void schema() throws SQLException {
    fx.exec("ALTER TABLE game_character ADD COLUMN level INTEGER DEFAULT 15");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN Disassemblable TEXT DEFAULT 'false'");
    fx.exec("ALTER TABLE ItemInfo ADD COLUMN EquipInfo_MaxDurability REAL DEFAULT 0");
    fx.exec("CREATE TABLE character_equipment(instance_id INTEGER PRIMARY KEY)");
    fx.exec("CREATE TABLE equipment_instance_status(instance_id INTEGER PRIMARY KEY)");
    fx.exec("CREATE TABLE inventory_tab_map(code TEXT,tab_value INTEGER,scope TEXT)");
    fx.exec("CREATE TABLE character_inventory_expansion(character_id INTEGER PRIMARY KEY,paid_expand_level INTEGER)");
    fx.exec("""
        CREATE TABLE InventoryExtendLevelInfo(
          ExpandLevel INTEGER, SlotSize INTEGER,CashInventoryNumber INTEGER,src_file TEXT)
        """);
    fx.exec("INSERT INTO InventoryExtendLevelInfo VALUES(1,32,0,'GeneralInfo_CN.xml')");
    fx.exec("INSERT INTO inventory_tab_map VALUES('EQUIPMENT_TAB',0,'ROLE'),('MATERIAL_TAB',3,'ROLE'),('CONSUME_TAB',1,'ROLE')");
    fx.exec("UPDATE ItemInfo SET InventoryTab='CONSUME_TAB' WHERE Id=?", STONE);
    fx.exec("""
        INSERT INTO ItemInfo(row_id,Id,InventoryTab,ItemLevel,Disassemblable,EquipInfo_EquipPart)
        VALUES(90632,?,'EQUIPMENT_TAB',15,'true','MAIN_WEAPON')
        """, GEAR);
    fx.exec("""
        INSERT INTO ItemInfo(row_id,Id,InventoryTab) VALUES(11,?,'MATERIAL_TAB'),(12,?,'MATERIAL_TAB')
        """, SHARD, CRYSTAL);
  }

  private void recipes() throws SQLException {
    fx.exec("CREATE TABLE ItemDisassemblyInfo(row_id INTEGER PRIMARY KEY,Id TEXT)");
    fx.exec("""
        CREATE TABLE DisassemblyOutput(row_id INTEGER PRIMARY KEY,_parent_row_id INTEGER,
          _parent_table TEXT,_ordinal INTEGER,ItemId TEXT,QuantityRange TEXT)
        """);
    fx.exec("INSERT INTO ItemDisassemblyInfo VALUES(34,'Break_Middle_15'),(49,'Break_Middle_15_Jackpot')");
    fx.exec("""
        INSERT INTO DisassemblyOutput VALUES
        (1,34,'ItemDisassemblyInfo',1,?,'(2,6)'),(2,34,'ItemDisassemblyInfo',2,?,'(2,3)'),
        (3,49,'ItemDisassemblyInfo',1,?,'(12,76)'),(4,49,'ItemDisassemblyInfo',2,?,'(6,49)')
        """, SHARD, CRYSTAL, SHARD, CRYSTAL);
  }

  private void prepareRole(int index) throws SQLException {
    if (index % 100 == 0) {
      owner = 10 + index / 100;
      wallet = 1000000;
      shards = 0;
      crystals = 0;
      stones = 0;
      inputUid = 0;
      fx.exec("INSERT INTO game_character(id,name,account_id,gold,dia) VALUES(?,?,?,?,0)",
          owner, "fixture" + owner, owner + 500, wallet);
    }
    if (inputUid == 0) {
      inputUid = 0x300000000L + index + 1;
      fx.insert(owner, 0, 1, inputUid, 90632, 1);
    }
  }

  void step(int index, long seed) throws Exception {
    prepareRole(index);
    var random = new SplittableRandom(seed);
    long drawSeed = random.nextLong();
    var control = new SplittableRandom(drawSeed);
    var quote = formulas.quote(GEAR, 15, "MIDDLE", "EQUIPMENT_TAB", "MAIN_WEAPON", control);
    boolean jackpot = "Break_Middle_15_Jackpot".equals(quote.outputKey());
    fx.check(jackpot || "Break_Middle_15".equals(quote.outputKey()), "recipe: " + quote.outputKey());
    int first = jackpot ? control.nextInt(12, 77) : control.nextInt(2, 7);
    int second = jackpot ? control.nextInt(6, 50) : control.nextInt(2, 4);
    var service = new DisassembleService(fx.db, formulas, new SplittableRandom(drawSeed));
    var slots = List.of(new DisassembleService.Slot(0, 1));
    int fault = random.nextInt(20) == 0 ? 5 : 0;
    if (trial.measure("salvage", seed, fault, () -> {
      var result = service.execute(owner, slots);
      return result.removed().equals(slots) && result.fee() == quote.fee() && result.grants().size() == 3;
    })) {
      wallet -= quote.fee();
      shards += first;
      crystals += second;
      stones++;
      StockIdentity.assertStack(fx.observer, owner, inputUid, GEAR, 0);
      inputUid = 0;
    } else {
      StockIdentity.assertStack(fx.observer, owner, inputUid, GEAR, 1);
    }
    fx.wallet(owner, wallet, 0);
    verify(SHARD, shards);
    verify(CRYSTAL, crystals);
    verify(STONE, stones);
  }

  private void verify(String item, int expected) throws SQLException {
    fx.check(fx.value("""
        SELECT coalesce(sum(stack_count),0) FROM character_inventory WHERE character_id=? AND item_id=?
        """, owner, item) == expected, "material drift: " + item);
  }
  /** Public price and salvage rules over registered items; the output includes exact floating-point bits and RNG use. */
  public static void main(String[] args) throws Exception {
    var formulas = new SalvageFormulas(Path.of(args[0]));
    int rows = 0;
    int prices = 0;
    int quotes = 0;
    try (BufferedReader input = Files.newBufferedReader(Path.of(args[1]), StandardCharsets.UTF_8);
        BufferedWriter output = Files.newBufferedWriter(Path.of(args[2]), StandardCharsets.UTF_8,
            StandardOpenOption.CREATE_NEW)) {
      String line;
      while ((line = input.readLine()) != null) {
        String[] fields = line.split("\\t", -1);
        if (fields.length != 5) {
          throw new IllegalArgumentException("Expected 5 registered fields");
        }
        int level = Integer.parseInt(fields[1]);
        var random = new SplittableRandom(20261223L + rows);
        String price;
        String quote;
        try {
          price = Long.toHexString(Double.doubleToLongBits(formulas.equipmentPrice(level, fields[2])));
          prices++;
        } catch (IllegalArgumentException refusal) {
          price = "REFUSED:" + refusal.getMessage();
        }
        try {
          var result = formulas.quote(fields[0], level, fields[2], fields[3], fields[4], random);
          quote = result.outputKey() + ":" + result.fee();
          quotes++;
        } catch (IllegalArgumentException refusal) {
          quote = "REFUSED:" + refusal.getMessage();
        }
        output.write(fields[0] + "\t" + price + "\t" + quote + "\t" + random.nextLong());
        output.newLine();
        rows++;
      }
    }
    if (rows == 0 || prices == 0 || quotes == 0) {
      throw new IllegalStateException("No successful ordinary equipment rules were exercised");
    }
    System.out.println("CATALOG_ORDINARY rows=" + rows + " prices=" + prices + " quotes=" + quotes);
  }

}
