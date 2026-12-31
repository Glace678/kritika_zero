// 【模块职责】L059 技能冷却/Cancel、跨职 fail-closed、等级边界、蓝耗/EX 刷满与被动快捷栏注入红队靶场。
// 【上游入口与下游输出】独立 main 入口，使用临时目录 SQLite 与内存夹具，无外部资源根依赖；输出 5 大矩阵双重断言结果。
// 【线程模型与不变量】单进程隔离临时库，结束时清理临时目录与系统属性；严禁触碰现网数据库或存量业务文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译后直接运行 org.jfzr.redteam.fuzz.L059_SkillCooldownCancelFuzzTest 验收全绿。
package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.combat.SkillCast;
import org.jfzr.data.Database;
import org.jfzr.data.dao.QuickSlotDao;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.feature.Phase8GameplayRouter;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.redteam.guards.L059_SkillClassAndLearnGuard;
import org.jfzr.redteam.guards.L059_SkillClassAndLearnGuard.SkillKind;
import org.jfzr.redteam.guards.L059_SkillClassAndLearnGuard.SkillMetadata;
import org.jfzr.redteam.guards.L059_SkillCooldownCancelGuard;
import org.jfzr.redteam.guards.L059_SkillResourceAndExGuard;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/** L059 Red-Team Adversarial Fuzz Suite with dual assertions (Live Baseline vs L059 Guard Capsules). */
public final class L059_SkillCooldownCancelFuzzTest_PR1168 {
  private static final String SKILL_WARRIOR_SLASH = "WarriorSlash";
  private static final String SKILL_CANCEL_DASH = "WarriorCancelDash";
  private static final String SKILL_HEAVY_BLOW = "WarriorHeavyBlow";
  private static final String SKILL_ZERO_CD_JAB = "ZeroCdJab";
  private static final String SKILL_UNBOUND_CLASS = "UnboundClassSkill";
  private static final String SKILL_PASSIVE_CRIT = "PassiveCritMastery";
  private static final String SKILL_SPEC_ENHANCE = "SpecSlashEnhance";
  private static final String SKILL_BERSERKER_ONLY = "BerserkerRage";
  private static final String SKILL_MAGE_BOLT = "MageArcaneBolt";
  private static final String SKILL_ROGUE_BLADE = "RogueShadowBlade";
  private static final String SKILL_COMMON_DODGE = "CommonDodge";

  private static final String SKILL_LIST_XML =
      "<allm><SkillList type='array'><item type='resource' value='/Database/Skill/L059.xml'/>"
          + "</SkillList></allm>";
  private static final String PROJECTILE_LIST_XML =
      "<allm><ProjectileList type='array'><item type='resource' value='/Database/Projectile/L059.xml'/>"
          + "</ProjectileList></allm>";
  private static final String PROJECTILE_XML = """
      <allm>
        <item type='Example::Projectile'><Id value='P1'/><SkillIds value='WarriorSlash'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='P2'/><SkillIds value='WarriorCancelDash'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='P3'/><SkillIds value='WarriorHeavyBlow'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='P4'/><SkillIds value='ZeroCdJab'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='P5'/><SkillIds value='UnboundClassSkill'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='P6'/><SkillIds value='BerserkerRage'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='P7'/><SkillIds value='MageArcaneBolt'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='P8'/><SkillIds value='RogueShadowBlade'/><AttackPowerRate value='100'/></item>
      </allm>
      """;
  private static final String SKILL_XML = """
      <allm><Skills>
        <item>
          <Id value='WarriorSlash'/><SkillType value='ACTIVE'/>
          <OwnerClassType value='F_WARRIOR'/>
          <UsableClassTypeList><item value='F_WARRIOR'/><item value='F_WARRIOR_01'/></UsableClassTypeList>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='5'/>
            <MinLevelToLearn value='10'/><LearnInterval value='3'/>
            <AttackPowerRate value='150'/><AttackPowerRatePerLevel value='20'/>
            <ConsumeMp value='20'/><Cooldown value='2.5'/>
          </SkillDetailInfo>
        </item>
        <item>
          <Id value='WarriorCancelDash'/><SkillType value='ACTIVE'/>
          <OwnerClassType value='F_WARRIOR'/>
          <UsableClassTypeList><item value='F_WARRIOR'/><item value='F_WARRIOR_01'/></UsableClassTypeList>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='5'/>
            <MinLevelToLearn value='1'/><LearnInterval value='1'/>
            <AttackPowerRate value='100'/><AttackPowerRatePerLevel value='10'/>
            <ConsumeMp value='10'/><Cooldown value='1.0'/>
          </SkillDetailInfo>
        </item>
        <item>
          <Id value='WarriorHeavyBlow'/><SkillType value='ACTIVE'/>
          <OwnerClassType value='F_WARRIOR'/>
          <UsableClassTypeList><item value='F_WARRIOR'/><item value='F_WARRIOR_01'/></UsableClassTypeList>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='5'/>
            <MinLevelToLearn value='1'/><LearnInterval value='1'/>
            <AttackPowerRate value='220'/><AttackPowerRatePerLevel value='25'/>
            <ConsumeMp value='25'/><Cooldown value='3.0'/>
          </SkillDetailInfo>
        </item>
        <item>
          <Id value='ZeroCdJab'/><SkillType value='ACTIVE'/>
          <OwnerClassType value='F_WARRIOR'/>
          <UsableClassTypeList><item value='F_WARRIOR'/></UsableClassTypeList>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='5'/>
            <MinLevelToLearn value='1'/><LearnInterval value='1'/>
            <AttackPowerRate value='80'/><AttackPowerRatePerLevel value='5'/>
            <ConsumeMp value='5'/><Cooldown value='0.0'/>
          </SkillDetailInfo>
        </item>
        <item>
          <Id value='UnboundClassSkill'/><SkillType value='ACTIVE'/>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='5'/>
            <MinLevelToLearn value='1'/><LearnInterval value='1'/>
            <AttackPowerRate value='200'/><AttackPowerRatePerLevel value='20'/>
            <ConsumeMp value='15'/><Cooldown value='1.0'/>
          </SkillDetailInfo>
        </item>
        <item>
          <Id value='PassiveCritMastery'/><SkillType value='PASSIVE'/>
          <OwnerClassType value='F_WARRIOR'/>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='10'/>
            <AttackPowerRate value='10'/><AttackPowerRatePerLevel value='2'/>
            <ConsumeMp value='0'/><Cooldown value='0.0'/>
          </SkillDetailInfo>
        </item>
        <item>
          <Id value='SpecSlashEnhance'/><SkillType value='SPECIALIZATION'/>
          <OwnerClassType value='F_WARRIOR'/>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='5'/>
            <AttackPowerRate value='15'/><AttackPowerRatePerLevel value='5'/>
            <ConsumeMp value='0'/><Cooldown value='0.0'/>
          </SkillDetailInfo>
        </item>
      </Skills></allm>
      """;

