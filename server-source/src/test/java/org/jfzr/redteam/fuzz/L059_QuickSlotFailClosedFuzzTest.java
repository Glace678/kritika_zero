// 【模块职责】L059 快捷栏主动职业守卫与无约束技能 fail-closed 胶囊对抗压测套件。
// 【上游入口与下游输出】独立 main 入口，使用隔离临时 SQLite 与内存夹具，输出基线复现与守卫拦截双重断言结果。
// 【线程模型与不变量】单进程隔离临时目录与 SQLite，退出时彻底清理；不修改任何存量业务或测试文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】编译主工程后运行 org.jfzr.redteam.fuzz.L059_QuickSlotFailClosedFuzzTest 验证全绿。
package org.jfzr.redteam.fuzz;

import io.netty.channel.embedded.EmbeddedChannel;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.jfzr.combat.SkillCast;
import org.jfzr.data.Database;
import org.jfzr.data.dao.ClassSkillDao;
import org.jfzr.data.dao.QuickSlotDao;
import org.jfzr.protocol.ItemHash;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.Phase8EconomyCodec;
import org.jfzr.redteam.guards.L059_QuickSlotAndFailClosedClassGuard;
import org.jfzr.redteam.guards.L059_QuickSlotAndFailClosedClassGuard.Decision;
import org.jfzr.redteam.guards.L059_QuickSlotAndFailClosedClassGuard.SkillMeta;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Red-team adversarial & regression fuzz test for {@link L059_QuickSlotAndFailClosedClassGuard}.
 */
public final class L059_QuickSlotFailClosedFuzzTest {
  private static final String SKILL_WARRIOR_BASE_SLASH = "WarriorBaseSlash";
  private static final String SKILL_BERSERKER_ONLY = "BerserkerBloodFury";
  private static final String SKILL_DOOMBLADE_ONLY = "DoombladeShadowCut";
  private static final String SKILL_MAGE_BOLT = "MageArcaneBolt";
  private static final String SKILL_PASSIVE_CRIT = "WarriorPassiveCrit";
  private static final String SKILL_SPEC_ENHANCE = "WarriorSpecEnhance";
  private static final String SKILL_UNCONSTRAINED_EX = "UnconstrainedLegacyEx";
  private static final String SKILL_COMMON_EVASION = "COMMON_EVASION";
  private static final String SKILL_COMMON_PASSIVE = "COMMON_PASSIVE_FAKE";

  private static final String SKILL_LIST_XML =
      "<allm><SkillList type='array'><item type='resource' value='/Database/Skill/L059Q.xml'/>"
          + "</SkillList></allm>";
  private static final String PROJECTILE_LIST_XML =
      "<allm><ProjectileList type='array'>"
          + "<item type='resource' value='/Database/Projectile/L059Q.xml'/>"
          + "</ProjectileList></allm>";
  private static final String PROJECTILE_XML = """
      <allm>
        <item type='Example::Projectile'><Id value='PQ1'/><SkillIds value='WarriorBaseSlash'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='PQ2'/><SkillIds value='BerserkerBloodFury'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='PQ3'/><SkillIds value='UnconstrainedLegacyEx'/><AttackPowerRate value='100'/></item>
        <item type='Example::Projectile'><Id value='PQ4'/><SkillIds value='COMMON_EVASION'/><AttackPowerRate value='100'/></item>
      </allm>
      """;
  private static final String SKILL_XML = """
      <allm><Skills>
        <item>
          <Id value='WarriorBaseSlash'/><SkillType value='ACTIVE'/>
          <OwnerClassType value='F_WARRIOR'/>
          <UsableClassTypeList><item value='F_WARRIOR'/><item value='F_WARRIOR_01'/><item value='F_WARRIOR_02'/></UsableClassTypeList>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='5'/>
            <MinLevelToLearn value='1'/><LearnInterval value='1'/>
            <AttackPowerRate value='140'/><AttackPowerRatePerLevel value='15'/>
            <ConsumeMp value='20'/><Cooldown value='2.0'/>
          </SkillDetailInfo>
        </item>
        <item>
          <Id value='BerserkerBloodFury'/><SkillType value='ACTIVE'/>
          <OwnerClassType value='F_WARRIOR_01'/>
          <UsableClassTypeList><item value='F_WARRIOR_01'/></UsableClassTypeList>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='5'/>
            <MinLevelToLearn value='15'/><LearnInterval value='2'/>
            <AttackPowerRate value='240'/><AttackPowerRatePerLevel value='25'/>
            <ConsumeMp value='35'/><Cooldown value='4.0'/>
          </SkillDetailInfo>
        </item>
        <item>
          <Id value='UnconstrainedLegacyEx'/><SkillType value='ACTIVE'/>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='5'/>
            <MinLevelToLearn value='1'/><LearnInterval value='1'/>
            <AttackPowerRate value='300'/><AttackPowerRatePerLevel value='30'/>
            <ConsumeMp value='25'/><Cooldown value='3.0'/>
          </SkillDetailInfo>
        </item>
        <item>
          <Id value='COMMON_EVASION'/><SkillType value='ACTIVE'/>
          <SkillDetailInfo>
            <AttackNum value='1'/><MaxLevel value='1'/>
            <MinLevelToLearn value='1'/><LearnInterval value='1'/>
            <AttackPowerRate value='50'/><AttackPowerRatePerLevel value='0'/>
            <ConsumeMp value='10'/><Cooldown value='1.5'/>
          </SkillDetailInfo>
        </item>
      </Skills></allm>
      """;

