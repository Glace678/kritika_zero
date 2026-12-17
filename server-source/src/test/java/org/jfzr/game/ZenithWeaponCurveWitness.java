/*
 * 【模块职责】用真实职业模板、初始武器和隔离强化事务核对完整攻击面板、属性包及公式开关。
 * 【上游入口与下游输出】zenith_weapon_panel.py 提供只读空种子，单独创建新副本，输出各职业逐级 AttackPower 与战力。
 * 【线程模型与不变量】专用 JVM，单角色顺序事务；不向运行中的服务发送指令，不连接真实存档。
 * 【安全修改指南（供人类与轻量 AI 阅读）】这是模板层实测，不是 32 个实机角色登录；界面只接受整数攻击。
 */
package org.jfzr.game;

import java.io.BufferedWriter;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.sql.Connection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.Properties;
import java.util.SplittableRandom;
import org.jfzr.balance.EnhanceService;
import org.jfzr.balance.SoloBalance;
import org.jfzr.balance.SoloQuality;
import org.jfzr.data.Database;
import org.jfzr.data.EquipmentMigration;
import org.jfzr.data.GameplayMigration;
import org.jfzr.data.dao.EquipmentDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.StarterWeapon;
import org.jfzr.feature.FeatureSchema;
import org.jfzr.protocol.OpcodeHash;
import org.jfzr.protocol.StatusBundleCodec;

public final class ZenithWeaponCurveWitness {
  private static final String FLAG = "jfzr.p14.zenithDamage";
  private static final String PROFILE = "singleplayer.rebalance.phase4.enabled";
  private final Database db;
  private final EquipmentDao inventory;
  private final PlayerStatusCalculator stats;
  private final StageCombatPowerCalculator town;
  private final BufferedWriter log;

  private ZenithWeaponCurveWitness(Database db, String resource, BufferedWriter log) {
    this.db = db;
    this.inventory = new EquipmentDao(db, resource);
    this.stats = new PlayerStatusCalculator(db, resource);
    this.town = new StageCombatPowerCalculator(db);
    this.log = log;
  }

  private static void require(boolean ok, String detail) {
    if (!ok) {
      throw new AssertionError(detail);
    }
  }

  private static void checkSeed(Path path) throws Exception {
    require(path.getFileName().toString().equals("static-only.db") && path.equals(path.toRealPath()), "seed path");
    var uri = "jdbc:sqlite:" + path.toUri() + "?mode=ro&immutable=1";
    try (var connection = java.sql.DriverManager.getConnection(uri);
        var select = connection.createStatement();
        var row = select.executeQuery("SELECT NOT EXISTS(SELECT 1 FROM game_character)"
            + " AND NOT EXISTS(SELECT 1 FROM account) AND NOT EXISTS(SELECT 1 FROM character_inventory)"
            + " AND NOT EXISTS(SELECT 1 FROM character_skill)")) {
      require(row.next() && row.getBoolean(1), "sanitized static copy required");
    }
  }

  private Map<Integer, String> templates() throws Exception {
    var classes = new LinkedHashMap<Integer, String>();
    String sql = "SELECT c.ClassType,c.Id FROM ClassInfo c JOIN class_template t ON c.ActionListId=t.class_code"
        + " ORDER BY CAST(c.ClassType AS INTEGER)";
    try (var connection = db.open();
        var select = connection.createStatement();
        var rows = select.executeQuery(sql)) {
      while (rows.next()) {
        require(classes.put(rows.getInt(1), rows.getString(2)) == null, "repeated class type");
      }
    }
    require(classes.size() == 32, "incomplete class table");
    return classes;
  }

  private static void insert(Connection connection, String sql, Object... params) throws Exception {
    try (var statement = connection.prepareStatement(sql)) {
      for (int index = 0; index < params.length; index++) {
        statement.setObject(index + 1, params[index]);
      }
      require(statement.executeUpdate() == 1, "seed insert");
    }
  }