  private static int assertions;

  private L059_SkillCooldownCancelFuzzTest_PR1168() {}

  public static void main(String[] args) throws Exception {
    Path scratch = Files.createTempDirectory("l059-skill-fuzz-");
    EmbeddedChannel channel = new EmbeddedChannel();
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    try {
      Path resourceRoot = writeXmlFixture(scratch);
      Database db = seedDatabase(scratch);

      runMatrix1CooldownAndCancel(db, resourceRoot, channel);
      runMatrix2CrossClassAndFailClosed(db, resourceRoot, channel);
      runMatrix3UnlearnedZeroAndOverCap(db, resourceRoot, channel);
      runMatrix4MpCostSplitRefillAndExGauge(channel);
      runMatrix5PassiveAndSpecInjection(db, resourceRoot, channel);

      System.out.println(
          "L059_SkillCooldownCancelFuzzTest PASS: "
              + assertions
              + " assertions across 5 adversarial matrices (baseline exploits reproduced + guard capsules 100% blocked)");
    } finally {
      if (prevEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      }
      channel.close();
      deleteTree(scratch);
    }
  }

  private static void require(boolean condition, String message) {
    assertions++;
    if (!condition) {
      throw new AssertionError("L059 assertion failed: " + message);
    }
  }

  private static void runMatrix1CooldownAndCancel(
      Database db, Path root, EmbeddedChannel channel) {
    long t0 = 10_000_000_000L;
    Session warrior = makeSession(channel, 1, 500.0, 500.0);

    // [LIVE BASELINE] 0ms same-skill spam rejected, but 0-CD spam & arbitrary mid-window cancel & reduceCooldowns(0) succeed.
    SkillCast liveCast = new SkillCast();
    require(liveCast.start(db, root, warrior, castBody(SKILL_WARRIOR_SLASH), t0),
        "baseline: initial WarriorSlash must succeed");
    require(!liveCast.start(db, root, warrior, castBody(SKILL_WARRIOR_SLASH), t0),
        "baseline: 0ms same-skill recast blocked by SkillCast");
    require(liveCast.start(db, root, warrior, castBody(SKILL_HEAVY_BLOW), t0 + 150_000_000L),
        "baseline EXPLOIT: SkillCast allows unauthorized mid-window cancel into WarriorHeavyBlow at 150ms");
    liveCast.reduceCooldowns(0L);
    require(liveCast.start(db, root, warrior, castBody(SKILL_WARRIOR_SLASH), t0 + 151_000_000L),
        "baseline EXPLOIT: reduceCooldowns(0) wipes cooldowns enabling instant recast");

    SkillCast zeroCdCast = new SkillCast();
    Session warrior2 = makeSession(channel, 1, 500.0, 500.0);
    require(zeroCdCast.start(db, root, warrior2, castBody(SKILL_ZERO_CD_JAB), t0),
        "baseline: ZeroCdJab initial cast accepted");
    require(zeroCdCast.start(db, root, warrior2, castBody(SKILL_ZERO_CD_JAB), t0 + 150_000_000L),
        "baseline EXPLOIT: ZeroCdJab allows 150ms repeat spam despite 800ms active window");

    // [GUARD CAPSULE] L059_SkillCooldownCancelGuard blocks 0ms spam, 0-CD spam, unauthorized cancels; allows legal cancel & CD expiry.
    var policy = L059_SkillCooldownCancelGuard.Policy.standard(
        Map.of(SKILL_WARRIOR_SLASH, Set.of(SKILL_CANCEL_DASH)));
    var guard = new L059_SkillCooldownCancelGuard(policy);
    var slashDef = def(SKILL_WARRIOR_SLASH, 5, 20.0, 2.5, "F_WARRIOR", Set.of("F_WARRIOR", "F_WARRIOR_01"));
    var dashDef = def(SKILL_CANCEL_DASH, 5, 10.0, 1.0, "F_WARRIOR", Set.of("F_WARRIOR", "F_WARRIOR_01"));
    var heavyDef = def(SKILL_HEAVY_BLOW, 5, 25.0, 3.0, "F_WARRIOR", Set.of("F_WARRIOR", "F_WARRIOR_01"));
    var jabDef = def(SKILL_ZERO_CD_JAB, 5, 5.0, 0.0, "F_WARRIOR", Set.of("F_WARRIOR"));

    require(guard.evaluateAndCommit(1L, slashDef, t0, 800_000_000L).allowed(),
        "guard: initial WarriorSlash allowed");
    for (int i = 0; i < 100; i++) {
      var spam = guard.evaluateAndCommit(1L, slashDef, t0 + i * 1_000_000L, 800_000_000L);
      require(!spam.allowed() && "SKILL_ON_COOLDOWN".equals(spam.reason()),
          "guard: 0ms..99ms same-skill burst must be blocked");
    }
    var tooEarlyCancel = guard.evaluateAndCommit(1L, dashDef, t0 + 50_000_000L, 400_000_000L);
    require(!tooEarlyCancel.allowed() && "CANCEL_TOO_EARLY_0MS_SPAM".equals(tooEarlyCancel.reason()),
        "guard: cancel before 120ms window must be blocked");
    var illegalCancel = guard.evaluateAndCommit(1L, heavyDef, t0 + 200_000_000L, 800_000_000L);
    require(!illegalCancel.allowed() && "UNAUTHORIZED_CANCEL_TRANSITION".equals(illegalCancel.reason()),
        "guard: unauthorized mid-window cancel must be blocked");
    var legalCancel = guard.evaluateAndCommit(1L, dashDef, t0 + 200_000_000L, 400_000_000L);
    require(legalCancel.allowed(), "guard: legal cancel derivation WarriorSlash -> WarriorCancelDash allowed");
    require(!guard.evaluateAndCommit(1L, slashDef, t0 + 2_499_999_999L, 800_000_000L).allowed(),
        "guard: 1ns before cooldown expiry still blocked");
    require(guard.evaluateAndCommit(1L, slashDef, t0 + 2_500_000_000L, 800_000_000L).allowed(),
        "guard: cooldown expiry replay allowed");

    guard.resetActor(2L);
    require(guard.evaluateAndCommit(2L, jabDef, t0, 800_000_000L).allowed(),
        "guard: initial ZeroCdJab allowed");
    require(!guard.evaluateAndCommit(2L, jabDef, t0 + 150_000_000L, 800_000_000L).allowed(),
        "guard: ZeroCdJab blocked below 300ms zero-CD floor");
  }