  private static int assertions;

  private L059_QuickSlotFailClosedFuzzTest() {}

  public static void main(String[] args) throws Exception {
    Path scratch = Files.createTempDirectory("l059-quickslot-failclosed-");
    EmbeddedChannel channel = new EmbeddedChannel();
    try {
      Path resourceRoot = writeXmlFixture(scratch);
      Database db = seedDatabase(scratch);

      testPassiveAndNonActiveQuickSlotBlocked(db);
      testCrossClassAndPromotionInheritanceBlocked(db);
      testUnconstrainedSkillFailClosedAndMissingClassInfo(db, resourceRoot, channel);
      testExplicitCommonSkillAllowlist(db);
      testLegitimateActiveSkillBindAndCastRegression(db, resourceRoot, channel);
      testRandomizedFuzzMatrix();

      System.out.println(
          "L059_QuickSlotFailClosedFuzzTest PASS: "
              + assertions
              + " assertions across SQLite quickslot/slotOrder + fail-closed class + cast regression");
    } finally {
      channel.close();
      deleteTree(scratch);
    }
  }

  private static void testPassiveAndNonActiveQuickSlotBlocked(Database db) throws Exception {
    QuickSlotDao quickSlotDao = new QuickSlotDao(db);
    ClassSkillDao classSkillDao = new ClassSkillDao(db);

    // Baseline c76e293b7 exploit: QuickSlotDao.set and ClassSkillSlots.setSlotOrder allow PASSIVE/SPEC
    quickSlotDao.set(1L, 3, 0, 1, SKILL_PASSIVE_CRIT);
    classSkillDao.setSlotOrder(1L, SKILL_SPEC_ENHANCE, 4);
    Map<Integer, QuickSlotDao.Entry> baselineSlots = quickSlotDao.entries(1L);
    require(
        baselineSlots.containsKey(3) && SKILL_PASSIVE_CRIT.equals(baselineSlots.get(3).command()),
        "baseline EXPLOIT: QuickSlotDao allowed PASSIVE skill binding");
    require(
        baselineSlots.containsKey(4) && SKILL_SPEC_ENHANCE.equals(baselineSlots.get(4).command()),
        "baseline EXPLOIT: ClassSkillSlots.setSlotOrder allowed SPECIALIZATION binding");

    // Guard capsule: 100% rejected in both pure function and SQLite DB checks
    SkillMeta passiveMeta = new SkillMeta(
        SKILL_PASSIVE_CRIT, "PASSIVE", "F_WARRIOR", Set.of("F_WARRIOR", "F_WARRIOR_01"), 10);
    SkillMeta specMeta = new SkillMeta(
        SKILL_SPEC_ENHANCE, "SPECIALIZATION", "F_WARRIOR", Set.of("F_WARRIOR", "F_WARRIOR_01"), 5);
    SkillMeta blankTypeMeta = new SkillMeta(
        "BlankTypeSkill", "", "F_WARRIOR", Set.of("F_WARRIOR"), 5);

    Decision d1 = L059_QuickSlotAndFailClosedClassGuard.validateQuickSlotAndSlotOrder(
        "F_WARRIOR", passiveMeta, 3, L059_QuickSlotAndFailClosedClassGuard.DEFAULT_COMMON_SKILL_ALLOWLIST);
    Decision d2 = L059_QuickSlotAndFailClosedClassGuard.validateQuickSlotAndSlotOrder(
        "F_WARRIOR", specMeta, 2, L059_QuickSlotAndFailClosedClassGuard.DEFAULT_COMMON_SKILL_ALLOWLIST);
    Decision d3 = L059_QuickSlotAndFailClosedClassGuard.validateQuickSlotAndSlotOrder(
        "F_WARRIOR", blankTypeMeta, 1, Set.of());
    require(!d1.allowed() && L059_QuickSlotAndFailClosedClassGuard.REASON_NON_ACTIVE.equals(d1.reasonCode()),
        "guard: PASSIVE rejected");
    require(!d2.allowed() && L059_QuickSlotAndFailClosedClassGuard.REASON_NON_ACTIVE.equals(d2.reasonCode()),
        "guard: SPECIALIZATION rejected");
    require(!d3.allowed() && L059_QuickSlotAndFailClosedClassGuard.REASON_NON_ACTIVE.equals(d3.reasonCode()),
        "guard: blank SkillType rejected");

    try (Connection conn = db.open()) {
      assertThrowsIllegalArg(
          () -> L059_QuickSlotAndFailClosedClassGuard.requireValidQuickSlotAssignment(
              conn, 1L, 1, SKILL_PASSIVE_CRIT),
          "guard DB: QuickSlotDao rejects PASSIVE");
      assertThrowsIllegalArg(
          () -> L059_QuickSlotAndFailClosedClassGuard.requireValidQuickSlotAssignment(
              conn, 1L, 1, SKILL_SPEC_ENHANCE),
          "guard DB: QuickSlotDao rejects SPECIALIZATION");
      require(!L059_QuickSlotAndFailClosedClassGuard.isValidSlotOrderTarget(conn, 1L, SKILL_PASSIVE_CRIT),
          "guard DB: ClassSkillSlots rejects PASSIVE");
      require(!L059_QuickSlotAndFailClosedClassGuard.isValidSlotOrderTarget(conn, 1L, SKILL_SPEC_ENHANCE),
          "guard DB: ClassSkillSlots rejects SPECIALIZATION");
      // Non-skill quickslot (kind=0 item, kind=-1 clear) passes through untouched
      L059_QuickSlotAndFailClosedClassGuard.requireValidQuickSlotAssignment(conn, 1L, 0, "HP_POTION");
      L059_QuickSlotAndFailClosedClassGuard.requireValidQuickSlotAssignment(conn, 1L, -1, "");
      assertions += 2;
    }
  }