  private void create(int owner, int type, String code) throws Exception {
    try (var connection = db.open()) {
      var weapon = StarterWeapon.byType(connection, type);
      require(weapon != null && weapon.equals(StarterWeapon.byCode(connection, code)), "starter " + code);
      try (var tx = new org.jfzr.feature.WriteTxn(connection)) {
        insert(connection, "INSERT INTO account(id,login) VALUES(?,?)", owner, "panel-" + owner);
        insert(connection, "INSERT INTO game_character(id,account_id,slot_index,name,class_id,level,gold)"
            + " VALUES(?,?,0,?,?,1,1000000)", owner, owner, "case" + owner, type);
        insert(connection, """
            INSERT INTO character_inventory(character_id,tab,slot_key,slot_index,item_serial,item_serial_hi,
              item_id,item_row_id,grade,durability,stack_count,equipped)
            SELECT ?,1,?,29,?,?,Id,row_id,Grade,COALESCE(EquipInfo_MaxDurability,0),99,0
            FROM ItemInfo WHERE Id=? AND row_id=11015 AND CAST(MaxStackCount AS INTEGER)>=99
            """, owner, OpcodeHash.hash16("item_29"), owner + 7000, owner + 3000, EnhanceService.MATERIAL);
        tx.commit();
      }
    }
    inventory.ensureDefaults(owner, type);
  }

  private Map<String, Double> read(String code, EquipmentSnapshot snap, boolean enabled) {
    System.setProperty(FLAG, Boolean.toString(enabled));
    var result = stats.calculate(code, 1, snap);
    var panel = result.values();
    var wire = StatusBundleCodec.parse(StatusBundleCodec.build(23, panel));
    int key = StatusBundleCodec.statusKey("AttackPower");
    require(wire.serial() == 23 && wire.values().get(key).equals(panel.get("AttackPower")), "status wire");
    int rate = StatusBundleCodec.statusKey("DamagePlusRate");
    require(wire.values().get(rate).equals(panel.get("DamagePlusRate")), "fractional wire");
    return panel;
  }

  private static void compareOtherStats(Map<String, Double> first, Map<String, Double> second) {
    require(first.keySet().equals(second.keySet()), "unrelated status keys");
    for (var pair : first.entrySet()) {
      if (!pair.getKey().equals("AttackPower") && !pair.getKey().equals("DamagePlusRate")) {
        require(pair.getValue().equals(second.get(pair.getKey())), "unexpected change: " + pair.getKey());
      }
    }
  }

  private static BigDecimal reference(BigDecimal before) {
    BigDecimal candidate = before.multiply(new BigDecimal("1.025"));
    BigDecimal nearest = candidate.setScale(0, RoundingMode.HALF_UP);
    BigDecimal lower = before.multiply(new BigDecimal("1.022"));
    BigDecimal upper = before.multiply(new BigDecimal("1.028"));
    if (nearest.compareTo(lower) >= 0 && nearest.compareTo(upper) <= 0) {
      return nearest;
    }
    return candidate;
  }