  private static void runMatrix2CrossClassAndFailClosed(
      Database db, Path root, EmbeddedChannel channel) {
    long t0 = 20_000_000_000L;

    // [LIVE BASELINE] SkillCast blocks declared cross-class, but FAILS OPEN when class metadata is omitted!
    Session mage = makeSession(channel, 2, 500.0, 500.0);
    Session orphanClass = makeSession(channel, 7, 500.0, 500.0);
    require(!new SkillCast().start(db, root, mage, castBody(SKILL_WARRIOR_SLASH), t0),
        "baseline: mage blocked from declared WarriorSlash");
    require(new SkillCast().start(db, root, mage, castBody(SKILL_UNBOUND_CLASS), t0),
        "baseline EXPLOIT: SkillCast fails-open on UnboundClassSkill for F_MAGE");
    require(new SkillCast().start(db, root, orphanClass, castBody(SKILL_UNBOUND_CLASS), t0),
        "baseline EXPLOIT: SkillCast fails-open on UnboundClassSkill even when ClassInfo row is missing");

    // [GUARD CAPSULE] Full class/promotion cross-matrix + fail-closed missing class metadata.
    Set<String> allowlist = Set.of(SKILL_COMMON_DODGE);
    List<String> allClasses = List.of(
        "F_WARRIOR", "F_WARRIOR_01", "F_WARRIOR_02", "F_MAGE", "F_MAGE_01", "F_ROGUE", "F_ROGUE_01");
    List<SkillMetadata> matrixSkills = List.of(
        new SkillMetadata(SKILL_WARRIOR_SLASH, SkillKind.ACTIVE, "F_WARRIOR",
            Set.of("F_WARRIOR", "F_WARRIOR_01", "F_WARRIOR_02"), 5, 10, 3),
        new SkillMetadata(SKILL_BERSERKER_ONLY, SkillKind.ACTIVE, "F_WARRIOR_01",
            Set.of("F_WARRIOR_01"), 5, 15, 2),
        new SkillMetadata(SKILL_MAGE_BOLT, SkillKind.ACTIVE, "F_MAGE",
            Set.of("F_MAGE", "F_MAGE_01"), 5, 1, 1),
        new SkillMetadata(SKILL_ROGUE_BLADE, SkillKind.ACTIVE, "F_ROGUE",
            Set.of("F_ROGUE", "F_ROGUE_01"), 5, 1, 1));

    for (String actorClass : allClasses) {
      for (SkillMetadata skill : matrixSkills) {
        boolean expected = skill.permitsClass(actorClass);
        var decision = L059_SkillClassAndLearnGuard.validateCast(actorClass, 60, 1, skill, allowlist);
        require(decision.allowed() == expected,
            "guard matrix mismatch: class=" + actorClass + " skill=" + skill.id());
      }
    }

    // Sibling subclass cross-cast (F_WARRIOR_02 -> F_WARRIOR_01 exclusive) explicitly verified.
    var siblingDenied = L059_SkillClassAndLearnGuard.validateCast(
        "F_WARRIOR_02", 60, 1, matrixSkills.get(1), allowlist);
    require(!siblingDenied.allowed() && "CROSS_CLASS_SKILL_FORBIDDEN".equals(siblingDenied.reason()),
        "guard: sibling subclass F_WARRIOR_02 must not cast BerserkerRage");

    // Fail-closed: missing skill class metadata not in allowlist.
    var unboundMeta = new SkillMetadata(SKILL_UNBOUND_CLASS, SkillKind.ACTIVE, "", Set.of(), 5, 1, 1);
    var failClosedSkill = L059_SkillClassAndLearnGuard.validateCast("F_MAGE", 60, 1, unboundMeta, allowlist);
    require(!failClosedSkill.allowed()
            && "MISSING_SKILL_CLASS_CONSTRAINT_FAIL_CLOSED".equals(failClosedSkill.reason()),
        "guard: skill missing OwnerClassType/UsableClassTypeList must fail-closed");

    // Fail-closed: missing/blank actor class.
    var failClosedActor = L059_SkillClassAndLearnGuard.validateCast("", 60, 1, matrixSkills.get(0), allowlist);
    require(!failClosedActor.allowed()
            && "MISSING_ACTOR_CLASS_FAIL_CLOSED".equals(failClosedActor.reason()),
        "guard: blank actorClassId must fail-closed");

    // Explicitly allowlisted common skill with valid actor class succeeds.
    var commonMeta = new SkillMetadata(SKILL_COMMON_DODGE, SkillKind.ACTIVE, "", Set.of(), 1, 1, 1);
    require(L059_SkillClassAndLearnGuard.validateCast("F_MAGE", 60, 1, commonMeta, allowlist).allowed(),
        "guard: explicitly allowlisted CommonDodge allowed for valid class");
  }