  private static void testCrossClassAndPromotionInheritanceBlocked(Database db) throws Exception {
    QuickSlotDao quickSlotDao = new QuickSlotDao(db);
    ClassSkillDao classSkillDao = new ClassSkillDao(db);

    // Baseline c76e293b7 exploit: Mage (char 4) binds Warrior skill; Doomblade (char 3) binds Berserker skill
    quickSlotDao.set(4L, 2, 0, 1, SKILL_WARRIOR_BASE_SLASH);
    classSkillDao.setSlotOrder(3L, SKILL_BERSERKER_ONLY, 5);
    require(SKILL_WARRIOR_BASE_SLASH.equals(quickSlotDao.entries(4L).get(2).command()),
        "baseline EXPLOIT: Mage bound Warrior skill to quickslot");
    require(SKILL_BERSERKER_ONLY.equals(quickSlotDao.entries(3L).get(5).command()),
        "baseline EXPLOIT: Doomblade bound sibling Berserker skill via setSlotOrder");

    // Pure-function strict usableClassTypes inheritance checks
    SkillMeta inheritedBase = new SkillMeta(
        SKILL_WARRIOR_BASE_SLASH,
        "ACTIVE",
        "F_WARRIOR",
        Set.of("F_WARRIOR", "F_WARRIOR_01", "F_WARRIOR_02"),
        5);
    SkillMeta berserkerOnly = new SkillMeta(
        SKILL_BERSERKER_ONLY, "ACTIVE", "F_WARRIOR", Set.of("F_WARRIOR_01"), 5);

    require(L059_QuickSlotAndFailClosedClassGuard.permitsClassFailClosed("F_WARRIOR", inheritedBase, Set.of()),
        "guard: base class allowed for inherited base skill");
    require(L059_QuickSlotAndFailClosedClassGuard.permitsClassFailClosed("F_WARRIOR_01", inheritedBase, Set.of()),
        "guard: promoted F_WARRIOR_01 allowed for inherited base skill");
    require(L059_QuickSlotAndFailClosedClassGuard.permitsClassFailClosed("F_WARRIOR_02", inheritedBase, Set.of()),
        "guard: promoted F_WARRIOR_02 allowed for inherited base skill");
    require(!L059_QuickSlotAndFailClosedClassGuard.permitsClassFailClosed("F_MAGE", inheritedBase, Set.of()),
        "guard: F_MAGE blocked for warrior skill");
    // Unpromoted base class F_WARRIOR MUST be blocked when usableClassTypes only lists F_WARRIOR_01
    require(!L059_QuickSlotAndFailClosedClassGuard.permitsClassFailClosed("F_WARRIOR", berserkerOnly, Set.of()),
        "guard: unpromoted F_WARRIOR blocked for promoted-only skill even if ownerClassType=F_WARRIOR");
    require(!L059_QuickSlotAndFailClosedClassGuard.permitsClassFailClosed("F_WARRIOR_02", berserkerOnly, Set.of()),
        "guard: sibling branch F_WARRIOR_02 blocked for F_WARRIOR_01 skill");
    require(L059_QuickSlotAndFailClosedClassGuard.permitsClassFailClosed("F_WARRIOR_01", berserkerOnly, Set.of()),
        "guard: F_WARRIOR_01 allowed for Berserker skill");

    try (Connection conn = db.open()) {
      // Mage (char 4) -> Warrior skill rejected
      assertThrowsIllegalArg(
          () -> L059_QuickSlotAndFailClosedClassGuard.requireValidQuickSlotAssignment(
              conn, 4L, 1, SKILL_WARRIOR_BASE_SLASH),
          "guard DB: Mage blocked from Warrior quickslot");
      // Base Warrior (char 1) -> Berserker-only skill rejected
      require(!L059_QuickSlotAndFailClosedClassGuard.isValidSlotOrderTarget(conn, 1L, SKILL_BERSERKER_ONLY),
          "guard DB: unpromoted Warrior blocked from Berserker slotOrder");
      // Doomblade (char 3) -> Berserker-only skill rejected
      require(!L059_QuickSlotAndFailClosedClassGuard.isValidSlotOrderTarget(conn, 3L, SKILL_BERSERKER_ONLY),
          "guard DB: Doomblade blocked from Berserker slotOrder");
      // Berserker (char 2) -> inherited base skill & Berserker skill allowed
      require(L059_QuickSlotAndFailClosedClassGuard.isValidSlotOrderTarget(conn, 2L, SKILL_WARRIOR_BASE_SLASH),
          "guard DB: Berserker allowed inherited base skill");
      require(L059_QuickSlotAndFailClosedClassGuard.isValidSlotOrderTarget(conn, 2L, SKILL_BERSERKER_ONLY),
          "guard DB: Berserker allowed own promoted skill");
    }
  }

