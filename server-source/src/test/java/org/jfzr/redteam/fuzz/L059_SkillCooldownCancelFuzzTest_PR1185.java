// 【模块职责】对 L059_ClassAndSkillTypeGuard 执行全职业交叉矩阵、被动强发与快捷栏零污染实弹压测。
// 【上游入口与下游输出】独立 main 入口运行内存 SQLite 与随机 Fuzz；任一断言失败即抛出 AssertionError。
// 【线程模型与不变量】单 JVM 隔离内存库，不依赖生产库或网络；拒绝路径必须保证快捷栏与数据库零写入。
// 【安全修改指南（供人类与轻量 AI 阅读）】构建后用 javac + java 直接执行，核对 100% 拦截计数输出。
package org.jfzr.redteam.fuzz;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.jfzr.redteam.guards.L059_ClassAndSkillTypeGuard;
import org.jfzr.redteam.guards.L059_ClassAndSkillTypeGuard.GuardVerdict;

/**
 * L059 实弹压测套件：覆盖全职业交叉矩阵（战士/法师/盗贼/镰刀娘及转职分支）、
 * 缺失职业字段 fail-closed、未学/0 级/等级不足、纯被动/专精强发与 SQLite 快捷栏零污染校验。
 */
public final class L059_SkillCooldownCancelFuzzTest_PR1185 {
  private static final List<String> ALL_CLASSES = List.of(
      "F_WARRIOR", "F_WARRIOR_01", "F_WARRIOR_02", "F_WARRIOR_03",
      "M_MAGE", "M_MAGE_01", "M_MAGE_02", "M_MAGE_03",
      "M_ROGUE", "M_ROGUE_01", "M_ROGUE_02", "M_ROGUE_03",
      "F_SCYTHE", "F_SCYTHE_01", "F_SCYTHE_02");

  private static final List<String> NON_ACTIVE_TYPES = List.of(
      "PASSIVE", "passive", "EX_PASSIVE", "MASTERY", "AURA", "TRIGGER", "", "   ");

  public static void main(String[] args) throws Exception {
    int crossBlocked = verifyFullClassCrossMatrix();
    int missingBlocked = verifyMissingClassConstraintFailClosed();
    int levelBlocked = verifyUnlearnedAndLevelBoundary();
    int passiveBlocked = verifyPassiveAndMasteryActiveCastBlocked();
    int quickSlotBlocked = verifySqliteQuickSlotBindingAndZeroPollution();
    int fuzzBlocked = verifyDeterministicFuzzBurst();

    System.out.println(
        "[L059 PASS] crossClassBlocked=" + crossBlocked
            + ", missingClassBlocked=" + missingBlocked
            + ", levelBoundaryBlocked=" + levelBlocked
            + ", passiveCastBlocked=" + passiveBlocked
            + ", quickSlotBlocked=" + quickSlotBlocked
            + ", fuzzBlocked=" + fuzzBlocked);
  }

  private static int verifyFullClassCrossMatrix() {
    int allowedCount = 0;
    int blockedCount = 0;
    for (String actorClass : ALL_CLASSES) {
      for (String skillOwner : ALL_CLASSES) {
        String skillId = "Skill_" + skillOwner + "_Burst";
        GuardVerdict verdict = L059_ClassAndSkillTypeGuard.validateCastEligibility(
            actorClass, 70, skillId, "ACTIVE", skillOwner, Set.of(skillOwner), 5, 10, 15, 3);
        if (actorClass.equals(skillOwner)) {
          require(verdict.allowed(), "同职业主动技能应放行: " + actorClass + "/" + skillId);
          allowedCount++;
        } else {
          requireDenied(verdict, L059_ClassAndSkillTypeGuard.REASON_CLASS_MISMATCH,
              "跨职业技能必须 100% 拦截: " + actorClass + " -> " + skillId);
          blockedCount++;
        }
      }
    }
    require(allowedCount == ALL_CLASSES.size(), "同职业放行计数不匹配");
    require(blockedCount == ALL_CLASSES.size() * (ALL_CLASSES.size() - 1), "跨职业拦截计数不匹配");

    Set<String> warriorTree = Set.of("F_WARRIOR", "F_WARRIOR_01", "F_WARRIOR_02", "F_WARRIOR_03");
    for (String actorClass : ALL_CLASSES) {
      GuardVerdict verdict = L059_ClassAndSkillTypeGuard.validateCastEligibility(
          actorClass, 60, "WarriorSharedSlash", "ACTIVE", "F_WARRIOR", warriorTree, 3, 10, 10, 2);
      boolean expectedAllow = warriorTree.contains(actorClass);
      require(verdict.allowed() == expectedAllow, "战士分支共享技能判定异常: " + actorClass);
      if (!expectedAllow) {
        blockedCount++;
      }
    }
    return blockedCount;
  }