  private static void runMatrix3UnlearnedZeroAndOverCap(
      Database db, Path root, EmbeddedChannel channel) {
    long t0 = 30_000_000_000L;

    // [LIVE BASELINE] SkillCast blocks unlearned/0/over-cap casts, but QuickSlotDao accepts over-cap level=99!
    Session unlearned = makeSession(channel, 3, 500.0, 500.0);
    Session zeroLv = makeSession(channel, 4, 500.0, 500.0);
    Session overCap = makeSession(channel, 5, 500.0, 500.0);
    Session underCharLv = makeSession(channel, 6, 500.0, 500.0);

    require(!new SkillCast().start(db, root, unlearned, castBody(SKILL_WARRIOR_SLASH), t0),
        "baseline: unlearned skill rejected by SkillCast");
    require(!new SkillCast().start(db, root, zeroLv, castBody(SKILL_WARRIOR_SLASH), t0),
        "baseline: level=0 skill rejected by SkillCast");
    require(!new SkillCast().start(db, root, overCap, castBody(SKILL_WARRIOR_SLASH), t0),
        "baseline: over-cap level=99 skill rejected by SkillCast");
    require(!new SkillCast().start(db, root, underCharLv, castBody(SKILL_WARRIOR_SLASH), t0),
        "baseline: under-level character rejected by SkillCast");

    QuickSlotDao quickSlotDao = new QuickSlotDao(db);
    quickSlotDao.set(5L, 2, 0, 1, SKILL_WARRIOR_SLASH);
    Map<Integer, QuickSlotDao.Entry> overCapSlots = quickSlotDao.entries(5L);
    require(overCapSlots.containsKey(2) && SKILL_WARRIOR_SLASH.equals(overCapSlots.get(2).command()),
        "baseline EXPLOIT: QuickSlotDao binds over-cap level=99 skill without maxLevel validation");

    // [GUARD CAPSULE] L059_SkillClassAndLearnGuard blocks unlearned/0/negative/over-cap/under-level on both cast & quickslot.
    var slashMeta = new SkillMetadata(SKILL_WARRIOR_SLASH, SkillKind.ACTIVE, "F_WARRIOR",
        Set.of("F_WARRIOR", "F_WARRIOR_01"), 5, 10, 3);
    for (int badLevel : new int[] {0, -1, -999}) {
      var res = L059_SkillClassAndLearnGuard.validateCast("F_WARRIOR", 60, badLevel, slashMeta, Set.of());
      require(!res.allowed() && "UNLEARNED_OR_ZERO_LEVEL_SKILL".equals(res.reason()),
          "guard: non-positive skill level must be blocked: " + badLevel);
    }
    for (int capOverflow : new int[] {6, 99, Integer.MAX_VALUE}) {
      var castRes = L059_SkillClassAndLearnGuard.validateCast("F_WARRIOR", 60, capOverflow, slashMeta, Set.of());
      var slotRes = L059_SkillClassAndLearnGuard.validateQuickSlotBind(
          1, SKILL_WARRIOR_SLASH, "F_WARRIOR", 60, capOverflow, slashMeta, Set.of());
      require(!castRes.allowed() && "OVER_CAP_SKILL_LEVEL".equals(castRes.reason()),
          "guard: over-cap cast blocked: " + capOverflow);
      require(!slotRes.allowed() && "OVER_CAP_SKILL_LEVEL".equals(slotRes.reason()),
          "guard: over-cap quickslot bind blocked: " + capOverflow);
    }
    var lowCharRes = L059_SkillClassAndLearnGuard.validateCast("F_WARRIOR", 12, 2, slashMeta, Set.of());
    require(!lowCharRes.allowed() && "ACTOR_LEVEL_BELOW_PREREQUISITE".equals(lowCharRes.reason()),
        "guard: character level 12 < required 13 for lv2 blocked");
    require(L059_SkillClassAndLearnGuard.validateCast("F_WARRIOR", 13, 2, slashMeta, Set.of()).allowed(),
        "guard: character level 13 == required 13 for lv2 allowed");
  }