  private BigDecimal verify(int type, String code, EquipmentSnapshot snap, int level, BigDecimal previous)
      throws Exception {
    var legacy = read(code, snap, false);
    var current = read(code, snap, true);
    compareOtherStats(legacy, current);
    require(read(code, snap, false).equals(legacy), "stale disabled panel");
    System.setProperty(PROFILE, "false");
    require(read(code, snap, true).equals(legacy), "inactive solo profile");
    System.setProperty(PROFILE, "true");
    require(read(code, snap, true).equals(current), "stale enabled panel");
    int actual = current.get("AttackPower").intValue();
    int raw = legacy.get("AttackPower").intValue();
    BigDecimal expected = BigDecimal.valueOf(raw);
    if (level <= 12) {
      require(legacy.equals(current), "changed lower band");
    } else {
      expected = reference(previous);
    }
    double baseRate = legacy.get("DamagePlusRate");
    double rate = current.get("DamagePlusRate");
    require(actual == expected.intValue() && rate >= baseRate, "weapon rank or negative remainder");
    require(Math.abs(actual * (1 + rate) - expected.doubleValue() * (1 + baseRate)) < 1e-9, "fractional carry");
    double effective = PlayerStatusCalculator.zenithPower(current);
    float power = town.calculate(code, 1, current);
    require(expected.compareTo(previous) >= 0 && effective > 0, "nonpositive attack");
    require(Float.isFinite(power) && power > 0, "nonpositive town power");
    log.write(type + "\t" + code + "\t" + level + "\t" + raw + "\t" + actual + "\t" + effective + "\t" + power);
    log.write("\t" + baseRate + "\t" + rate);
    log.newLine();
    return expected;
  }

  private void verifyClass(int type, String code, long seed) throws Exception {
    int owner = 500 + type;
    create(owner, type, code);
    var service = new EnhanceService(db, new SplittableRandom(seed));
    var snap = inventory.snapshot(owner);
    var first = snap.mainWeapon();
    require(first != null && first.enhanceLevel() == 0 && first.serial() > 0, "missing initialized weapon");
    var previous = verify(type, code, snap, 0, BigDecimal.ZERO);
    int level = 0;
    int count = 0;
    while (level < 15) {
      require(++count < 99, "cap exceeded");
      var step = service.applyWorn(owner, 0, snap.slotIndex("MAIN_WEAPON"), 29, EnhanceService.MATERIAL);
      require(step.item() == first.inventoryId() && "MAIN_WEAPON".equals(step.wornSlot()), "instance");
      snap = inventory.snapshot(owner);
      var item = snap.mainWeapon();
      require(item.serial() == first.serial() && item.enhanceLevel() == step.level(), "stale equipment");
      if (step.improved()) {
        level++;
        previous = verify(type, code, snap, level, previous);
      }
      require(level == step.level(), "downgrade or skipped level");
    }
  }

  private static void numericChecks(long seed) {
    var random = new SplittableRandom(seed);
    for (int index = 0; index < 10000; index++) {
      long attack = index + 1;
      if (index >= 2000) {
        attack = random.nextLong(2000, 180000000);
      }
      BigDecimal before = BigDecimal.valueOf(attack);
      double rate = random.nextDouble(-0.5, 1.5);
      for (int steps = 1; steps <= 3; steps++) {
        var step = ZenithWeaponCurve.promote(attack, steps);
        before = reference(before);
        require(before.longValue() == step.attack(), "wire projection");
        double effective = step.attack() * (1 + step.correctedRate(rate));
        double expected = before.doubleValue() * (1 + rate);
        require(Math.abs(effective - expected) <= 8 * Math.ulp(expected), "decimal comparison");
      }
    }
  }

  private void run(long seed) throws Exception {
    numericChecks(seed);
    var random = new SplittableRandom(seed);
    for (var row : templates().entrySet()) {
      verifyClass(row.getKey(), row.getValue(), random.nextLong());
    }
    try (var connection = db.open();
        var select = connection.createStatement();
        var rows = select.executeQuery("PRAGMA foreign_key_check")) {
      require(!rows.next(), "foreign key drift");
    }
  }

  private static EquipmentSnapshot.Item example(String slot, int level, Double override) {
    return new EquipmentSnapshot.Item(
        slot, 1, 1, "test-item", override, 2, 3, 1, "test", 1f, 1,
        Map.of("AttackPower", 37f, "Defense", 10f), Map.of(), 1f, level, Map.of());
  }