  private static int verifyMissingClassConstraintFailClosed() {
    int blocked = 0;
    String[] emptyOwners = new String[] {null, "", "   ", "UNKNOWN", "unknown"};
    for (String owner : emptyOwners) {
      GuardVerdict v1 = L059_ClassAndSkillTypeGuard.validateCastEligibility(
          "F_WARRIOR_01", 70, "UnboundCatalogNuke", "ACTIVE", owner, Set.of(), 5, 10, 1, 1);
      requireDenied(v1, L059_ClassAndSkillTypeGuard.REASON_MISSING_CLASS_CONSTRAINT,
          "缺失职业字段非白名单技能必须 fail-closed 拒绝");
      blocked++;

      GuardVerdict v2 = L059_ClassAndSkillTypeGuard.validateCastEligibility(
          "M_MAGE_02", 70, "UnboundCatalogNuke", "ACTIVE", owner, Set.of("UNKNOWN", " "), 5, 10, 1, 1);
      requireDenied(v2, L059_ClassAndSkillTypeGuard.REASON_MISSING_CLASS_CONSTRAINT,
          "仅含 UNKNOWN/空白的 UsableClassTypeList 必须 fail-closed 拒绝");
      blocked++;
    }

    require(!L059_ClassAndSkillTypeGuard.permitsClassFailClosed("F_SCYTHE_01", "UnboundCatalogNuke", "", Set.of()),
        "permitsClassFailClosed 必须拒绝缺失职业约束的非白名单技能");

    for (String actorClass : ALL_CLASSES) {
      GuardVerdict commonAllowed = L059_ClassAndSkillTypeGuard.validateCastEligibility(
          actorClass, 10, "COMMON_EVASION", "ACTIVE", "", Set.of(), 1, 5, 1, 1);
      require(commonAllowed.allowed(), "显式 COMMON 白名单主动技能应允许全职施放: " + actorClass);
    }
    return blocked;
  }