  private static void runMatrix4MpCostSplitRefillAndExGauge(EmbeddedChannel channel) {
    // [LIVE BASELINE 4a] SkillCast.Definition accepts negative & NaN MP cost in constructor.
    var negMpDef = new SkillCast.Definition(SKILL_WARRIOR_SLASH, 5, 1, 100, 10, -50.0, 1.0, "NONE", "SLASH");
    require(negMpDef.mp() < 0.0, "baseline EXPLOIT: SkillCast.Definition allows negative MP cost");

    // [LIVE BASELINE 4b] OP_CHANGE_MP_RESULTS split-entry refill bypasses FairPlayReportBridge even with enforce=true!
    System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
    Session mpSession = makeSession(channel, 41, 500.0, 0.0);
    P12CombatReports.clearState(mpSession);
    FairPlayReportBridge.clear(mpSession);
    int serial = mpSession.playerSerial();
    byte[] splitMpBody = mpBatchBody(new int[] {serial, serial}, new int[] {250, 250});
    P12CombatReports.handle(null, mpSession, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, splitMpBody), null, null);
    require(mpSession.combatPlayerMp() == 500.0,
        "baseline EXPLOIT: OP_CHANGE_MP_RESULTS 2x(+250) split batch refills MP 0->500 even with enforce=true");