  private static void testUnconstrainedSkillFailClosedAndMissingClassInfo(
      Database db, Path resourceRoot, EmbeddedChannel channel) throws Exception {
    // Baseline c76e293b7 PROBE 2: SkillCast.Definition.permitsClass fail-open when class constraint missing
    SkillCast.Definition unconstrainedDef = new SkillCast.Definition(
        SKILL_UNCONSTRAINED_EX, 5, 1, 300.0, 30.0, 25.0, 3.0, "NONE", "SLASH", "", Set.of(), 1, 1);
    require(unconstrainedDef.permitsClass("F_MAGE"),
        "baseline EXPLOIT: SkillCast.Definition.permitsClass returns true when class fields missing");
    require(unconstrainedDef.permitsClass(""),
        "baseline EXPLOIT: SkillCast.Definition.permitsClass returns true even for blank classId");

    // Baseline live cast by orphan character (char 5, class_id=99 missing ClassInfo) succeeds!
    Session orphan = makeSession(channel, 5, 500.0, 500.0);
    require(new SkillCast().start(db, resourceRoot, orphan, castBody(SKILL_UNCONSTRAINED_EX), 10_000_000_000L),
        "baseline EXPLOIT: orphan char without ClassInfo cast unconstrained skill");

    // Guard capsule: fail-closed for missing class constraints, UNKNOWN/COMMON placeholders, and missing ClassInfo
    SkillMeta unconstrainedMeta = SkillMeta.fromDefinition(unconstrainedDef);
    SkillMeta unknownOnlyMeta = new SkillMeta("UnknownPlace", "ACTIVE", "UNKNOWN", Set.of("COMMON", " "), 5);

    require(!L059_QuickSlotAndFailClosedClassGuard.permitsClassFailClosed(
            "F_MAGE", unconstrainedDef, L059_QuickSlotAndFailClosedClassGuard.DEFAULT_COMMON_SKILL_ALLOWLIST),
        "guard: unconstrained skill rejected fail-closed for F_MAGE");
    require(!L059_QuickSlotAndFailClosedClassGuard.permitsClassFailClosed("F_WARRIOR", unconstrainedMeta, null),
        "guard: unconstrained skill rejected with null allowlist");
    require(!L059_QuickSlotAndFailClosedClassGuard.permitsClassFailClosed("F_WARRIOR", unknownOnlyMeta, Set.of()),
        "guard: UNKNOWN/COMMON placeholder treated as unconstrained and rejected");
    require(!L059_QuickSlotAndFailClosedClassGuard.permitsClassFailClosed("", unconstrainedMeta, Set.of(SKILL_UNCONSTRAINED_EX)),
        "guard: blank characterClassId always rejected even if skill in allowlist");
    require(!L059_QuickSlotAndFailClosedClassGuard.permitsClassFailClosed(null, unconstrainedMeta, Set.of(SKILL_UNCONSTRAINED_EX)),
        "guard: null characterClassId always rejected");
    require(!L059_QuickSlotAndFailClosedClassGuard.permitsClassFailClosed("UNKNOWN", unconstrainedMeta, Set.of(SKILL_UNCONSTRAINED_EX)),
        "guard: UNKNOWN characterClassId always rejected");

    try (Connection conn = db.open()) {
      // Unconstrained skill not in allowlist rejected for Mage (char 4)
      Decision mageUnconstrained = L059_QuickSlotAndFailClosedClassGuard.validateQuickSlotFromDb(
          conn, 4L, SKILL_UNCONSTRAINED_EX, L059_QuickSlotAndFailClosedClassGuard.DEFAULT_COMMON_SKILL_ALLOWLIST);
      require(!mageUnconstrained.allowed()
              && L059_QuickSlotAndFailClosedClassGuard.REASON_MISSING_CLASS_CONSTRAINT.equals(mageUnconstrained.reasonCode()),
          "guard DB: unconstrained skill rejected fail-closed");
      // Orphan character (char 5, class_id=99 missing ClassInfo) rejected even for allowlisted common skill
      Decision orphanCommon = L059_QuickSlotAndFailClosedClassGuard.validateQuickSlotFromDb(
          conn, 5L, SKILL_COMMON_EVASION, L059_QuickSlotAndFailClosedClassGuard.DEFAULT_COMMON_SKILL_ALLOWLIST);
      require(!orphanCommon.allowed()
              && L059_QuickSlotAndFailClosedClassGuard.REASON_DB_NOT_FOUND.equals(orphanCommon.reasonCode()),
          "guard DB: missing ClassInfo row rejected fail-closed even for common skill");
      // Soft-deleted character (char 6, delete_at IS NOT NULL) rejected
      require(!L059_QuickSlotAndFailClosedClassGuard.isValidSlotOrderTarget(conn, 6L, SKILL_WARRIOR_BASE_SLASH),
          "guard DB: soft-deleted character rejected");
    }
  }