  private static int verifyUnlearnedAndLevelBoundary() {
    int blocked = 0;
    GuardVerdict zeroLv = L059_ClassAndSkillTypeGuard.validateCastEligibility(
        "M_ROGUE_01", 70, "RogueAmbush", "ACTIVE", "M_ROGUE_01", Set.of("M_ROGUE_01"), 0, 10, 15, 3);
    requireDenied(zeroLv, L059_ClassAndSkillTypeGuard.REASON_SKILL_NOT_LEARNED, "0 级技能必须拒绝");
    blocked++;

    GuardVerdict negativeLv = L059_ClassAndSkillTypeGuard.validateCastEligibility(
        "M_ROGUE_01", 70, "RogueAmbush", "ACTIVE", "M_ROGUE_01", Set.of("M_ROGUE_01"), -2, 10, 15, 3);
    requireDenied(negativeLv, L059_ClassAndSkillTypeGuard.REASON_SKILL_NOT_LEARNED, "负等级技能必须拒绝");
    blocked++;

    GuardVerdict overMax = L059_ClassAndSkillTypeGuard.validateCastEligibility(
        "M_ROGUE_01", 70, "RogueAmbush", "ACTIVE", "M_ROGUE_01", Set.of("M_ROGUE_01"), 11, 10, 15, 3);
    requireDenied(overMax, L059_ClassAndSkillTypeGuard.REASON_INVALID_SKILL_LEVEL, "超上限等级技能必须拒绝");
    blocked++;

    // minLevelToLearn=15, learnInterval=3, learnedLevel=5 -> requiredActorLevel = 15 + 4*3 = 27
    GuardVerdict underLevel = L059_ClassAndSkillTypeGuard.validateCastEligibility(
        "M_ROGUE_01", 26, "RogueAmbush", "ACTIVE", "M_ROGUE_01", Set.of("M_ROGUE_01"), 5, 10, 15, 3);
    requireDenied(underLevel, L059_ClassAndSkillTypeGuard.REASON_LEVEL_PREREQUISITE_NOT_MET, "角色等级不足必须拒绝");
    blocked++;

    GuardVerdict exactLevel = L059_ClassAndSkillTypeGuard.validateCastEligibility(
        "M_ROGUE_01", 27, "RogueAmbush", "ACTIVE", "M_ROGUE_01", Set.of("M_ROGUE_01"), 5, 10, 15, 3);
    require(exactLevel.allowed(), "刚好满足角色等级前置应放行");
    return blocked;
  }

  private static int verifyPassiveAndMasteryActiveCastBlocked() {
    int blocked = 0;
    for (String badType : NON_ACTIVE_TYPES) {
      GuardVerdict verdict = L059_ClassAndSkillTypeGuard.validateCastEligibility(
          "F_SCYTHE_01", 70, "ScytheBloodMastery", badType, "F_SCYTHE_01", Set.of("F_SCYTHE_01"), 5, 10, 1, 2);
      requireDenied(verdict, L059_ClassAndSkillTypeGuard.REASON_PASSIVE_FORBIDDEN,
          "非 ACTIVE 技能类型必须 100% 拒绝: " + badType);
      blocked++;
    }
    GuardVerdict nullType = L059_ClassAndSkillTypeGuard.validateCastEligibility(
        "F_SCYTHE_01", 70, "ScytheBloodMastery", null, "F_SCYTHE_01", Set.of("F_SCYTHE_01"), 5, 10, 1, 2);
    requireDenied(nullType, L059_ClassAndSkillTypeGuard.REASON_PASSIVE_FORBIDDEN, "null 技能类型必须拒绝");
    blocked++;

    GuardVerdict commonPassive = L059_ClassAndSkillTypeGuard.validateCastEligibility(
        "F_WARRIOR", 70, "COMMON_EVASION", "PASSIVE", "", Set.of(), 1, 5, 1, 1);
    requireDenied(commonPassive, L059_ClassAndSkillTypeGuard.REASON_PASSIVE_FORBIDDEN,
        "即使在 COMMON 白名单中，PASSIVE 类型也严禁进入主动施法");
    blocked++;
    return blocked;
  }