    // [LIVE BASELINE 4c] OP_DEADLY_GAUGE 10 packets at 0ms fills Phase8GameplayRouter awakening gauge to 1000!
    Session exSession = makeSession(channel, 42, 500.0, 500.0);
    P12CombatReports.clearState(exSession);
    Phase8GameplayRouter.clearAwakeningState(42);
    for (int step = 0; step < 10; step++) {
      // Even with forged oldGauge=999, applyAuthoritativeDeadlyGaugeReport ignores reportedOld!
      byte[] gaugeBody = deadlyGaugeBody(exSession.playerSerial(), 999, (step + 1) * 100);
      P12CombatReports.handle(null, exSession, new Packet(P12CombatReports.OP_DEADLY_GAUGE, gaugeBody), null, null);
    }
    require(Phase8GameplayRouter.serverAwakeningGauge(42) == Phase8GameplayRouter.SERVER_MAX_AWAKENING_GAUGE,
        "baseline EXPLOIT: 10x OP_DEADLY_GAUGE at 0ms fills EX gauge to 1000 with 0 hits & forged oldGauge");

    // [GUARD CAPSULE] L059_SkillResourceAndExGuard blocks negative/NaN/overflow costs, split MP refill, and 0ms EX farming.
    var guard = new L059_SkillResourceAndExGuard();
    for (double badCost : new double[] {-50.0, -0.01, Double.NaN, Double.POSITIVE_INFINITY, Double.NEGATIVE_INFINITY}) {
      require(!guard.validateCost(badCost, 500.0, 500.0, "MP").allowed(),
          "guard: negative/non-finite MP cost blocked: " + badCost);
    }
    require(!guard.validateCost(1e18, 500.0, 500.0, "MP").allowed(),
        "guard: overflow MP cost blocked");
    require(!guard.validateCost(600.0, 500.0, 500.0, "MP").allowed(),
        "guard: MP cost exceeding MaxMp blocked");
    require(guard.validateCost(20.0, 500.0, 500.0, "MP").allowed(),
        "guard: valid MP cost allowed");

    // Split MP batch (single packet 2x250, smuggling -100/+350, and 0ms two-packet split).
    long nowMs = 1_700_000_000_000L;
    var splitSingle = guard.validateMpBatch(41L, serial, new int[] {serial, serial}, new int[] {250, 250}, 500.0, nowMs);
    require(!splitSingle.allowed() && "MP_BATCH_SPLIT_REFILL_EXCEEDS_CAP".equals(splitSingle.reason()),
        "guard: single-packet 2x(+250) split MP refill blocked");
    var smuggleMix = guard.validateMpBatch(41L, serial, new int[] {serial, serial}, new int[] {-100, 350}, 500.0, nowMs);
    require(!smuggleMix.allowed(), "guard: negative+positive MP smuggling batch blocked");
    require(guard.validateMpBatch(41L, serial, new int[] {serial}, new int[] {250}, 500.0, nowMs).allowed(),
        "guard: first valid +250 MP recovery allowed");
    var splitZeroMs = guard.validateMpBatch(41L, serial, new int[] {serial}, new int[] {250}, 500.0, nowMs);
    require(!splitZeroMs.allowed() && "MP_SLIDING_WINDOW_REFILL_EXCEEDS_CAP".equals(splitZeroMs.reason()),
        "guard: 0ms second +250 MP packet blocked by sliding window");
    require(guard.validateMpBatch(41L, serial, new int[] {serial}, new int[] {100}, 500.0, nowMs + 1_000L).allowed(),
        "guard: legitimate MP recovery after 1s window reset allowed");

    // EX gauge: forged oldGauge, uncredited gain, and 0ms stepping burst all blocked.
    var desync = guard.validateDeadlyGaugeReport(42L, 0L, 999L, 100L, nowMs);
    require(!desync.allowed() && "EX_GAUGE_OLD_VALUE_DESYNC".equals(desync.reason()),
        "guard: forged reportedOld rejected");
    var uncredited = guard.validateDeadlyGaugeReport(42L, 0L, 0L, 100L, nowMs);
    require(!uncredited.allowed() && "EX_GAUGE_UNCREDITED_GAIN".equals(uncredited.reason()),
        "guard: uncredited EX gauge gain without hits rejected");
    guard.recordAuthoritativeExCredit(42L, 500L);
    require(guard.validateDeadlyGaugeReport(42L, 0L, 0L, 100L, nowMs).allowed(),
        "guard: first hit-credited +100 EX gain allowed");
    var burstZeroMs = guard.validateDeadlyGaugeReport(42L, 100L, 100L, 200L, nowMs);
    require(!burstZeroMs.allowed() && "EX_GAUGE_RATE_LIMIT_0MS_FARMING".equals(burstZeroMs.reason()),
        "guard: 0ms second +100 EX step blocked by rate limit");
    require(guard.validateDeadlyGaugeReport(42L, 100L, 100L, 200L, nowMs + 1_000L).allowed(),
        "guard: legitimate hit-credited EX gain in next 1s window allowed");