  private static void testExplicitCommonSkillAllowlist(Database db) throws Exception {
    Set<String> allowlist = Set.of(SKILL_COMMON_EVASION, SKILL_COMMON_PASSIVE);
    SkillMeta commonActive = new SkillMeta(SKILL_COMMON_EVASION, "ACTIVE", "", Set.of(), 1);
    SkillMeta commonPassive = new SkillMeta(SKILL_COMMON_PASSIVE, "PASSIVE", "", Set.of(), 1);

    // Explicit common ACTIVE skill allowed for any valid class
    for (String classId : List.of("F_WARRIOR", "F_WARRIOR_01", "F_WARRIOR_02", "F_MAGE")) {
      require(L059_QuickSlotAndFailClosedClassGuard.permitsClassFailClosed(classId, commonActive, allowlist),
          "guard: allowlisted common skill permitted for " + classId);
      require(L059_QuickSlotAndFailClosedClassGuard.validateQuickSlotAndSlotOrder(
              classId, commonActive, 1, allowlist).allowed(),
          "guard: allowlisted common ACTIVE skill quickslot permitted for " + classId);
    }

    // Even if mistakenly listed in allowlist, PASSIVE skill is STILL blocked on quickslot
    Decision passiveCommon = L059_QuickSlotAndFailClosedClassGuard.validateQuickSlotAndSlotOrder(
        "F_WARRIOR", commonPassive, 1, allowlist);
    require(!passiveCommon.allowed()
            && L059_QuickSlotAndFailClosedClassGuard.REASON_NON_ACTIVE.equals(passiveCommon.reasonCode()),
        "guard: PASSIVE skill in common allowlist still blocked on quickslot");

    try (Connection conn = db.open()) {
      L059_QuickSlotAndFailClosedClassGuard.requireValidQuickSlotAssignment(
          conn, 1L, 1, SKILL_COMMON_EVASION);
      require(L059_QuickSlotAndFailClosedClassGuard.isValidSlotOrderTarget(
              conn, 4L, SKILL_COMMON_EVASION),
          "guard DB: Mage allowed to bind explicit COMMON_EVASION");
      assertions++;
    }
  }