  private static int verifySqliteQuickSlotBindingAndZeroPollution() throws SQLException {
    int blocked = 0;
    try (Connection conn = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      initQuickSlotFixtureSchema(conn);
      seedQuickSlotFixtureData(conn);

      // 合法：同职业已学主动技能
      GuardVerdict validWarrior = L059_ClassAndSkillTypeGuard.validateQuickSlotSkillBinding(
          conn, 101L, "WarriorSlash");
      require(validWarrior.allowed(), "战士已学主动技能应允许绑定快捷栏");

      // 合法：显式 COMMON 白名单已学主动技能
      GuardVerdict validCommon = L059_ClassAndSkillTypeGuard.validateQuickSlotSkillBinding(
          conn, 101L, "COMMON_EVASION");
      require(validCommon.allowed(), "显式 COMMON 白名单主动技能应允许绑定快捷栏");

      // 非法用例集：被动、专精、0级、未学、跨职残留、缺失职业字段、已删除角色
      blocked += assertQuickSlotBindingRejectedAndClean(
          conn, 101L, "WarriorCritPassive", L059_ClassAndSkillTypeGuard.REASON_PASSIVE_FORBIDDEN);
      blocked += assertQuickSlotBindingRejectedAndClean(
          conn, 101L, "WarriorSwordMastery", L059_ClassAndSkillTypeGuard.REASON_PASSIVE_FORBIDDEN);
      blocked += assertQuickSlotBindingRejectedAndClean(
          conn, 101L, "WarriorZeroLevelActive", L059_ClassAndSkillTypeGuard.REASON_SKILL_NOT_LEARNED);
      blocked += assertQuickSlotBindingRejectedAndClean(
          conn, 101L, "WarriorNeverLearned", L059_ClassAndSkillTypeGuard.REASON_QUICK_SLOT_UNLEARNED);
      blocked += assertQuickSlotBindingRejectedAndClean(
          conn, 101L, "MageMeteorResidual", L059_ClassAndSkillTypeGuard.REASON_CLASS_MISMATCH);
      blocked += assertQuickSlotBindingRejectedAndClean(
          conn, 101L, "ScytheReapResidual", L059_ClassAndSkillTypeGuard.REASON_CLASS_MISMATCH);
      blocked += assertQuickSlotBindingRejectedAndClean(
          conn, 101L, "NoClassFieldSkill", L059_ClassAndSkillTypeGuard.REASON_MISSING_CLASS_CONSTRAINT);
      blocked += assertQuickSlotBindingRejectedAndClean(
          conn, 102L, "WarriorSlash", L059_ClassAndSkillTypeGuard.REASON_QUICK_SLOT_UNLEARNED);
    }
    return blocked;
  }

  private static int assertQuickSlotBindingRejectedAndClean(
      Connection conn, long characterId, String skillId, String expectedReason) throws SQLException {
    GuardVerdict verdict = L059_ClassAndSkillTypeGuard.validateQuickSlotSkillBinding(conn, characterId, skillId);
    requireDenied(verdict, expectedReason, "快捷栏绑定必须拦截: char=" + characterId + ", skill=" + skillId);

    boolean threw = false;
    try {
      attemptGuardedQuickSlotWrite(conn, characterId, skillId, 5);
    } catch (IllegalArgumentException rejected) {
      threw = true;
    }
    require(threw, "requireValidQuickSlotSkillBinding 必须抛异常阻断写入: " + skillId);
    require(countAssignedSlots(conn, characterId) == 0, "拒绝绑定后 character_skill.slot_order 必须零污染");
    require(countQuickSlotStateMarks(conn, characterId) == 0, "拒绝绑定后 character_quick_slot_state 必须零污染");
    return 1;
  }

  private static void attemptGuardedQuickSlotWrite(
      Connection conn, long characterId, String skillId, int slotOrder) throws SQLException {
    L059_ClassAndSkillTypeGuard.requireValidQuickSlotSkillBinding(conn, characterId, skillId);
    try (PreparedStatement upd = conn.prepareStatement(
        "UPDATE character_skill SET slot_order=? WHERE character_id=? AND skill_id=?")) {
      upd.setInt(1, slotOrder);
      upd.setLong(2, characterId);
      upd.setString(3, skillId);
      upd.executeUpdate();
    }
    try (PreparedStatement mark = conn.prepareStatement(
        "INSERT OR REPLACE INTO character_quick_slot_state(character_id, manually_changed) VALUES(?, 1)")) {
      mark.setLong(1, characterId);
      mark.executeUpdate();
    }
  }

