// 【模块职责】验证 PlayerStatusCalculator.freshStatus 始终返回服务端权威面板，拒绝相同 revision 下的外部篡改映射。
// 【上游入口与下游输出】直接驱动 PlayerStatusCalculator、StageCombatPowerCalculator、TownCombatPowerSync 与 L063_TownCombatPowerReadOnlyGuard。
// 【线程模型与不变量】独立临时 SQLite 与只读公式目录；覆盖单线程防篡改、边界输入、战力核算隔离与多角色并发零串号。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建 server.jar 后以 java -ea org.jfzr.hardening.L137PlayerStatusAuthorityTest 运行校验。

package org.jfzr.hardening;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.PlayerStatusCalculator;
import org.jfzr.game.StageCombatPowerCalculator;
import org.jfzr.protocol.TownCombatPowerSync;
import org.jfzr.redteam.guards.L063_TownCombatPowerReadOnlyGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class L137PlayerStatusAuthorityTest {
  private static final String CLASS_CODE = "Warrior";
  private static final int CHAR_LEVEL = 60;
  private static final double TAMPERED_ATTACK = 999_999_999.0;

  private L137PlayerStatusAuthorityTest() {}

  public static void main(String[] args) throws Exception {
    Path tempDir = Files.createTempDirectory("l137-player-status-authority-");
    Path dbPath = tempDir.resolve("fixture.sqlite");
    Path resourceRoot = resolveResourceRoot();
    String prevResourceProp = System.getProperty("jfzr.resourceRoot");
    System.setProperty("jfzr.resourceRoot", resourceRoot.toString());
    try (Database db = new Database(dbPath.toString(), SoloBalance.VANILLA)) {
      seedDatabase(db);
      PlayerStatusCalculator calculator = new PlayerStatusCalculator(db, resourceRoot.toString());
      EquipmentSnapshot charOneSnap = emptySnapshot(1L, "rev-char-1");

      verifyTamperedSessionValuesIgnored(calculator, charOneSnap);
      verifyBoundaryInputsAndImmutability(calculator, charOneSnap);
      verifyCombatPowerUnaffectedByDirtySession(db, calculator, charOneSnap);
      verifyConcurrentMultiCharacterIsolation(calculator);
      System.out.println("PASS L137PlayerStatusAuthorityTest");
    } finally {
      restoreProperty("jfzr.resourceRoot", prevResourceProp);
      deleteTree(tempDir);
    }
  }

  private static void verifyTamperedSessionValuesIgnored(
      PlayerStatusCalculator calculator, EquipmentSnapshot snapshot) {
    PlayerStatusCalculator.Result authoritative =
        calculator.calculate(CLASS_CODE, CHAR_LEVEL, snapshot);
    double authAttack = authoritative.values().getOrDefault("AttackPower", 0.0);
    require(authAttack > 0.0 && authAttack < 10_000.0,
        "authoritative AttackPower must be sane, got " + authAttack);

    Map<String, Double> tampered = new HashMap<>(authoritative.values());
    tampered.put("AttackPower", TAMPERED_ATTACK);
    tampered.put("InjectedFakeStat", 123_456.0);

    PlayerStatusCalculator.Result fresh =
        calculator.freshStatus(
            CLASS_CODE, CHAR_LEVEL, snapshot, authoritative.revision(), tampered);

    require(authoritative.revision().equals(fresh.revision()),
        "freshStatus revision must equal authoritative revision");
    require(Double.compare(fresh.values().getOrDefault("AttackPower", -1.0), authAttack) == 0,
        "freshStatus must ignore tampered AttackPower=" + TAMPERED_ATTACK
            + ", expected " + authAttack + " got " + fresh.values().get("AttackPower"));
    require(!fresh.values().containsKey("InjectedFakeStat"),
        "freshStatus must not leak injected session stat keys");
    require(authoritative.values().equals(fresh.values()),
        "freshStatus values must match authoritative values exactly");
  }

  private static void verifyBoundaryInputsAndImmutability(
      PlayerStatusCalculator calculator, EquipmentSnapshot snapshot) {
    PlayerStatusCalculator.Result authoritative =
        calculator.calculate(CLASS_CODE, CHAR_LEVEL, snapshot);
    String rev = authoritative.revision();

    PlayerStatusCalculator.Result withEmpty =
        calculator.freshStatus(CLASS_CODE, CHAR_LEVEL, snapshot, rev, Map.of());
    PlayerStatusCalculator.Result withNullMap =
        calculator.freshStatus(CLASS_CODE, CHAR_LEVEL, snapshot, rev, null);
    PlayerStatusCalculator.Result withNullRev =
        calculator.freshStatus(CLASS_CODE, CHAR_LEVEL, snapshot, null, Map.of("AttackPower", TAMPERED_ATTACK));
    PlayerStatusCalculator.Result withBlankRev =
        calculator.freshStatus(CLASS_CODE, CHAR_LEVEL, snapshot, "   ", Map.of("AttackPower", TAMPERED_ATTACK));

    Map<String, Double> mutableMap = new HashMap<>(authoritative.values());
    mutableMap.put("AttackPower", TAMPERED_ATTACK);
    PlayerStatusCalculator.Result withMutable =
        calculator.freshStatus(CLASS_CODE, CHAR_LEVEL, snapshot, rev, mutableMap);
    mutableMap.put("AttackPower", -999.0);

    for (PlayerStatusCalculator.Result candidate :
        List.of(withEmpty, withNullMap, withNullRev, withBlankRev, withMutable)) {
      require(authoritative.revision().equals(candidate.revision()), "boundary revision mismatch");
      require(authoritative.values().equals(candidate.values()), "boundary values mismatch");
    }

    assertUnmodifiable(withMutable.values());
  }

  private static void verifyCombatPowerUnaffectedByDirtySession(
      Database db, PlayerStatusCalculator calculator, EquipmentSnapshot snapshot) {
    PlayerStatusCalculator.Result authoritative =
        calculator.calculate(CLASS_CODE, CHAR_LEVEL, snapshot);
    StageCombatPowerCalculator powerCalc = new StageCombatPowerCalculator(db);
    long expectedPower =
        (long) powerCalc.calculateAuthoritative(CLASS_CODE, CHAR_LEVEL, authoritative.values());
    require(expectedPower > 0L, "expected authoritative combat power must be positive");

    Map<String, Double> poisoned = new HashMap<>(authoritative.values());
    poisoned.put("AttackPower", TAMPERED_ATTACK);
    long poisonedPower =
        (long) powerCalc.calculateAuthoritative(CLASS_CODE, CHAR_LEVEL, poisoned);
    require(poisonedPower > expectedPower * 100L,
        "sanity check: poisoned stats should inflate StageCombatPowerCalculator");

    Session dirtySession = new Session("l137-dirty", null, Stage.GAME);
    dirtySession.characterId(1);
    dirtySession.actorStatusValues(poisoned);
    dirtySession.actorStatusPublishedRevision(authoritative.revision());

    OptionalLong townPower =
        TownCombatPowerSync.computeAuthoritativeCombatPower(db, dirtySession, 1);
    require(townPower.isPresent() && townPower.getAsLong() == expectedPower,
        "TownCombatPowerSync must compute authoritative power=" + expectedPower
            + " despite dirty session, got " + townPower);

    OptionalLong guardPower =
        L063_TownCombatPowerReadOnlyGuard.computePureCombatPower(
            db, calculator, dirtySession, CLASS_CODE, CHAR_LEVEL, snapshot);
    require(guardPower.isPresent() && guardPower.getAsLong() == expectedPower,
        "L063 guard must compute authoritative power=" + expectedPower
            + " despite dirty session, got " + guardPower);

    PlayerStatusCalculator.Result fresh =
        calculator.freshStatus(
            CLASS_CODE,
            CHAR_LEVEL,
            snapshot,
            dirtySession.actorStatusPublishedRevision(),
            dirtySession.actorStatusValues());
    long fromFresh =
        (long) powerCalc.calculateAuthoritative(CLASS_CODE, CHAR_LEVEL, fresh.values());
    require(fromFresh == expectedPower,
        "StageCombatPowerCalculator on freshStatus must match authoritative power=" + expectedPower
            + ", got " + fromFresh);
  }

  private static void verifyConcurrentMultiCharacterIsolation(PlayerStatusCalculator calculator)
      throws Exception {
    EquipmentSnapshot snapA = emptySnapshot(1L, "rev-a");
    EquipmentSnapshot snapB = emptySnapshot(2L, "rev-b");
    PlayerStatusCalculator.Result authA = calculator.calculate(CLASS_CODE, 20, snapA);
    PlayerStatusCalculator.Result authB = calculator.calculate(CLASS_CODE, 60, snapB);
    require(!authA.values().equals(authB.values()),
        "character A (lv20) and B (lv60) must have distinct authoritative stats");

    ExecutorService pool = Executors.newFixedThreadPool(4);
    try {
      List<Callable<Void>> tasks = new ArrayList<>();
      for (int i = 0; i < 40; i++) {
        boolean isA = (i % 2 == 0);
        tasks.add(() -> {
          if (isA) {
            PlayerStatusCalculator.Result res =
                calculator.freshStatus(CLASS_CODE, 20, snapA, authA.revision(), authB.values());
            require(authA.values().equals(res.values()), "concurrent char A contaminated by B");
          } else {
            PlayerStatusCalculator.Result res =
                calculator.freshStatus(CLASS_CODE, 60, snapB, authB.revision(), authA.values());
            require(authB.values().equals(res.values()), "concurrent char B contaminated by A");
          }
          return null;
        });
      }
      for (Future<Void> future : pool.invokeAll(tasks)) {
        future.get();
      }
    } finally {
      pool.shutdownNow();
    }
  }

  private static EquipmentSnapshot emptySnapshot(long characterId, String revision) {
    return new EquipmentSnapshot(characterId, List.of(), revision, Map.of("MAIN_WEAPON", 0));
  }

  private static void assertUnmodifiable(Map<String, Double> map) {
    try {
      map.put("AttackPower", TAMPERED_ATTACK);
      throw new AssertionError("freshStatus returned a mutable map");
    } catch (UnsupportedOperationException expected) {
      // Expected: Result.values() must remain unmodifiable.
    }
  }

  private static void seedDatabase(Database db) throws Exception {
    db.applySchema();
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      createCatalogTables(st);
      insertSeedRows(st);
    }
  }

  private static void createCatalogTables(Statement st) throws Exception {
    st.execute("CREATE TABLE IF NOT EXISTS ClassInfo("
        + "row_id INTEGER PRIMARY KEY, ClassType INTEGER, Id TEXT,"
        + " BaseStatusId TEXT, ActionListId TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS DefaultStatusData("
        + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS ItemInfo("
        + "row_id INTEGER PRIMARY KEY, Id TEXT, src_file TEXT, EquipPosition TEXT,"
        + " Grade TEXT, LimitLevel TEXT, EquipInfo_Status_key TEXT,"
        + " EquipInfo_Status_value TEXT, EquipInfo_BaseStatusId TEXT,"
        + " EquipInfo_MaxDurability TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS EquipSlotIndex("
        + "slot_name TEXT PRIMARY KEY, slot_index INTEGER NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS character_equipment("
        + "character_id INTEGER NOT NULL, slot TEXT NOT NULL, equip_id INTEGER NOT NULL,"
        + " source TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP,"
        + " instance_id INTEGER, PRIMARY KEY(character_id, slot))");
    st.execute("CREATE TABLE IF NOT EXISTS item_detail("
        + "equip_id INTEGER PRIMARY KEY, item_def_id TEXT NOT NULL, name_key TEXT,"
        + " name_cn TEXT, icon_path TEXT, mesh_path TEXT, item_level INTEGER, grade TEXT,"
        + " equip_category TEXT, equip_part TEXT, base_status_id TEXT,"
        + " drop_model_category TEXT, attack_power REAL, uid_lo INTEGER, uid_mid INTEGER,"
        + " uid_hi INTEGER, src_file TEXT, note TEXT, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TABLE IF NOT EXISTS character_inventory("
        + "id INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
        + " slot_key INTEGER NOT NULL DEFAULT 0, slot_index INTEGER NOT NULL DEFAULT 0,"
        + " item_serial INTEGER NOT NULL DEFAULT 0, item_serial_hi INTEGER DEFAULT 0,"
        + " item_id TEXT NOT NULL, item_row_id INTEGER DEFAULT 0, grade TEXT DEFAULT 'LOW',"
        + " durability REAL DEFAULT 100, stack_count INTEGER DEFAULT 1,"
        + " equipped INTEGER DEFAULT 0, enhance_level INTEGER NOT NULL DEFAULT 0,"
        + " created_at TEXT DEFAULT CURRENT_TIMESTAMP, option_choice TEXT,"
        + " expire_time TEXT, tab INTEGER NOT NULL DEFAULT 0)");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_instance_status("
        + "instance_id INTEGER NOT NULL, kind TEXT NOT NULL, status_key TEXT NOT NULL,"
        + " value REAL NOT NULL, source TEXT NOT NULL, PRIMARY KEY(instance_id, kind, status_key))");
    st.execute("CREATE TABLE IF NOT EXISTS equipment_level_status("
        + "level INTEGER NOT NULL, status_key TEXT NOT NULL, factor REAL NOT NULL,"
        + " source TEXT NOT NULL, PRIMARY KEY(level, status_key))");
    st.execute("CREATE TABLE IF NOT EXISTS item_status_by_level("
        + "level INTEGER PRIMARY KEY, attack_power REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS weapon_display_config("
        + "equip_id INTEGER PRIMARY KEY, panel_attack_power REAL NOT NULL,"
        + " source TEXT NOT NULL, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
    st.execute("CREATE TABLE IF NOT EXISTS vip_level_rule("
        + "level INTEGER PRIMARY KEY, min_point INTEGER NOT NULL DEFAULT 0,"
        + " tier TEXT NOT NULL DEFAULT 'BRONZE', sub INTEGER NOT NULL DEFAULT 1)");
    st.execute("CREATE TABLE IF NOT EXISTS vip_effect_status("
        + "vip_step TEXT, step_level INTEGER, status_key TEXT, status_value REAL)");
    st.execute("CREATE TABLE IF NOT EXISTS account_vip("
        + "account_id INTEGER PRIMARY KEY, vip_point INTEGER NOT NULL DEFAULT 0,"
        + " membership_expire TEXT)");
    st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_setting("
        + "key TEXT PRIMARY KEY, value REAL NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS stage_combat_power_critical_requirement("
        + "level INTEGER PRIMARY KEY, required_rating REAL NOT NULL)");
    st.execute("CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
        + "character_id INTEGER NOT NULL, status_key TEXT NOT NULL,"
        + " value INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, status_key))");
  }

  private static void insertSeedRows(Statement st) throws Exception {
    st.execute("INSERT INTO ClassInfo(row_id, ClassType, Id, BaseStatusId)"
        + " VALUES(1, 10, 'Warrior', 'Strength')");
    st.execute("INSERT INTO EquipSlotIndex(slot_name, slot_index) VALUES('MAIN_WEAPON', 0)");
    st.execute("INSERT OR IGNORE INTO vip_level_rule(level, min_point, tier, sub)"
        + " VALUES(1, 0, 'BRONZE', 1)");
    st.execute("INSERT OR REPLACE INTO stage_combat_power_setting(key, value) VALUES"
        + " ('percent', 100.0), ('primary_step', 20.0), ('primary_linear', 0.0005),"
        + " ('primary_step_bonus', 0.03), ('attack_factor', 1.0),"
        + " ('critical_BaseProbability', 1.0), ('critical_DeltaPerValueDiff', 1.0),"
        + " ('critical_Min', 0.0), ('critical_Max', 6.0)");
    st.execute("INSERT OR REPLACE INTO stage_combat_power_critical_requirement"
        + "(level, required_rating) VALUES(60, 1791.95)");
    st.execute("INSERT INTO DefaultStatusData(row_id, Key, StatusType, Range) VALUES"
        + " (1,'AttackPower','Int','(0, 999999999)'),"
        + " (2,'AttackSpeed','Float','(0, 1000)'),"
        + " (3,'Strength','Int','(0, 999999)'),"
        + " (4,'CriticalRating','Int','(0, 999999)'),"
        + " (5,'CriticalDamageRate','Float','(0, 100)'),"
        + " (6,'DamagePlusRate','Float','(0, 100)'),"
        + " (7,'DamagePlus','Int','(0, 999999)'),"
        + " (8,'DamageMinusRate','Float','(0, 100)'),"
        + " (9,'DamageMinus','Int','(0, 999999)'),"
        + " (10,'TierAttackPower','Int','(0, 999999)'),"
        + " (11,'CriticalDamageRatePlusToMonster','Float','(0, 100)'),"
        + " (12,'MaxHp','Int','(1, 99999999)'),"
        + " (13,'MaxMp','Int','(0, 99999999)'),"
        + " (14,'MoveSpeed','Float','(0, 1000)'),"
        + " (15,'Intelligence','Int','(0, 999999)'),"
        + " (16,'Agility','Int','(0, 999999)'),"
        + " (17,'Stamina','Int','(0, 999999)'),"
        + " (18,'Vitality','Int','(0, 999999)'),"
        + " (19,'Defense','Int','(0, 999999)')");
    st.execute("INSERT INTO account(id, login, password_hash) VALUES(1, 'l137-auth', '')");
    st.execute("INSERT INTO game_character(id, account_id, slot_index, name, class_id, level)"
        + " VALUES(1, 1, 0, 'L137AuthChar1', 10, 60),"
        + " (2, 1, 1, 'L137AuthChar2', 10, 20)");
  }

  private static Path resolveResourceRoot() {
    for (Path candidate : List.of(Path.of("resource-minimal"), Path.of("../resource-minimal"))) {
      if (Files.isDirectory(candidate.resolve("Common/Script/Formula"))) {
        return candidate.toAbsolutePath().normalize();
      }
    }
    throw new IllegalStateException("Cannot locate resource-minimal directory");
  }

  private static void restoreProperty(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("L137PlayerStatusAuthorityTest failed: " + message);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