  private static void testLegitimateActiveSkillBindAndCastRegression(
      Database db, Path resourceRoot, EmbeddedChannel channel) throws Exception {
    QuickSlotDao quickSlotDao = new QuickSlotDao(db);
    ClassSkillDao classSkillDao = new ClassSkillDao(db);

    try (Connection conn = db.open()) {
      // Base Warrior (char 1) binds WarriorBaseSlash
      L059_QuickSlotAndFailClosedClassGuard.requireValidQuickSlotAssignment(
          conn, 1L, 1, SKILL_WARRIOR_BASE_SLASH);
      require(L059_QuickSlotAndFailClosedClassGuard.isValidSlotOrderTarget(
              conn, 1L, SKILL_WARRIOR_BASE_SLASH),
          "guard DB: WarriorBaseSlash valid for Warrior");
      // Berserker (char 2) binds BerserkerBloodFury
      L059_QuickSlotAndFailClosedClassGuard.requireValidQuickSlotAssignment(
          conn, 2L, 1, SKILL_BERSERKER_ONLY);
      assertions += 2;
    }

    quickSlotDao.set(1L, 1, 0, 1, SKILL_WARRIOR_BASE_SLASH);
    classSkillDao.setSlotOrder(2L, SKILL_BERSERKER_ONLY, 1);
    require(SKILL_WARRIOR_BASE_SLASH.equals(quickSlotDao.entries(1L).get(1).command()),
        "regression: WarriorBaseSlash persisted in quickslot 1");
    require(SKILL_BERSERKER_ONLY.equals(quickSlotDao.entries(2L).get(1).command()),
        "regression: BerserkerBloodFury persisted in slot 1");

    // Live SkillCast regression for legitimate Warrior & Berserker active skills
    Session warrior = makeSession(channel, 1, 500.0, 500.0);
    Session berserker = makeSession(channel, 2, 500.0, 500.0);
    require(new SkillCast().start(db, resourceRoot, warrior, castBody(SKILL_WARRIOR_BASE_SLASH), 20_000_000_000L),
        "regression: Warrior casts WarriorBaseSlash");
    require(new SkillCast().start(db, resourceRoot, berserker, castBody(SKILL_BERSERKER_ONLY), 20_000_000_000L),
        "regression: Berserker casts BerserkerBloodFury");
  }