  private static int verifyDeterministicFuzzBurst() {
    Random rng = new Random(20260509L);
    int blocked = 0;
    for (int i = 0; i < 1200; i++) {
      String actor = ALL_CLASSES.get(rng.nextInt(ALL_CLASSES.size()));
      String owner = ALL_CLASSES.get(rng.nextInt(ALL_CLASSES.size()));
      int mode = i % 5;
      if (mode == 0 && !actor.equals(owner)) {
        GuardVerdict v = L059_ClassAndSkillTypeGuard.validateCastEligibility(
            actor, 70, "FuzzSkill_" + i, "ACTIVE", owner, Set.of(owner), 1 + rng.nextInt(5), 10, 1, 1);
        requireDenied(v, L059_ClassAndSkillTypeGuard.REASON_CLASS_MISMATCH, "Fuzz 跨职必须拦截");
        blocked++;
      } else if (mode == 1) {
        String badType = NON_ACTIVE_TYPES.get(rng.nextInt(NON_ACTIVE_TYPES.size()));
        GuardVerdict v = L059_ClassAndSkillTypeGuard.validateCastEligibility(
            actor, 70, "FuzzPassive_" + i, badType, actor, Set.of(actor), 3, 10, 1, 1);
        requireDenied(v, L059_ClassAndSkillTypeGuard.REASON_PASSIVE_FORBIDDEN, "Fuzz 被动必须拦截");
        blocked++;
      } else if (mode == 2) {
        GuardVerdict v = L059_ClassAndSkillTypeGuard.validateCastEligibility(
            actor, 70, "FuzzMissing_" + i, "ACTIVE", "", Set.of(), 3, 10, 1, 1);
        requireDenied(v, L059_ClassAndSkillTypeGuard.REASON_MISSING_CLASS_CONSTRAINT, "Fuzz 缺失职业必须拦截");
        blocked++;
      } else if (mode == 3) {
        GuardVerdict v = L059_ClassAndSkillTypeGuard.validateCastEligibility(
            actor, 70, "FuzzZero_" + i, "ACTIVE", actor, Set.of(actor), 0, 10, 1, 1);
        requireDenied(v, L059_ClassAndSkillTypeGuard.REASON_SKILL_NOT_LEARNED, "Fuzz 0级必须拦截");
        blocked++;
      } else if (mode == 4) {
        int lv = 2 + rng.nextInt(5);
        int required = 10 + (lv - 1) * 4;
        GuardVerdict v = L059_ClassAndSkillTypeGuard.validateCastEligibility(
            actor, required - 1, "FuzzUnderLv_" + i, "ACTIVE", actor, Set.of(actor), lv, 10, 10, 4);
        requireDenied(v, L059_ClassAndSkillTypeGuard.REASON_LEVEL_PREREQUISITE_NOT_MET, "Fuzz 等级不足必须拦截");
        blocked++;
      }
    }
    require(blocked > 1000, "Fuzz 有效拦截样本数应大于 1000");
    return blocked;
  }

