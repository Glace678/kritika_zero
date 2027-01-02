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
import org.jfzr.expansion.l012.L012AutoBattleOwnershipGuard;
import org.jfzr.expansion.l012.L012CardDeckPresetService;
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
    } catch (IllegalArgumentException | IllegalStateException | java.sql.SQLException expected) {
      assertions++;
      return;
    } catch (Exception unexpected) {
      throw new AssertionError("Unexpected exception for " + msg + ": " + unexpected, unexpected);
    }
    throw new AssertionError("Should reject: " + msg);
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
        testAutoBattle0x034BOwnershipGuard(db);
        testLegacyDeckMigrationToPresetZero(db, resRoot.toString());
        testDelistedCardExcludedFromMirrorAndSynergy(db, resRoot.toString());
        testStatCancellationRemovesZeroKey(tmpDir);
        testCorruptedXmlDoesNotPoisonCatalogCache(tmpDir);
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

  private static void testAutoBattle0x034BOwnershipGuard(Database db) throws Exception {
    // Unowned god card (in RandomCardInfo, not in account_login_card) -> 100% rejected
    rejects(
        () -> L012AutoBattleOwnershipGuard.verifySelectionAllowed(db, 1L, "Card_God_Unowned"),
        "0x034B reject unowned god card");
    // Zero-count card -> 100% rejected
    rejects(
        () -> L012AutoBattleOwnershipGuard.verifySelectionAllowed(db, 1L, "Card_ZeroCount"),
        "0x034B reject count=0 card");
    // Fake card not in RandomCardInfo (even with dirty account_login_card row) -> 100% rejected
    rejects(
        () -> L012AutoBattleOwnershipGuard.verifySelectionAllowed(db, 1L, "Card_Fake_Injected"),
        "0x034B reject non-whitelisted fake card");
    // Owned card on another account (account 2 does not own Card_DPS_1) -> 100% rejected
    rejects(
        () -> L012AutoBattleOwnershipGuard.verifySelectionAllowed(db, 2L, "Card_DPS_1"),
        "0x034B reject card owned only by another account");

    // Owned & whitelisted card -> allowed
    L012AutoBattleOwnershipGuard.verifySelectionAllowed(db, 1L, "Card_DPS_1");
    L012AutoBattleOwnershipGuard.verifySelectionAllowed(db, 1L, "Card_Tank_1");
    assertions += 2;

    // Removing (adding=false) does not block cleanup
    L012AutoBattleOwnershipGuard.verifySelectionAllowed(db, 1L, "Card_ZeroCount", false);
    assertions++;

    // Batch verification inside transaction connection
    try (Connection conn = db.open()) {
      L012AutoBattleOwnershipGuard.verifyOwnedCards(
          conn, 1L, List.of("Card_DPS_1", "Card_DPS_2", "Card_Tank_1"));
      assertions++;
      rejects(
          () ->
              L012AutoBattleOwnershipGuard.verifyOwnedCards(
                  conn, 1L, List.of("Card_DPS_1", "Card_God_Unowned")),
          "0x034B batch reject when any card is unowned");
    }
  }

  private static void testLegacyDeckMigrationToPresetZero(Database db, String root)
      throws Exception {
    execSql(
        db,
        "INSERT INTO account VALUES (3,'hero_three'),(4,'hero_four')");
    execSql(
        db,
        "INSERT INTO game_character VALUES (103,3,'Rogue',60),(104,4,'Warrior',60)");
    execSql(
        db,
        "INSERT INTO account_login_card(account_id,card_id,count,level) VALUES"
            + " (2,'Card_DPS_1',2,1),(2,'Card_DPS_2',2,0),(2,'Card_DPS_3',1,0),"
            + " (2,'Card_Tank_1',1,0),(2,'Card_ZeroCount',0,0),(2,'Card_Fake_Injected',5,0),"
            + " (3,'Card_DPS_1',1,0),(3,'Card_DPS_2',1,0),(3,'Card_Tank_1',1,0),"
            + " (4,'Card_DPS_1',1,0),(4,'Card_DPS_2',1,0)");
    // Account 2: legacy deck has 2 valid cards + 1 non-whitelisted + 1 zero-count card
    execSql(
        db,
        "INSERT INTO p9_card_deck_slot(account_id,slot_index,card_id,updated_at) VALUES"
            + " (2,0,'Card_DPS_1',50),(2,1,'Card_DPS_2',50),"
            + " (2,3,'Card_Fake_Injected',50),(2,4,'Card_ZeroCount',50)");
    L012CardDeckPresetService.equipSlot(db, 2L, 0, 2, "Card_DPS_3", root, 400L);
    var acc2Preset0 = L012CardDeckPresetService.listPresetSlots(db, 2L, 0);
    check(acc2Preset0.size() == 3, "legacy valid slots preserved and illegal rows skipped");
    check("Card_DPS_1".equals(acc2Preset0.get(0).cardId()), "migrated slot 0 preserved");
    check("Card_DPS_2".equals(acc2Preset0.get(1).cardId()), "migrated slot 1 preserved");
    check("Card_DPS_3".equals(acc2Preset0.get(2).cardId()), "new slot 2 equipped");
    var acc2Legacy = Phase9WireCardCollection.listDeckSlots(db, 2L);
    check(acc2Legacy.size() == 3, "p9_card_deck_slot mirrors migrated + new slots");

    // Account 3: first equipSlot overwrites an existing legacy slot 0 while keeping legacy slot 1
    execSql(
        db,
        "INSERT INTO p9_card_deck_slot(account_id,slot_index,card_id,updated_at) VALUES"
            + " (3,0,'Card_DPS_1',50),(3,1,'Card_DPS_2',50)");
    L012CardDeckPresetService.equipSlot(db, 3L, 0, 0, "Card_Tank_1", root, 401L);
    var acc3Preset0 = L012CardDeckPresetService.listPresetSlots(db, 3L, 0);
    check(acc3Preset0.size() == 2, "overwrite migrated slot 0 keeps legacy slot 1");
    check("Card_Tank_1".equals(acc3Preset0.get(0).cardId()), "slot 0 overwritten with Card_Tank_1");
    check("Card_DPS_2".equals(acc3Preset0.get(1).cardId()), "slot 1 preserved as Card_DPS_2");

    // Account 4: first unequipSlot migrates legacy deck then removes only target slot
    execSql(
        db,
        "INSERT INTO p9_card_deck_slot(account_id,slot_index,card_id,updated_at) VALUES"
            + " (4,0,'Card_DPS_1',50),(4,1,'Card_DPS_2',50)");
    L012CardDeckPresetService.unequipSlot(db, 4L, 0, 0, root, 402L);
    var acc4Preset0 = L012CardDeckPresetService.listPresetSlots(db, 4L, 0);
    check(acc4Preset0.size() == 1, "unequip on migrated legacy deck leaves remaining slot");
    check("Card_DPS_2".equals(acc4Preset0.get(0).cardId()), "remaining legacy slot 1 preserved");
    var acc4Legacy = Phase9WireCardCollection.listDeckSlots(db, 4L);
    check(acc4Legacy.size() == 1, "p9_card_deck_slot retains remaining legacy slot after unequip");
  }

  private static void testDelistedCardExcludedFromMirrorAndSynergy(Database db, String root)
      throws Exception {
    // Account 2 currently has Card_DPS_1, Card_DPS_2, Card_DPS_3 (Crimson_3Set active)
    var beforeDelist = L012CardDeckPresetService.evaluateActiveSynergy(db, 2L, root);
    check(beforeDelist.activatedSynergies().size() == 1, "Crimson_3Set active before delisting");

    // Delist Card_DPS_3 from RandomCardInfo
    execSql(db, "DELETE FROM RandomCardInfo WHERE Id='Card_DPS_3'");
    try {
      var slotsAfterDelist = L012CardDeckPresetService.listPresetSlots(db, 2L, 0);
      check(slotsAfterDelist.size() == 2, "delisted card excluded from listPresetSlots");
      var synAfterDelist = L012CardDeckPresetService.evaluateActiveSynergy(db, 2L, root);
      check(synAfterDelist.activatedSynergies().isEmpty(), "delisted card excluded from synergy");

      // Equip another valid card in slot 3 -> triggers mirrorActivePresetInTxn
      L012CardDeckPresetService.equipSlot(db, 2L, 0, 3, "Card_Tank_1", root, 410L);
      var mirrored = Phase9WireCardCollection.listDeckSlots(db, 2L);
      check(mirrored.size() == 3, "delisted card not mirrored to p9_card_deck_slot");
      check(
          mirrored.stream().noneMatch(s -> "Card_DPS_3".equals(s.cardId())),
          "p9_card_deck_slot does not contain delisted Card_DPS_3");
    } finally {
      execSql(db, "INSERT INTO RandomCardInfo VALUES ('Card_DPS_3','LEGENDARY')");
    }
  }

  private static void testStatCancellationRemovesZeroKey(Path tmpDir) throws Exception {
    Path cancelRoot = Files.createDirectories(tmpDir.resolve("res-cancel"));
    Path appleDir = Files.createDirectories(cancelRoot.resolve("AppleMain"));
    Files.writeString(
        appleDir.resolve("Cards.xml"),
        """
        <allm>
          <Cards>
            <item>
              <Id value="Card_Pos"/>
              <Series value="CancelSet"/>
              <RewardStatus>
                <item><key value="AttackPower"/><value value="100.0"/></item>
                <item><key value="CritRate"/><value value="10.0"/></item>
                <item><key value="Defense"/><value value="50.0"/></item>
                <item><key value="Defense"/><value value="-50.0"/></item>
              </RewardStatus>
            </item>
            <item>
              <Id value="Card_Neg"/>
              <Series value="CancelSet"/>
              <RewardStatus>
                <item><key value="AttackPower"/><value value="-100.0"/></item>
              </RewardStatus>
            </item>
          </Cards>
          <Synergies>
            <item>
              <Id value="Cancel_2Set"/>
              <Series value="CancelSet"/>
              <RequiredCount value="2"/>
              <RewardStatus>
                <item><key value="CritRate"/><value value="-10.0"/></item>
              </RewardStatus>
            </item>
          </Synergies>
        </allm>
        """);
    var result =
        L012CardSynergyCalculator.calculate(
            cancelRoot.toString(),
            List.of(
                new L012CardSynergyCalculator.EquippedCard("Card_Pos", 0),
                new L012CardSynergyCalculator.EquippedCard("Card_Neg", 0)));
    check(
        !result.singleCardStats().containsKey("AttackPower"),
        "mergeFinite removes AttackPower when +100.0 + (-100.0) == 0.0");
    check(
        !result.singleCardStats().containsKey("Defense"),
        "appendStatusPair removes Defense when +50.0 + (-50.0) == 0.0");
    check(
        !result.totalStats().containsKey("AttackPower"),
        "totalStats does not retain zero AttackPower key");
    check(
        !result.totalStats().containsKey("CritRate"),
        "totalStats removes CritRate when single +10.0 + synergy -10.0 == 0.0");
  }

  private static void testCorruptedXmlDoesNotPoisonCatalogCache(Path tmpDir) throws Exception {
    Path brokenRoot = Files.createDirectories(tmpDir.resolve("res-corrupt"));
    Path appleDir = Files.createDirectories(brokenRoot.resolve("AppleMain"));
    Path cardsXml = appleDir.resolve("Cards.xml");
    // Step 1: Write malformed XML (truncated) -> degraded empty result, NOT cached
    Files.writeString(
        cardsXml,
        "<allm><Cards><item><Id value=\"Card_Rec_1\"/><RewardStatus><item>"
            + "<key value=\"AttackPower\"/><value value=\"200.0\"/>");
    var brokenRes =
        L012CardSynergyCalculator.calculate(
            brokenRoot.toString(),
            List.of(new L012CardSynergyCalculator.EquippedCard("Card_Rec_1", 0)));
    check(brokenRes.totalStats().isEmpty(), "corrupted XML returns degraded empty stats");

    // Step 2: Write partially-parseable XML (item 1 valid, item 2 invalid number) -> atomic discard
    Files.writeString(
        cardsXml,
        """
        <allm><Cards>
          <item>
            <Id value="Card_Rec_1"/>
            <RewardStatus><item><key value="AttackPower"/><value value="200.0"/></item></RewardStatus>
          </item>
          <item>
            <Id value="Card_Rec_2"/>
            <StarScale value="NOT_A_NUMBER"/>
          </item>
        </Cards></allm>
        """);
    var partialRes =
        L012CardSynergyCalculator.calculate(
            brokenRoot.toString(),
            List.of(new L012CardSynergyCalculator.EquippedCard("Card_Rec_1", 0)));
    check(
        partialRes.totalStats().isEmpty(),
        "mid-parse failure discards partial cards and does not cache");

    // Step 3: Repair Cards.xml on disk -> auto-recovers WITHOUT calling clearCache()
    Files.writeString(
        cardsXml,
        """
        <allm>
          <Cards>
            <item>
              <Id value="Card_Rec_1"/>
              <Series value="Phoenix"/>
              <RewardStatus>
                <item><key value="AttackPower"/><value value="200.0"/></item>
              </RewardStatus>
            </item>
            <item>
              <Id value="Card_Rec_2"/>
              <Series value="Phoenix"/>
              <RewardStatus>
                <item><key value="Defense"/><value value="40.0"/></item>
              </RewardStatus>
            </item>
          </Cards>
          <Synergies>
            <item>
              <Id value="Phoenix_2Set"/>
              <Series value="Phoenix"/>
              <RequiredCount value="2"/>
              <RewardStatus>
                <item><key value="MaxHp"/><value value="300.0"/></item>
              </RewardStatus>
            </item>
          </Synergies>
        </allm>
        """);
    var recovered =
        L012CardSynergyCalculator.calculate(
            brokenRoot.toString(),
            List.of(
                new L012CardSynergyCalculator.EquippedCard("Card_Rec_1", 0),
                new L012CardSynergyCalculator.EquippedCard("Card_Rec_2", 0)));
    check(recovered.activatedSynergies().size() == 1, "repaired XML recovers synergy auto-cache");
    checkClose(
        recovered.totalStats().getOrDefault("AttackPower", 0.0),
        200.0,
        "repaired XML recovers AttackPower");
    checkClose(
        recovered.totalStats().getOrDefault("MaxHp", 0.0),
        300.0,
        "repaired XML recovers Phoenix_2Set MaxHp");
  }
}