  private static void testRandomizedFuzzMatrix() {
    Random rng = new Random(2026059L);
    String[] classes = {"F_WARRIOR", "F_WARRIOR_01", "F_WARRIOR_02", "F_MAGE", "", null, "UNKNOWN", "COMMON"};
    String[] types = {"ACTIVE", "PASSIVE", "SPECIALIZATION", "BUFF", "", null};
    Set<String> allowlist = Set.of("COMMON_EVASION", "COMMON_DASH");

    for (int i = 0; i < 400; i++) {
      String actorClass = classes[rng.nextInt(classes.length)];
      String skillType = types[rng.nextInt(types.length)];
      int learned = rng.nextInt(8) - 1; // -1..6
      boolean unconstrained = rng.nextBoolean();
      String skillId = unconstrained && rng.nextBoolean() ? "COMMON_EVASION" : "FuzzSkill_" + i;
      Set<String> usable = unconstrained ? Set.of() : Set.of("F_WARRIOR", "F_WARRIOR_01");
      SkillMeta meta = new SkillMeta(skillId, skillType, unconstrained ? "" : "F_WARRIOR", usable, 5);

      Decision decision = L059_QuickSlotAndFailClosedClassGuard.validateQuickSlotAndSlotOrder(
          actorClass, meta, learned, allowlist);
      boolean validClass = actorClass != null && !actorClass.isBlank()
          && !"UNKNOWN".equals(actorClass) && !"COMMON".equals(actorClass);
      boolean expectedClassOk = validClass
          && (unconstrained ? allowlist.contains(skillId) : usable.contains(actorClass));
      boolean expectedAllowed = "ACTIVE".equals(skillType)
          && learned >= 1 && learned <= 5 && expectedClassOk;
      require(decision.allowed() == expectedAllowed,
          "fuzz[" + i + "] mismatch: class=" + actorClass + ", type=" + skillType + ", lv=" + learned);
    }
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

  private static Session makeSession(EmbeddedChannel channel, int charId, double hp, double mp) {
    Session s = new Session("l059-q-fuzz-" + charId, channel, Stage.GAME);
    s.accountId(1L);
    s.account("redteam");
    s.characterId(charId);
    s.playerSerial(8000 + charId);
    s.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 500.0));
    s.combatPlayerHp(hp);
    s.combatPlayerMp(mp);
    return s;
  }

  private static Path writeXmlFixture(Path scratch) throws IOException {
    Path root = scratch.resolve("res");
    Path skillDir = Files.createDirectories(root.resolve("Common/Database/Skill"));
    Files.writeString(skillDir.resolveSibling("SkillList.xml"), SKILL_LIST_XML);
    Files.writeString(skillDir.resolve("L059Q.xml"), SKILL_XML);
    Path projDir = Files.createDirectories(root.resolve("Common/Database/Projectile"));
    Files.writeString(projDir.resolveSibling("ProjectileList.xml"), PROJECTILE_LIST_XML);
    Files.writeString(projDir.resolve("L059Q.xml"), PROJECTILE_XML);
    return root;
  }

  private static Database seedDatabase(Path scratch) throws Exception {
    Database db = new Database(scratch.resolve("l059-quickslot.db").toString());
    try (var conn = db.open(); var st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY, login TEXT UNIQUE NOT NULL)");
      st.execute("CREATE TABLE ClassInfo(Id TEXT NOT NULL, ClassType TEXT NOT NULL)");
      st.execute("CREATE TABLE Skill("
          + "Id TEXT PRIMARY KEY, SkillType TEXT NOT NULL, "
          + "OwnerClassType TEXT, UsableClassTypeList TEXT)");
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
          + "('F_WARRIOR', '1'), ('F_WARRIOR_01', '11'), ('F_WARRIOR_02', '12'), ('F_MAGE', '2')");
      st.execute("INSERT INTO Skill(Id, SkillType, OwnerClassType, UsableClassTypeList) VALUES "
          + "('WarriorBaseSlash', 'ACTIVE', 'F_WARRIOR', 'F_WARRIOR|F_WARRIOR_01|F_WARRIOR_02'),"
          + "('BerserkerBloodFury', 'ACTIVE', 'F_WARRIOR_01', 'F_WARRIOR_01'),"
          + "('DoombladeShadowCut', 'ACTIVE', 'F_WARRIOR_02', 'F_WARRIOR_02'),"
          + "('MageArcaneBolt', 'ACTIVE', 'F_MAGE', 'F_MAGE'),"
          + "('WarriorPassiveCrit', 'PASSIVE', 'F_WARRIOR', 'F_WARRIOR|F_WARRIOR_01'),"
          + "('WarriorSpecEnhance', 'SPECIALIZATION', 'F_WARRIOR', 'F_WARRIOR|F_WARRIOR_01'),"
          + "('UnconstrainedLegacyEx', 'ACTIVE', '', ''),"
          + "('COMMON_EVASION', 'ACTIVE', '', '')");
      st.execute("INSERT INTO game_character(id, account_id, class_id, level, delete_at) VALUES "
          + "(1, 1, 1, 60, NULL),"
          + "(2, 1, 11, 60, NULL),"
          + "(3, 1, 12, 60, NULL),"
          + "(4, 1, 2, 60, NULL),"
          + "(5, 1, 99, 60, NULL),"
          + "(6, 1, 1, 60, '2026-01-01T00:00:00Z')");
      st.execute("INSERT INTO character_skill(character_id, skill_id, level) VALUES "
          + "(1, 'WarriorBaseSlash', 3), (1, 'WarriorPassiveCrit', 5), (1, 'WarriorSpecEnhance', 2),"
          + "(1, 'BerserkerBloodFury', 1), (1, 'COMMON_EVASION', 1),"
          + "(2, 'WarriorBaseSlash', 3), (2, 'BerserkerBloodFury', 2),"
          + "(3, 'BerserkerBloodFury', 1), (3, 'DoombladeShadowCut', 2),"
          + "(4, 'WarriorBaseSlash', 1), (4, 'MageArcaneBolt', 3),"
          + "(4, 'UnconstrainedLegacyEx', 1), (4, 'COMMON_EVASION', 1),"
          + "(5, 'UnconstrainedLegacyEx', 1), (5, 'COMMON_EVASION', 1),"
          + "(6, 'WarriorBaseSlash', 3)");
    }
    return db;
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("Assertion failed: " + message);
    }
    assertions++;
  }

  private static void assertThrowsIllegalArg(Runnable action, String message) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      assertions++;
      return;
    }
    throw new AssertionError("Expected IllegalArgumentException: " + message);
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
