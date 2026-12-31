// 【模块职责】验证 L012 多预设卡组、四重零信任白名单校验 (INV-07)、Cards.xml 协同被动与 0x034B 拥有权守卫。
// 【上下游】使用独立临时 SQLite 与合成 Cards.xml / CardCollectionInfo_CN.xml 目录执行确定性回归，不触碰生产库。
// 【线程模型与不变量】单线程按场景验证；拒单必须零变更，切换预设必须原子镜像 p9_card_deck_slot 并刷新被动缓存。
// 【安全修改指南（供人类与轻量 AI 阅读）】扩展 L012 规则时同步增补正反例；运行前先执行 python3 server-source/build.py。
package org.jfzr.expansion;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SoloBalance;
import org.jfzr.data.Database;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.expansion.l012.L012AutoBattleOwnershipGuard;
import org.jfzr.expansion.l012.L012CardDeckPresetService;
import org.jfzr.expansion.l012.L012CardEconomyGuard;
import org.jfzr.expansion.l012.L012CardSynergyCalculator;
import org.jfzr.feature.CollectionPassiveService;
import org.jfzr.feature.Phase9WireCardCollection;

public final class L012DeckPresetAndSynergyTest {
  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static int assertions;

  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
    assertions++;
  }

  private static void checkClose(double actual, double expected, String msg) {
    if (Math.abs(actual - expected) > 1e-6) {
      throw new AssertionError("FAIL: " + msg + " expected=" + expected + " actual=" + actual);
    }
    assertions++;
  }

  private static void rejects(Action action, String msg) {
    try {
      action.run();
    } catch (BusinessRejectionException
        | IllegalArgumentException
        | IllegalStateException
        | java.sql.SQLException expected) {
      assertions++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for " + msg + ": " + unexpected, unexpected);
    }
    throw new AssertionError("Should reject: " + msg);
  }

  private static void rejectsBusiness(Action action, String msg) {
    try {
      action.run();
    } catch (BusinessRejectionException expected) {
      assertions++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError(
          "Expected BusinessRejectionException for " + msg + ", got: " + unexpected, unexpected);
    }
    throw new AssertionError("Should reject with BusinessRejectionException: " + msg);
  }

  private static long scalar(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement();
        var rs = st.executeQuery(sql)) {
      check(rs.next(), "missing row for " + sql);
      return rs.getLong(1);
    }
  }

  private static void execSql(Database db, String sql) throws Exception {
    try (Connection conn = db.open();
        Statement st = conn.createStatement()) {
      st.execute(sql);
    }
  }

  public static void main(String[] args) throws Exception {
    L012CardSynergyCalculator.clearCache();
    CollectionPassiveService.invalidateAll();
    Path tmpDir = Files.createTempDirectory("l012-deck-preset-test-");
    try {
      Path resRoot = prepareResources(tmpDir.resolve("res"));
      String dbPath = tmpDir.resolve("l012.db").toString();
      try (Database db = new Database(dbPath, new SoloBalance(true, 0, 0, 0, 1, 150, 0))) {
        seedDatabase(db);
        testReadOnlyBeforeSchemaInit(db, resRoot.toString());
        testInv07AndZeroTrustRejections(db, resRoot.toString());
        testMultiPresetSwitchAndMirrorAtomicity(db, resRoot.toString());
        testSynergyActivationAndFallback(db, resRoot.toString());
        testAutoBattle0x034BOwnershipGuard(db, tmpDir);
        testFullPresetInv06AndDanglingSlotSelfHeal(db, resRoot.toString());
        testRealCardCollectionInfoOnlySynergyAndStarScale(tmpDir);
      }
      System.out.println("PASS L012DeckPresetAndSynergyTest assertions=" + assertions);
    } finally {
      try (var stream = Files.walk(tmpDir)) {
        stream.sorted((a, b) -> b.compareTo(a)).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static Path prepareResources(Path root) throws Exception {
    Path appleDir = Files.createDirectories(root.resolve("AppleMain"));
    Path dbDir = Files.createDirectories(root.resolve("Common/Database"));
    Files.writeString(
        appleDir.resolve("Cards.xml"),
        """
        <allm>
          <Cards>
            <item>
              <Id value="Card_DPS_1"/>
              <Series value="CrimsonLegion"/>
              <StarScale value="0.1"/>
              <RewardStatus>
                <item><key value="AttackPower"/><value value="100.0"/></item>
              </RewardStatus>
            </item>
            <item>
              <Id value="Card_DPS_2"/>
              <Series value="CrimsonLegion"/>
              <StarScale value="0.1"/>
              <RewardStatus>
                <item><key value="AttackPower"/><value value="120.0"/></item>
              </RewardStatus>
            </item>
            <item>
              <Id value="Card_DPS_3"/>
              <Series value="CrimsonLegion"/>
              <StarScale value="0.1"/>
              <RewardStatus>
                <item><key value="CritRate"/><value value="5.0"/></item>
              </RewardStatus>
            </item>
            <item>
              <Id value="Card_Tank_1"/>
              <Series value="IronBulwark"/>
              <RewardStatus>
                <item><key value="MaxHp"/><value value="500.0"/></item>
              </RewardStatus>
            </item>
            <item>
              <Id value="Card_Tank_2"/>
              <Series value="IronBulwark"/>
              <RewardStatus>
                <item><key value="Defense"/><value value="80.0"/></item>
              </RewardStatus>
            </item>
          </Cards>
          <Synergies>
            <item>
              <Id value="Crimson_3Set"/>
              <Series value="CrimsonLegion"/>
              <RequiredCount value="3"/>
              <RewardStatus>
                <item><key value="AttackPower"/><value value="250.0"/></item>
                <item><key value="CritDamage"/><value value="15.0"/></item>
              </RewardStatus>
            </item>
            <item>
              <Id value="Crimson_3Set_Star2"/>
              <Series value="CrimsonLegion"/>
              <RequiredCount value="3"/>
              <MinStarLevel value="2"/>
              <RewardStatus>
                <item><key value="AttackPower"/><value value="100.0"/></item>
              </RewardStatus>
            </item>
            <item>
              <Id value="Bulwark_2Set"/>
              <Series value="IronBulwark"/>
              <RequiredCount value="2"/>
              <RewardStatus>
                <item><key value="MaxHp"/><value value="400.0"/></item>
                <item><key value="Defense"/><value value="60.0"/></item>
              </RewardStatus>
            </item>
          </Synergies>
        </allm>
        """);
    Files.writeString(
        dbDir.resolve("CardCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="Card_FallbackOnly"/>
            <RewardStatus><item><key value="AttackPower"/><value value="45.0"/></item></RewardStatus>
          </item>
        </Collections></allm>
        """);
    return root;
  }

  private static void seedDatabase(Database db) throws Exception {
    execSql(db, "CREATE TABLE account (id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
    execSql(
        db,
        "CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL,"
            + " name TEXT UNIQUE NOT NULL, level INTEGER NOT NULL DEFAULT 60)");
    execSql(
        db,
        "CREATE TABLE p3_status_revision (character_id INTEGER PRIMARY KEY,"
            + " revision INTEGER NOT NULL DEFAULT 0)");
    execSql(
        db,
        "CREATE TABLE account_login_card (account_id INTEGER NOT NULL, card_id TEXT NOT NULL,"
            + " count INTEGER NOT NULL DEFAULT 0, level INTEGER NOT NULL DEFAULT 0,"
            + " win_count INTEGER NOT NULL DEFAULT 0, draw_count INTEGER NOT NULL DEFAULT 0,"
            + " lose_count INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(account_id,card_id))");
    execSql(db, "CREATE TABLE RandomCardInfo (Id TEXT, Grade TEXT)");
    execSql(db, "INSERT INTO account VALUES (1,'hero_one'),(2,'hero_two')");
    execSql(db, "INSERT INTO game_character VALUES (101,1,'Blader',60),(102,2,'Mage',60)");
    execSql(
        db,
        "INSERT INTO RandomCardInfo VALUES"
            + " ('Card_DPS_1','RARE'),('Card_DPS_2','RARE'),('Card_DPS_3','LEGENDARY'),"
            + " ('Card_Tank_1','HIGH'),('Card_Tank_2','HIGH'),"
            + " ('Card_God_Unowned','MYTH'),('Card_ZeroCount','LOW'),"
            + " ('Card_FallbackOnly','LOW')");
    execSql(
        db,
        "INSERT INTO account_login_card(account_id,card_id,count,level) VALUES"
            + " (1,'Card_DPS_1',3,1),(1,'Card_DPS_2',2,0),(1,'Card_DPS_3',1,0),"
            + " (1,'Card_Tank_1',2,0),(1,'Card_Tank_2',2,0),"
            + " (1,'Card_ZeroCount',0,0),(1,'Card_Fake_Injected',99,5)");
  }

  private static void testReadOnlyBeforeSchemaInit(Database db, String root) throws Exception {
    check(L012CardDeckPresetService.activePreset(db, 1L) == 0, "default active preset is 0");
    check(L012CardDeckPresetService.listPresetSlots(db, 1L, 0).isEmpty(), "empty slots pre-init");
    var emptySyn = L012CardDeckPresetService.evaluateActiveSynergy(db, 1L, root);
    check(emptySyn.totalStats().isEmpty(), "empty synergy pre-init");
    check(
        scalar(
                db,
                "SELECT count(*) FROM sqlite_master WHERE type='table'"
                    + " AND name='l012_card_deck_preset_slot'")
            == 0,
        "read-only routes must not create tables");
  }

  private static void testInv07AndZeroTrustRejections(Database db, String root) throws Exception {
    // INV-07: Card_Fake_Injected is NOT in RandomCardInfo (even though dirty row exists in account_login_card)
    rejects(
        () -> L012CardDeckPresetService.equipSlot(db, 1L, 0, 0, "Card_Fake_Injected", root, 100L),
        "INV-07 reject Card_Fake_Injected");
    // Unowned card (in RandomCardInfo, missing from account_login_card)
    rejects(
        () -> L012CardDeckPresetService.equipSlot(db, 1L, 0, 0, "Card_God_Unowned", root, 101L),
        "reject unowned card");
    // Zero-count card (count == 0)
    rejects(
        () -> L012CardDeckPresetService.equipSlot(db, 1L, 0, 0, "Card_ZeroCount", root, 102L),
        "reject count=0 card");
    // Out-of-bounds slots (-1, 5, 99)
    rejects(
        () -> L012CardDeckPresetService.equipSlot(db, 1L, 0, -1, "Card_DPS_1", root, 103L),
        "reject slot -1");
    rejects(
        () -> L012CardDeckPresetService.equipSlot(db, 1L, 0, 5, "Card_DPS_1", root, 104L),
        "reject slot 5");
    rejects(
        () -> L012CardDeckPresetService.equipSlot(db, 1L, 0, 99, "Card_DPS_1", root, 105L),
        "reject slot 99");
    // Out-of-bounds presets (-1, 5, 99)
    rejects(
        () -> L012CardDeckPresetService.equipSlot(db, 1L, -1, 0, "Card_DPS_1", root, 106L),
        "reject preset -1");
    rejects(
        () -> L012CardDeckPresetService.equipSlot(db, 1L, 5, 0, "Card_DPS_1", root, 107L),
        "reject preset 5");
    rejects(
        () -> L012CardDeckPresetService.equipSlot(db, 1L, 99, 0, "Card_DPS_1", root, 108L),
        "reject preset 99");
    // Blank card & invalid account
    rejects(
        () -> L012CardDeckPresetService.equipSlot(db, 1L, 0, 0, "   ", root, 109L),
        "reject blank cardId");
    rejects(
        () -> L012CardDeckPresetService.equipSlot(db, 0L, 0, 0, "Card_DPS_1", root, 110L),
        "reject accountId=0");

    // Verify zero DB mutation after all rejected attempts (even lazy DDL rolled back)
    check(
        scalar(
                db,
                "SELECT count(*) FROM sqlite_master WHERE type='table'"
                    + " AND name IN ('l012_card_deck_preset_slot','p9_card_deck_slot')")
            == 0,
        "zero DB mutation after all rejected writes");

    // Equip valid card in slot 0, then verify rejected writes leave existing rows untouched
    L012CardDeckPresetService.equipSlot(db, 1L, 0, 0, "Card_DPS_1", root, 120L);
    rejects(
        () -> L012CardDeckPresetService.equipSlot(db, 1L, 0, 1, "Card_DPS_1", root, 121L),
        "reject duplicate unique card in same preset");
    rejects(
        () -> L012CardDeckPresetService.equipSlot(db, 1L, 0, 1, "Card_Fake_Injected", root, 122L),
        "INV-07 reject Card_Fake_Injected after schema init");
    rejects(
        () -> L012CardDeckPresetService.equipSlot(db, 1L, 0, 1, "Card_God_Unowned", root, 123L),
        "reject unowned card after schema init");
    check(
        scalar(db, "SELECT count(*) FROM l012_card_deck_preset_slot WHERE account_id=1") == 1,
        "preset slot count unchanged after duplicate and INV-07 rejections");
    check(
        scalar(db, "SELECT count(*) FROM p9_card_deck_slot WHERE account_id=1") == 1,
        "legacy mirror slot count unchanged after rejections");
  }

  private static void testMultiPresetSwitchAndMirrorAtomicity(Database db, String root)
      throws Exception {
    // Preset 0 already has slot 0 = Card_DPS_1; add Card_DPS_2 in slot 1
    L012CardDeckPresetService.equipSlot(db, 1L, 0, 1, "Card_DPS_2", root, 200L);

    // Preset 1 (inactive): equip Survival set (Card_Tank_1, Card_Tank_2) + shared Card_DPS_1
    L012CardDeckPresetService.equipSlot(db, 1L, 1, 0, "Card_Tank_1", root, 201L);
    L012CardDeckPresetService.equipSlot(db, 1L, 1, 1, "Card_Tank_2", root, 202L);
    L012CardDeckPresetService.equipSlot(db, 1L, 1, 2, "Card_DPS_1", root, 203L);

    // Active preset is still 0, so p9_card_deck_slot should only contain Preset 0's 2 cards
    check(L012CardDeckPresetService.activePreset(db, 1L) == 0, "active preset remains 0");
    var legacySlots0 = Phase9WireCardCollection.listDeckSlots(db, 1L);
    check(legacySlots0.size() == 2, "p9_card_deck_slot mirrors preset 0 size");
    check("Card_DPS_1".equals(legacySlots0.get(0).cardId()), "mirror slot 0 matches preset 0");
    check("Card_DPS_2".equals(legacySlots0.get(1).cardId()), "mirror slot 1 matches preset 0");

    // Atomic rollback test during preset switch
    execSql(
        db,
        "CREATE TRIGGER l012_abort_summary BEFORE INSERT ON p9_card_deck_summary"
            + " BEGIN SELECT RAISE(ABORT,'simulated summary error'); END");
    rejects(
        () -> L012CardDeckPresetService.switchActivePreset(db, 1L, 1, root, 205L),
        "switch rollback on summary failure");
    execSql(db, "DROP TRIGGER l012_abort_summary");
    check(
        L012CardDeckPresetService.activePreset(db, 1L) == 0,
        "active preset rolled back to 0 on failure");
    check(
        Phase9WireCardCollection.listDeckSlots(db, 1L).size() == 2,
        "p9_card_deck_slot rolled back to preset 0 on failure");

    // Switch active preset 0 -> 1 succeeds and mirrors 3 cards + Bulwark_2Set synergy
    var snap1 = L012CardDeckPresetService.switchActivePreset(db, 1L, 1, root, 210L);
    check(snap1.activePreset() == 1, "active preset switched to 1");
    check(snap1.slots().size() == 3, "preset 1 has 3 slots");
    var legacySlots1 = Phase9WireCardCollection.listDeckSlots(db, 1L);
    check(legacySlots1.size() == 3, "p9_card_deck_slot mirrors preset 1 size");
    check("Card_Tank_1".equals(legacySlots1.get(0).cardId()), "mirror slot 0 is Card_Tank_1");
    check("Card_Tank_2".equals(legacySlots1.get(1).cardId()), "mirror slot 1 is Card_Tank_2");
    check("Card_DPS_1".equals(legacySlots1.get(2).cardId()), "mirror slot 2 is Card_DPS_1");

    // Passive cache refreshed: MaxHp = 500 + 400(synergy) = 900, Defense = 80 + 60(synergy) = 140
    // AttackPower = 100 * (1 + 1*0.1) = 110
    Map<String, Double> bonuses1 = CollectionPassiveService.bonuses(db, root, 101L);
    checkClose(bonuses1.getOrDefault("MaxHp", 0.0), 900.0, "preset 1 MaxHp with Bulwark_2Set");
    checkClose(bonuses1.getOrDefault("Defense", 0.0), 140.0, "preset 1 Defense with Bulwark_2Set");
    checkClose(bonuses1.getOrDefault("AttackPower", 0.0), 110.0, "preset 1 star-scaled AttackPower");

    // Out-of-bounds switch rejected
    rejects(
        () -> L012CardDeckPresetService.switchActivePreset(db, 1L, 5, root, 211L),
        "reject out-of-bounds switch preset 5");

    // Switch back 1 -> 0
    var snap0 = L012CardDeckPresetService.switchActivePreset(db, 1L, 0, root, 220L);
    check(snap0.activePreset() == 0, "active preset switched back to 0");
    check(
        Phase9WireCardCollection.listDeckSlots(db, 1L).size() == 2,
        "p9_card_deck_slot restored to preset 0");
  }

  private static void testSynergyActivationAndFallback(Database db, String root) throws Exception {
    // Currently active preset 0 has 2 CrimsonLegion cards -> below threshold 3
    var before = L012CardDeckPresetService.evaluateActiveSynergy(db, 1L, root);
    check(before.activatedSynergies().isEmpty(), "no synergy at 2/3 CrimsonLegion cards");
    // Card_DPS_1 (level 1 -> 110) + Card_DPS_2 (level 0 -> 120) = 230
    checkClose(before.totalStats().getOrDefault("AttackPower", 0.0), 230.0, "2-card AttackPower");

    // Equip 3rd CrimsonLegion card -> activates Crimson_3Set (+250 AttackPower, +15 CritDamage)
    L012CardDeckPresetService.equipSlot(db, 1L, 0, 2, "Card_DPS_3", root, 300L);
    var active3 = L012CardDeckPresetService.evaluateActiveSynergy(db, 1L, root);
    check(active3.activatedSynergies().size() == 1, "Crimson_3Set activated at 3/3 cards");
    check(
        "Crimson_3Set".equals(active3.activatedSynergies().get(0).ruleId()),
        "activated rule is Crimson_3Set");
    checkClose(
        active3.totalStats().getOrDefault("AttackPower", 0.0),
        480.0,
        "3-card AttackPower with Crimson_3Set");
    checkClose(
        active3.totalStats().getOrDefault("CritDamage", 0.0),
        15.0,
        "3-card CritDamage with Crimson_3Set");
    checkClose(active3.totalStats().getOrDefault("CritRate", 0.0), 5.0, "Card_DPS_3 CritRate");

    // Verify CollectionPassiveService reflects the synergy immediately
    Map<String, Double> passive3 = CollectionPassiveService.bonuses(db, root, 101L);
    checkClose(passive3.getOrDefault("AttackPower", 0.0), 480.0, "passive AttackPower w/ synergy");
    checkClose(passive3.getOrDefault("CritDamage", 0.0), 15.0, "passive CritDamage w/ synergy");

    // Star-level gated synergy (Crimson_3Set_Star2 requires all 3 cards >= level 2)
    execSql(
        db,
        "UPDATE account_login_card SET level=2 WHERE account_id=1"
            + " AND card_id IN ('Card_DPS_1','Card_DPS_2','Card_DPS_3')");
    var starSyn = L012CardDeckPresetService.evaluateActiveSynergy(db, 1L, root);
    check(starSyn.activatedSynergies().size() == 2, "both base and star2 synergies activated");
    // Single: 100*1.2 + 120*1.2 = 264; Synergies: 250 + 100 = 350 -> total 614
    checkClose(
        starSyn.totalStats().getOrDefault("AttackPower", 0.0),
        614.0,
        "star2 scaled AttackPower + both synergies");

    // Unequip 1 key card -> synergies immediately drop back to 0
    L012CardDeckPresetService.unequipSlot(db, 1L, 0, 2, root, 310L);
    var afterDrop = L012CardDeckPresetService.evaluateActiveSynergy(db, 1L, root);
    check(afterDrop.activatedSynergies().isEmpty(), "synergy dropped after unequipping key card");
    checkClose(
        afterDrop.totalStats().getOrDefault("AttackPower", 0.0),
        264.0,
        "AttackPower reverted to single-card only");
    checkClose(
        afterDrop.totalStats().getOrDefault("CritDamage", 0.0),
        0.0,
        "CritDamage synergy removed");
    Map<String, Double> passiveAfterDrop = CollectionPassiveService.bonuses(db, root, 101L);
    checkClose(
        passiveAfterDrop.getOrDefault("AttackPower", 0.0),
        264.0,
        "CollectionPassiveService dropped synergy immediately");
    checkClose(
        passiveAfterDrop.getOrDefault("CritDamage", 0.0),
        0.0,
        "CollectionPassiveService removed CritDamage");
  }

  private static void testAutoBattle0x034BOwnershipGuard(Database db, Path tmpDir)
      throws Exception {
    // Unowned god card (in RandomCardInfo, not in account_login_card) -> BusinessRejectionException
    rejectsBusiness(
        () -> L012AutoBattleOwnershipGuard.verifySelectionAllowed(db, 1L, "Card_God_Unowned"),
        "0x034B reject unowned god card");
    // Zero-count card -> BusinessRejectionException
    rejectsBusiness(
        () -> L012AutoBattleOwnershipGuard.verifySelectionAllowed(db, 1L, "Card_ZeroCount"),
        "0x034B reject count=0 card");
    // Fake card not in RandomCardInfo (even with dirty account_login_card row) -> BusinessRejectionException
    rejectsBusiness(
        () -> L012AutoBattleOwnershipGuard.verifySelectionAllowed(db, 1L, "Card_Fake_Injected"),
        "0x034B reject non-whitelisted fake card");
    // Owned card on another account (account 2 does not own Card_DPS_1) -> BusinessRejectionException
    rejectsBusiness(
        () -> L012AutoBattleOwnershipGuard.verifySelectionAllowed(db, 2L, "Card_DPS_1"),
        "0x034B reject card owned only by another account");

    // Owned & whitelisted card -> allowed
    L012AutoBattleOwnershipGuard.verifySelectionAllowed(db, 1L, "Card_DPS_1");
    L012AutoBattleOwnershipGuard.verifySelectionAllowed(db, 1L, "Card_Tank_1");
    assertions += 2;

    // Removing (adding=false) does not block cleanup
    L012AutoBattleOwnershipGuard.verifySelectionAllowed(db, 1L, "Card_ZeroCount", false);
    assertions++;

    // AutoBattleInfo.xml catalog + RoomSql overload compatibility
    Path autoRes = tmpDir.resolve("auto-battle-res");
    Path autoDbDir = Files.createDirectories(autoRes.resolve("Common/Database"));
    Files.writeString(
        autoDbDir.resolve("AutoBattleInfo.xml"),
        """
        <allm><AutoBattleInfo>
          <Cards>
            <item><key value="Card_DPS_1"/><value><BattleCost value="1"/><NpcId value="N1"/><AttackType value="MELEE"/></value></item>
            <item><key value="Card_Tank_1"/><value><BattleCost value="2"/><NpcId value="N2"/><AttackType value="MELEE"/></value></item>
          </Cards>
        </AutoBattleInfo></allm>
        """);
    L012AutoBattleOwnershipGuard.clearCache();

    // Batch verification & RoomSql holder verification inside transaction connection
    try (Connection conn = db.open()) {
      L012AutoBattleOwnershipGuard.verifyOwnedCards(
          conn, 1L, List.of("Card_DPS_1", "Card_DPS_2", "Card_Tank_1"));
      assertions++;
      rejectsBusiness(
          () ->
              L012AutoBattleOwnershipGuard.verifyOwnedCards(
                  conn, 1L, List.of("Card_DPS_1", "Card_God_Unowned")),
          "0x034B batch reject when any card is unowned");

      Class<?> roomSqlClass = Class.forName("org.jfzr.pvp.arena.autobattle.RoomSql");
      var roomSqlCtor = roomSqlClass.getDeclaredConstructor(Connection.class);
      roomSqlCtor.setAccessible(true);
      Object roomSql = roomSqlCtor.newInstance(conn);

      var autoPool = List.of("Card_DPS_1", "Card_Tank_1");
      L012AutoBattleOwnershipGuard.verifySelectionAllowed(roomSql, 1L, "Card_DPS_1", true, autoPool);
      L012AutoBattleOwnershipGuard.verifyOwnedCards(roomSql, 1L, autoPool, autoPool);
      L012AutoBattleOwnershipGuard.verifySelectionAllowedWithResourceRoot(
          roomSql, 1L, "Card_Tank_1", true, autoRes.toString());
      assertions += 3;

      rejectsBusiness(
          () ->
              L012AutoBattleOwnershipGuard.verifySelectionAllowed(
                  roomSql, 1L, "Card_DPS_2", true, autoPool),
          "0x034B RoomSql reject card outside AutoBattleRules pool");
      rejectsBusiness(
          () ->
              L012AutoBattleOwnershipGuard.verifySelectionAllowedWithResourceRoot(
                  roomSql, 1L, "Card_DPS_2", true, autoRes.toString()),
          "0x034B AutoBattleInfo.xml reject card outside xml pool");
      rejectsBusiness(
          () ->
              L012AutoBattleOwnershipGuard.verifySelectionAllowed(
                  roomSql, 2L, "Card_DPS_1", true, autoPool),
          "0x034B RoomSql reject unowned card with BusinessRejectionException");
    }
  }

  private static void testFullPresetInv06AndDanglingSlotSelfHeal(Database db, String root)
      throws Exception {
    execSql(
        db,
        "CREATE TABLE IF NOT EXISTS account_login_profile ("
            + "account_id INTEGER PRIMARY KEY,"
            + "card_collection_point INTEGER NOT NULL DEFAULT 0,"
            + "card_collection_gold_point INTEGER NOT NULL DEFAULT 0,"
            + "card_collection_myth_point INTEGER NOT NULL DEFAULT 0)");
    execSql(
        db,
        "INSERT OR REPLACE INTO account_login_card(account_id,card_id,count,level)"
            + " VALUES(1,'Card_FallbackOnly',1,2)");
    // Active preset is 0; equip Card_FallbackOnly in inactive Preset 1 slot 3
    L012CardDeckPresetService.equipSlot(db, 1L, 1, 3, "Card_FallbackOnly", root, 400L);
    check(L012CardDeckPresetService.activePreset(db, 1L) == 0, "active preset is 0 before test");

    // Economy guard disassemble must protect Preset 1 card & enforce INV-06 (count > n, no DELETE)
    L012CardEconomyGuard economyGuard = L012CardEconomyGuard.defaultGuard();
    rejects(
        () -> economyGuard.disassembleCard(db, 1L, "Card_FallbackOnly", 1),
        "INV-06 full-preset protection rejects disassembling last copy in inactive Preset 1");
    check(
        scalar(
                db,
                "SELECT count FROM account_login_card"
                    + " WHERE account_id=1 AND card_id='Card_FallbackOnly'")
            == 1,
        "Card_FallbackOnly count remains 1 after rejected disassemble");

    // Inject historical dangling slots into Preset 1 (unowned + zero-count)
    execSql(
        db,
        "INSERT OR REPLACE INTO l012_card_deck_preset_slot"
            + "(account_id,preset_index,slot_index,card_id,updated_at)"
            + " VALUES(1,1,4,'Card_God_Unowned',401)");
    execSql(
        db,
        "UPDATE account_login_card SET count=0 WHERE account_id=1 AND card_id='Card_Tank_2'");

    // Read-only listPresetSlots hides dangling slots without throwing or writing
    var visibleBeforeSwitch = L012CardDeckPresetService.listPresetSlots(db, 1L, 1);
    check(visibleBeforeSwitch.size() == 3, "listPresetSlots filters out 2 dangling slots");
    check(
        scalar(
                db,
                "SELECT count(*) FROM l012_card_deck_preset_slot"
                    + " WHERE account_id=1 AND preset_index=1")
            == 5,
        "read-only listPresetSlots does not mutate DB");

    // switchActivePreset(1) self-heals by deterministically pruning dangling slots instead of locking
    var healed = L012CardDeckPresetService.switchActivePreset(db, 1L, 1, root, 410L);
    check(healed.activePreset() == 1, "switchActivePreset(1) succeeds after self-healing");
    check(healed.slots().size() == 3, "healed Preset 1 retains 3 valid owned cards");
    check(
        scalar(
                db,
                "SELECT count(*) FROM l012_card_deck_preset_slot"
                    + " WHERE account_id=1 AND preset_index=1")
            == 3,
        "dangling slots pruned deterministically from l012_card_deck_preset_slot");
    check(
        Phase9WireCardCollection.listDeckSlots(db, 1L).size() == 3,
        "p9_card_deck_slot mirrors 3 healed cards");
  }

  private static void testRealCardCollectionInfoOnlySynergyAndStarScale(Path tmpDir)
      throws Exception {
    // Case 1: Only real CardCollectionInfo_CN.xml with flat <Collections><item><Id/><RewardStatus>
    Path flatRes = tmpDir.resolve("real-flat-res");
    Path flatDbDir = Files.createDirectories(flatRes.resolve("Common/Database"));
    Files.writeString(
        flatDbDir.resolve("CardCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="Card_Real_A"/>
            <RewardStatus><item><key value="AttackPower"/><value value="100.0"/></item></RewardStatus>
          </item>
          <item><Id value="Card_Real_B"/>
            <RewardStatus><item><key value="AttackPower"/><value value="200.0"/></item></RewardStatus>
          </item>
        </Collections></allm>
        """);
    L012CardSynergyCalculator.clearCache();
    var flatResCalc =
        L012CardSynergyCalculator.calculate(
            flatRes.toString(),
            List.of(
                new L012CardSynergyCalculator.EquippedCard("Card_Real_A", 2),
                new L012CardSynergyCalculator.EquippedCard("Card_Real_B", 0)));
    // Single: 100*(1+2*0.1)=120 + 200*1.0=200 => 320; Fallback 2-card synergy: 5% of (100+200) = 15
    checkClose(
        flatResCalc.singleCardStats().getOrDefault("AttackPower", 0.0),
        320.0,
        "real CardCollectionInfo_CN.xml applies default star scaling");
    check(
        !flatResCalc.activatedSynergies().isEmpty(),
        "real CardCollectionInfo_CN.xml activates default fallback synergy for 2+ cards");
    checkClose(
        flatResCalc.synergyStats().getOrDefault("AttackPower", 0.0),
        15.0,
        "real CardCollectionInfo_CN.xml non-zero fallback synergy");
    checkClose(
        flatResCalc.totalStats().getOrDefault("AttackPower", 0.0),
        335.0,
        "real CardCollectionInfo_CN.xml total = single + fallback synergy");

    // Verify L012CardEconomyGuard.fromResourceRoot works with real CardCollectionInfo_CN.xml
    var guard = L012CardEconomyGuard.fromResourceRoot(flatRes);
    check(guard.ruleForGrade("MYTH").makeCost() == 3, "default grade rules preserved on real XML");

    // Case 2: Real CardCollectionInfo_CN.xml with <TargetItemIds> collection set entry
    Path setRes = tmpDir.resolve("real-set-res");
    Path setDbDir = Files.createDirectories(setRes.resolve("Common/Database"));
    Files.writeString(
        setDbDir.resolve("CardCollectionInfo_CN.xml"),
        """
        <allm><Collections>
          <item><Id value="Card_Set_1"/>
            <RewardStatus><item><key value="AttackPower"/><value value="100.0"/></item></RewardStatus>
          </item>
          <item><Id value="Card_Set_2"/>
            <RewardStatus><item><key value="MaxHp"/><value value="300.0"/></item></RewardStatus>
          </item>
          <item><Id value="Col_Pair_Set"/>
            <TargetItemIds><item value="Card_Set_1"/><item value="Card_Set_2"/></TargetItemIds>
            <RewardStatus><item><key value="CritDamage"/><value value="20.0"/></item></RewardStatus>
          </item>
        </Collections></allm>
        """);
    var setCalc =
        L012CardSynergyCalculator.calculate(
            setRes.toString(),
            List.of(
                new L012CardSynergyCalculator.EquippedCard("Card_Set_1", 1),
                new L012CardSynergyCalculator.EquippedCard("Card_Set_2", 0)));
    check(setCalc.activatedSynergies().size() == 1, "TargetItemIds collection synergy activated");
    checkClose(
        setCalc.totalStats().getOrDefault("AttackPower", 0.0),
        110.0,
        "Card_Set_1 star-scaled AttackPower");
    checkClose(
        setCalc.totalStats().getOrDefault("CritDamage", 0.0),
        20.0,
        "Col_Pair_Set exact RewardStatus CritDamage");
  }
}
