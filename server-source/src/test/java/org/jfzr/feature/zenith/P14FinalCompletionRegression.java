/*
 * 【模块职责】基于本地真实 XML、16 语种文件与隔离临时 SQLite 库验证圣柱 XXI、XVI 与多语言热载。
 * 【上游入口与下游输出】独立 main 入口运行全部断言，退出码 0 代表全部实测通过。
 * 【线程模型与不变量】只写临时目录隔离库，绝不触碰线上 data/jfzr.db 或修改原始资源文件。
 * 【安全修改指南（供人类与轻量 AI 阅读）】新增圣柱收尾模块须在此同步添加真数据正反例校验。
 */
package org.jfzr.feature.zenith;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.List;
import org.jfzr.data.Locale;
import org.jfzr.feature.SoloRaidDirector;

public final class P14FinalCompletionRegression {
  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError("FAIL: " + msg);
    }
  }

  public static void main(String[] args) throws Exception {
    Path resourceRoot = Path.of(args.length > 0 ? args[0] : "e:\\疾风之刃\\Resource");
    testCrossLevelBalance(resourceRoot);
    testBossAvatar(resourceRoot);
    Path tempDb = Files.createTempFile("p14_final_reg_", ".db");
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite:" + tempDb.toAbsolutePath())) {
      testReturneeWishlist(resourceRoot, conn);
      testAltSquadAndMagnet(conn);
    } finally {
      Files.deleteIfExists(tempDb);
    }
    testMultiLocaleHotReload(resourceRoot);
    System.out.println("ALL P14 FINAL COMPLETION REGRESSION CHECKS PASSED (5/5)!");
  }

  private static void testCrossLevelBalance(Path resourceRoot) throws Exception {
    var engine = CrossLevelBalanceEngine.loadFromResourceRoot(resourceRoot);
    check(engine.levelCount() == 61, "Expected 61 curves in StageCorrectSettingInfo.xml");
    var scaled = engine.scaleMember(1001L, 15, 70, 500.0, 200.0, 4000.0, 1500.0, 100.0, 1.0, 1.0);
    check(scaled.dropProtected(), "Lv15->Lv70 must enable drop protection");
    check(scaled.attackPower() > 0.0 && Double.isFinite(scaled.attackPower()), "Valid scaled attack");
    check(scaled.contributionWeight() >= 0.35 && scaled.contributionWeight() <= 1.50, "Bounded weight");
  }

  private static void testBossAvatar(Path resourceRoot) throws Exception {
    var svc = BossAvatarEncounterService.loadFromResourceRoot(resourceRoot);
    check(svc.encounterIds().contains("Rg08_Ed_RolePlay"), "Expected Rg08_Ed_RolePlay in RoleCombatInfo");
    var s = svc.startEncounter("sess-1", "Rg08_Ed_RolePlay", 9001L, 4, 1_000_000.0);
    check(s.maxHp() > 2_500_000.0 && s.active() && !s.enraged(), "Scaled 4-challenger boss HP");
    s = svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", 1000L, 5000L);
    boolean cdRejected = false;
    try {
      svc.castAvatarSkill(s, "ROLE_ATTACKER_NEAR", 2000L, 5000L);
    } catch (IllegalStateException expected) {
      cdRejected = true;
    }
    check(cdRejected, "Cooldown must reject premature boss skill cast");
    s = svc.applyDamage(s, 1_900_000.0, s.superArmor() + 10.0);
    check(s.enraged() && s.superArmor() == 0.0, "Boss must enrage below 40% HP and break Super Armor");
    s = svc.endEncounter(s);
    check(!s.active() && s.currentHp() == 0.0, "Boss encounter cleanly rolled back");
  }

  private static void testReturneeWishlist(Path resourceRoot, Connection conn) throws Exception {
    var svc = ReturneeWishlistService.loadFromResourceRoot(resourceRoot);
    check(svc.policy().enabled() && svc.policy().extraRewardBoxes() == 2, "Real ReturneeInfo policy");
    check(svc.evaluateGrade(30) != null, "30-day returnee must qualify for grade");
    svc.setWishlist(conn, 1001L, "Equip_Myth_Blade_01", 4, 100L);
    var st = svc.recordStageClear(conn, 1001L, true, 200L);
    check(st.clears() == 2 && !st.guaranteedReady(), "Returnee gets +2 progress");
    st = svc.recordStageClear(conn, 1001L, true, 300L);
    check(st.clears() == 4 && st.guaranteedReady(), "Pity ready at 4");
    String reward = svc.claimGuaranteedItem(conn, 1001L, 400L);
    check("Equip_Myth_Blade_01".equals(reward), "Exact wishlist item granted");
    check(svc.readStatus(conn, 1001L).clears() == 0, "Pity reset after claim");
  }

  private static void testAltSquadAndMagnet(Connection conn) throws Exception {
    try (var st = conn.createStatement()) {
      st.execute("CREATE TABLE game_character (id INTEGER PRIMARY KEY, account_id INTEGER, name TEXT, level INTEGER, class_type INTEGER)");
      st.execute("INSERT INTO game_character VALUES (1,10,'Leader',70,1),(2,10,'AltA',70,2),(3,10,'AltB',68,3),(4,10,'AltC',65,4),(9,99,'Stranger',70,1)");
    }
    var svc = new AltSquadCompanionService();
    var roles = List.of(
        AltSquadCompanionService.TacticalRole.ROLE_ATTACKER_NEAR,
        AltSquadCompanionService.TacticalRole.ROLE_DEFENDER_NEAR,
        AltSquadCompanionService.TacticalRole.ROLE_SUPPORTER);
    var squad = svc.saveSquad(conn, 10L, 1L, List.of(2L, 3L, 4L), roles);
    check(squad.size() == 3 && svc.loadSquad(conn, 10L, 1L).size() == 3, "Saved & loaded 3 same-account alts");
    boolean foreignRejected = false;
    try {
      svc.saveSquad(conn, 10L, 1L, List.of(9L), List.of(AltSquadCompanionService.TacticalRole.ROLE_ATTACKER_FAR));
    } catch (IllegalArgumentException expected) {
      foreignRejected = true;
    }
    check(foreignRejected, "Cross-account companion must be rejected");
    var rule = new SoloRaidDirector.Rule("RgRd01", 1, 4, 300);
    var plateCmds = svc.evaluateTick(squad, rule, false, true, 4, false, 0.90);
    check(plateCmds.stream().allMatch(c -> c.decision() == AltSquadCompanionService.ActionDecision.STEP_RAID_PLATE),
        "All 3 alts step remaining raid plates with leader");
    var evadeCmds = svc.evaluateTick(squad, rule, true, false, 4, true, 0.90);
    check(evadeCmds.stream().allMatch(c -> c.decision() == AltSquadCompanionService.ActionDecision.EVADE_TELEGRAPH),
        "Alts evade active boss telegraph");
    var mag = svc.collectMagnetLoot(10.0, 10.0, 15.0, List.of(
        new AltSquadCompanionService.LootDrop(1L, 12.0, 14.0, 3),
        new AltSquadCompanionService.LootDrop(2L, 50.0, 50.0, 5)));
    check(mag.collectedDropIds().equals(List.of(1L)) && mag.totalItems() == 3, "Pet magnet collects in-radius drops only");
  }

  private static void testMultiLocaleHotReload(Path resourceRoot) {
    String root = resourceRoot.toString();
    check(Locale.SUPPORTED_LOCALES.size() == 16, "Expected 16 supported locales");
    check("tr-TR".equals(Locale.normalizeTag("TR-TR")), "Locale.ROOT normalization safe for Turkish");
    for (String tag : List.of("zh-Hans", "tr-TR", "vi-VN", "de-DE")) {
      int count = Locale.reloadLocale(root, tag);
      check(count == 465748, "Expected 465748 entries for " + tag + ", got " + count);
    }
    String deText = Locale.text("de-DE", "Action.Event_Rg08_Rachel.Rg08_Ed09_Rachel_Talk.BalloonMessage");
    check(deText != null && deText.contains("Käfer"), "German localized lookup verified");
  }
}