  private static void reject(Runnable action) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("invalid value accepted");
  }

  private static void boundaryChecks() {
    var policy = new SoloBalance(true, 0, 0, 0, 1, 1, 300);
    var noEnhance = new SoloBalance(true, 0, 0, 0, 1, 1, 0);
    var sword = example("MAIN_WEAPON", 15, null);
    var helm = example("HEAD", 15, null);
    var zero = example("MAIN_WEAPON", 15, 0.0);
    var armed = new EquipmentSnapshot(1, List.of(sword, helm), "active");
    var unarmed = new EquipmentSnapshot(2, List.of(helm), "unarmed");
    var hidden = new EquipmentSnapshot(3, List.of(zero), "override");
    var duplicate = new EquipmentSnapshot(4, List.of(sword, sword), "duplicates");
    System.setProperty(FLAG, "true");
    System.setProperty(PROFILE, "true");
    require(ZenithWeaponCurve.steps(policy, armed) == 3, "weapon missing");
    require(ZenithWeaponCurve.steps(policy, unarmed) == 0, "no weapon");
    require(ZenithWeaponCurve.steps(policy, hidden) == 0, "zero override");
    require(ZenithWeaponCurve.steps(noEnhance, armed) == 0, "no enhancement");
    require(ZenithWeaponCurve.steps(SoloBalance.VANILLA, armed) == 0, "vanilla");
    require(ZenithWeaponCurve.primaryRank(sword, 3) == 12, "duplicated honor");
    require(ZenithWeaponCurve.primaryRank(helm, 3) == 15, "armor changed");
    require(ZenithWeaponCurve.statRank(sword, "Defense", 12) == 15, "unrelated bonus");
    require(ZenithWeaponCurve.primaryRank(example("MAIN_WEAPON", 16, null), 3) == 13, "legacy extension");
    reject(() -> ZenithWeaponCurve.steps(policy, duplicate));
    reject(() -> ZenithWeaponCurve.promote(Double.NaN, 1));
    reject(() -> ZenithWeaponCurve.promote(1.5, 2));
    reject(() -> ZenithWeaponCurve.promote(10, 4));
    reject(() -> ZenithWeaponCurve.promote(100, 3).correctedRate(Double.POSITIVE_INFINITY));
  }

  private static void exercise(Path copy, String resource, Path report, long seed) throws Exception {
    try (var db = new Database(copy.toString(), SoloBalance.from(new Properties()));
        var log = Files.newBufferedWriter(report, StandardOpenOption.CREATE_NEW)) {
      db.applySchema();
      SoloQuality.activate(db);
      EquipmentMigration.apply(db, resource);
      GameplayMigration.apply(db, resource);
      FeatureSchema.apply(db, resource);
      new ZenithWeaponCurveWitness(db, resource, log).run(seed);
    }
  }

  public static void main(String[] args) throws Exception {
    Path source = Path.of(args[0]).toAbsolutePath();
    checkSeed(source);
    String resource = Path.of(args[1]).toRealPath().toString();
    Path report = Path.of(args[2]).toAbsolutePath();
    long seed = Long.parseLong(args[3]);
    Path work = report.getParent().toRealPath();
    require(work.equals(Path.of("").toRealPath()) && report.getFileName().toString().equals("panel.tsv"),
        "Use a fresh private output directory");
    require(Files.getFileStore(work).getUsableSpace() > Files.size(source) + (1L << 30), "not enough disk");
    boundaryChecks();
    Path temp = Files.createTempDirectory(work, "templates-");
    Path copy = temp.resolve("test-only.db");
    try {
      try (var input = Files.newInputStream(source)) {
        Files.copy(input, copy);
      }
      require(!Files.isSameFile(source, copy) && Files.mismatch(source, copy) == -1, "copy mismatch");
      exercise(copy, resource, report, seed);
    } finally {
      for (String name : List.of("test-only.db-wal", "test-only.db-shm", "test-only.db-journal", "test-only.db")) {
        Files.deleteIfExists(temp.resolve(name));
      }
      Files.delete(temp);
    }
    System.out.println("PASS 32 templates, 16 ranks, real synthetic equipment, JVM and status bytes");
  }
}