  private static void initQuickSlotFixtureSchema(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE ClassInfo(row_id INTEGER PRIMARY KEY, ClassType TEXT, Id TEXT)");
      st.execute("CREATE TABLE game_character(id INTEGER PRIMARY KEY, class_id INTEGER, level INTEGER, delete_at TEXT)");
      st.execute("CREATE TABLE Skill(Id TEXT PRIMARY KEY, SkillType TEXT, OwnerClassType TEXT, UsableClassTypeList TEXT)");
      st.execute("CREATE TABLE character_skill(character_id INTEGER, skill_id TEXT, level INTEGER, slot_order INTEGER)");
      st.execute("CREATE TABLE character_quick_slot_state(character_id INTEGER PRIMARY KEY, manually_changed INTEGER)");
    }
  }

  private static void seedQuickSlotFixtureData(Connection conn) throws SQLException {
    try (Statement st = conn.createStatement()) {
      st.execute("INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES (1, '101', 'F_WARRIOR_01')");
      st.execute("INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES (2, '201', 'M_MAGE_01')");
      st.execute("INSERT INTO ClassInfo(row_id, ClassType, Id) VALUES (3, '401', 'F_SCYTHE_01')");

      st.execute("INSERT INTO game_character(id, class_id, level, delete_at) VALUES (101, 101, 70, NULL)");
      st.execute("INSERT INTO game_character(id, class_id, level, delete_at) VALUES (102, 101, 70, '2026-01-01T00:00:00Z')");

      st.execute("INSERT INTO Skill VALUES ('WarriorSlash', 'ACTIVE', 'F_WARRIOR_01', 'F_WARRIOR|F_WARRIOR_01')");
      st.execute("INSERT INTO Skill VALUES ('COMMON_EVASION', 'ACTIVE', '', '')");
      st.execute("INSERT INTO Skill VALUES ('WarriorCritPassive', 'PASSIVE', 'F_WARRIOR_01', 'F_WARRIOR_01')");
      st.execute("INSERT INTO Skill VALUES ('WarriorSwordMastery', 'MASTERY', 'F_WARRIOR_01', 'F_WARRIOR_01')");
      st.execute("INSERT INTO Skill VALUES ('WarriorZeroLevelActive', 'ACTIVE', 'F_WARRIOR_01', 'F_WARRIOR_01')");
      st.execute("INSERT INTO Skill VALUES ('WarriorNeverLearned', 'ACTIVE', 'F_WARRIOR_01', 'F_WARRIOR_01')");
      st.execute("INSERT INTO Skill VALUES ('MageMeteorResidual', 'ACTIVE', 'M_MAGE_01', 'M_MAGE_01')");
      st.execute("INSERT INTO Skill VALUES ('ScytheReapResidual', 'ACTIVE', 'F_SCYTHE_01', 'F_SCYTHE_01')");
      st.execute("INSERT INTO Skill VALUES ('NoClassFieldSkill', 'ACTIVE', '', '')");

      st.execute("INSERT INTO character_skill VALUES (101, 'WarriorSlash', 5, NULL)");
      st.execute("INSERT INTO character_skill VALUES (101, 'COMMON_EVASION', 1, NULL)");
      st.execute("INSERT INTO character_skill VALUES (101, 'WarriorCritPassive', 5, NULL)");
      st.execute("INSERT INTO character_skill VALUES (101, 'WarriorSwordMastery', 5, NULL)");
      st.execute("INSERT INTO character_skill VALUES (101, 'WarriorZeroLevelActive', 0, NULL)");
      st.execute("INSERT INTO character_skill VALUES (101, 'MageMeteorResidual', 5, NULL)");
      st.execute("INSERT INTO character_skill VALUES (101, 'ScytheReapResidual', 5, NULL)");
      st.execute("INSERT INTO character_skill VALUES (101, 'NoClassFieldSkill', 5, NULL)");
      st.execute("INSERT INTO character_skill VALUES (102, 'WarriorSlash', 5, NULL)");
    }
  }

  private static int countAssignedSlots(Connection conn, long characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COUNT(*) FROM character_skill WHERE character_id=? AND slot_order IS NOT NULL")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static int countQuickSlotStateMarks(Connection conn, long characterId) throws SQLException {
    try (PreparedStatement ps = conn.prepareStatement(
        "SELECT COUNT(*) FROM character_quick_slot_state WHERE character_id=?")) {
      ps.setLong(1, characterId);
      try (ResultSet rs = ps.executeQuery()) {
        return rs.next() ? rs.getInt(1) : 0;
      }
    }
  }

  private static void requireDenied(GuardVerdict verdict, String expectedReason, String message) {
    require(!verdict.allowed(), message + " (实际被放行)");
    require(expectedReason.equals(verdict.reasonCode()),
        message + " (期望原因=" + expectedReason + ", 实际=" + verdict.reasonCode() + ")");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