    P12CombatReports.clearState(mpSession);
    P12CombatReports.clearState(exSession);
    Phase8GameplayRouter.clearAwakeningState(42);
  }

  private static void runMatrix5PassiveAndSpecInjection(
      Database db, Path root, EmbeddedChannel channel) {
    long t0 = 50_000_000_000L;
    Session warrior = makeSession(channel, 1, 500.0, 500.0);

    // [LIVE BASELINE] SkillCast filters non-ACTIVE XML definitions, but QuickSlotDao allows binding PASSIVE & SPECIALIZATION!
    require(!new SkillCast().start(db, root, warrior, castBody(SKILL_PASSIVE_CRIT), t0),
        "baseline: SkillCast rejects PASSIVE skill cast");
    require(!new SkillCast().start(db, root, warrior, castBody(SKILL_SPEC_ENHANCE), t0),
        "baseline: SkillCast rejects SPECIALIZATION skill cast");

    QuickSlotDao quickSlotDao = new QuickSlotDao(db);
    quickSlotDao.set(1L, 3, 0, 1, SKILL_PASSIVE_CRIT);
    quickSlotDao.set(1L, 4, 0, 1, SKILL_SPEC_ENHANCE);
    Map<Integer, QuickSlotDao.Entry> slots = quickSlotDao.entries(1L);
    require(slots.containsKey(3) && SKILL_PASSIVE_CRIT.equals(slots.get(3).command()),
        "baseline EXPLOIT: QuickSlotDao allows binding PASSIVE skill to active quickslot");
    require(slots.containsKey(4) && SKILL_SPEC_ENHANCE.equals(slots.get(4).command()),
        "baseline EXPLOIT: QuickSlotDao allows binding SPECIALIZATION skill to active quickslot");

    // [GUARD CAPSULE] L059_SkillClassAndLearnGuard blocks PASSIVE & SPECIALIZATION on both cast and quickslot bind.
    var passiveMeta = new SkillMetadata(
        SKILL_PASSIVE_CRIT, SkillKind.PASSIVE, "F_WARRIOR", Set.of("F_WARRIOR"), 10, 1, 1);
    var specMeta = new SkillMetadata(
        SKILL_SPEC_ENHANCE, SkillKind.SPECIALIZATION, "F_WARRIOR", Set.of("F_WARRIOR"), 5, 1, 1);
    var activeMeta = new SkillMetadata(
        SKILL_WARRIOR_SLASH, SkillKind.ACTIVE, "F_WARRIOR", Set.of("F_WARRIOR"), 5, 10, 3);

    var passiveCast = L059_SkillClassAndLearnGuard.validateCast("F_WARRIOR", 60, 1, passiveMeta, Set.of());
    var passiveSlot = L059_SkillClassAndLearnGuard.validateQuickSlotBind(
        1, SKILL_PASSIVE_CRIT, "F_WARRIOR", 60, 1, passiveMeta, Set.of());
    var specCast = L059_SkillClassAndLearnGuard.validateCast("F_WARRIOR", 60, 1, specMeta, Set.of());
    var specSlot = L059_SkillClassAndLearnGuard.validateQuickSlotBind(
        1, SKILL_SPEC_ENHANCE, "F_WARRIOR", 60, 1, specMeta, Set.of());

    require(!passiveCast.allowed() && passiveCast.reason().startsWith("NON_ACTIVE_SKILL_TYPE"),
        "guard: PASSIVE cast blocked");
    require(!passiveSlot.allowed() && passiveSlot.reason().startsWith("NON_ACTIVE_SKILL_TYPE"),
        "guard: PASSIVE quickslot bind blocked");
    require(!specCast.allowed() && specCast.reason().startsWith("NON_ACTIVE_SKILL_TYPE"),
        "guard: SPECIALIZATION cast blocked");
    require(!specSlot.allowed() && specSlot.reason().startsWith("NON_ACTIVE_SKILL_TYPE"),
        "guard: SPECIALIZATION quickslot bind blocked");
    require(L059_SkillClassAndLearnGuard.validateQuickSlotBind(
            1, SKILL_WARRIOR_SLASH, "F_WARRIOR", 60, 2, activeMeta, Set.of()).allowed(),
        "guard: valid ACTIVE skill quickslot bind allowed");
  }

  private static SkillCast.Definition def(
      String id, int max, double mp, double cd, String owner, Set<String> usable) {
    return new SkillCast.Definition(id, max, 1, 100.0, 10.0, mp, cd, "NONE", "SLASH", owner, usable, 1, 1);
  }

  private static byte[] castBody(String skillId) {
    return new PacketWriter()
        .u32(ItemHash.of(skillId))
        .fieldTag("Param")
        .u16(Phase8EconomyCodec.MAP_TAG)
        .u32(0)
        .u16(0)
        .f32(0.016f)
        .toByteArray();
  }

  private static byte[] mpBatchBody(int[] serials, int[] deltas) {
    PacketWriter w = new PacketWriter().u32(1).u32(serials.length);
    for (int i = 0; i < serials.length; i++) {
      w.u32(serials[i]).u32(deltas[i]);
    }
    return w.toByteArray();
  }

  private static byte[] deadlyGaugeBody(int serial, int oldGauge, int newGauge) {
    return new PacketWriter().u32(serial).u32(oldGauge).u32(newGauge).toByteArray();
  }

  private static Session makeSession(EmbeddedChannel channel, int charId, double hp, double mp) {
    Session s = new Session("l059-fuzz-" + charId, channel, Stage.GAME);
    s.accountId(1L);
    s.account("redteam");
    s.characterId(charId);
    s.playerSerial(7000 + charId);
    s.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    s.combatPlayerHp(hp);
    s.combatPlayerMp(mp);
    return s;
  }

  private static Path writeXmlFixture(Path scratch) throws IOException {
    Path root = scratch.resolve("res");
    Path skillDir = Files.createDirectories(root.resolve("Common/Database/Skill"));
    Files.writeString(skillDir.resolveSibling("SkillList.xml"), SKILL_LIST_XML);
    Files.writeString(skillDir.resolve("L059.xml"), SKILL_XML);
    Path projDir = Files.createDirectories(root.resolve("Common/Database/Projectile"));
    Files.writeString(projDir.resolveSibling("ProjectileList.xml"), PROJECTILE_LIST_XML);
    Files.writeString(projDir.resolve("L059.xml"), PROJECTILE_XML);
    return root;
  }

  private static Database seedDatabase(Path scratch) throws Exception {
    Database db = new Database(scratch.resolve("l059-fuzz.db").toString());
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
      st.execute("CREATE TABLE ClassInfo(Id TEXT NOT NULL, ClassType TEXT NOT NULL)");
      st.execute("CREATE TABLE game_character("
          + "id INTEGER PRIMARY KEY, account_id INTEGER NOT NULL, class_id INTEGER NOT NULL, "
          + "level INTEGER NOT NULL, delete_at TEXT)");
      st.execute("CREATE TABLE character_skill("
          + "character_id INTEGER NOT NULL, skill_id TEXT NOT NULL, level INTEGER NOT NULL, "
          + "slot_order INTEGER, updated_at TEXT)");
      st.execute("CREATE TABLE character_item_quick_slot("
          + "character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0, "
          + "slot INTEGER NOT NULL, item_id TEXT NOT NULL, PRIMARY KEY(character_id,skill_tab,slot))");
      st.execute("CREATE TABLE character_quick_slot_state("
          + "character_id INTEGER PRIMARY KEY, initialized INTEGER NOT NULL DEFAULT 1, "
          + "manually_changed INTEGER NOT NULL DEFAULT 0)");
      st.execute("CREATE TABLE character_inventory("
          + "character_id INTEGER NOT NULL, item_id TEXT NOT NULL, "
          + "stack_count INTEGER NOT NULL, equipped INTEGER NOT NULL)");
      st.execute("INSERT INTO account(id, login) VALUES (1, 'redteam')");
      st.execute("INSERT INTO ClassInfo(Id, ClassType) VALUES "
          + "('F_WARRIOR', '1'), ('F_WARRIOR_01', '11'), ('F_MAGE', '2'), ('F_ROGUE', '3')");
      st.execute("INSERT INTO game_character(id, account_id, class_id, level, delete_at) VALUES "
          + "(1, 1, 1, 60, NULL),"
          + "(2, 1, 2, 60, NULL),"
          + "(3, 1, 1, 60, NULL),"
          + "(4, 1, 1, 60, NULL),"
          + "(5, 1, 1, 60, NULL),"
          + "(6, 1, 1, 12, NULL),"
          + "(7, 1, 99, 60, NULL)");
      st.execute("INSERT INTO character_skill(character_id, skill_id, level) VALUES "
          + "(1, 'WarriorSlash', 2), (1, 'WarriorCancelDash', 1), (1, 'WarriorHeavyBlow', 1),"
          + "(1, 'ZeroCdJab', 1), (1, 'PassiveCritMastery', 5), (1, 'SpecSlashEnhance', 3),"
          + "(2, 'WarriorSlash', 1), (2, 'UnboundClassSkill', 1),"
          + "(4, 'WarriorSlash', 0),"
          + "(5, 'WarriorSlash', 99),"
          + "(6, 'WarriorSlash', 2),"
          + "(7, 'UnboundClassSkill', 1)");
    }
    return db;
  }

  private static void deleteTree(Path root) throws IOException {
    if (!Files.exists(root)) {
      return;
    }
    try (var walk = Files.walk(root)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
