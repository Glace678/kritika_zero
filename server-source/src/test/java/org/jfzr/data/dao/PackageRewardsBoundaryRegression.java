// 【模块职责】定向回归校验 PackageRewards 零权重过滤、随机兜底、重复条目总量及职业分支 fail-closed。
// 【上游入口与下游输出】同包直调 PackageRewards 静态入口与 QuestRulesDao 解析器，不触碰数据库或生产存档。
// 【线程模型与不变量】纯内存单线程确定性断言；覆盖异常边界与正常 DEFAULT/分职业礼包兼容。
// 【安全修改指南（供人类与轻量 AI 阅读）】以 java -ea org.jfzr.data.dao.PackageRewardsBoundaryRegression 运行。
package org.jfzr.data.dao;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.random.RandomGenerator;
import org.jfzr.data.dao.ConsumableUseDao.SelectionIssue;
import org.jfzr.data.dao.PackageRewards.PackagePlan;

public final class PackageRewardsBoundaryRegression {
  private PackageRewardsBoundaryRegression() {}

  public static void main(String[] args) throws Exception {
    testSelectionRejectsZeroProbabilityCandidate();
    testRandomZeroWeightTailAndAllZeroDrawGuard();
    testDuplicateItemListEntriesUseMergedTotalInSelectMap();
    testClassBranchFailClosedWithoutItemIdForClass();
    testValidDefaultAndClassPackagesUnchanged();
    System.out.println("PASS PackageRewardsBoundaryRegression");
  }

  private static void testSelectionRejectsZeroProbabilityCandidate() throws Exception {
    String xml =
        "<item type=\"Apple::Sdb::ItemPackageInfo\">"
            + "<ItemPackageType type=\"wstring\" value=\"SELECTION\"/>"
            + "<ItemPackageOpenType type=\"wstring\" value=\"NORMAL\"/>"
            + "<PackageLists type=\"array\"><item>"
            + "<SelectionCount type=\"int\" value=\"1\"/>"
            + "<ContainedItems type=\"array\">"
            + "<item><InfoType type=\"wstring\" value=\"DEFAULT\"/>"
            + "<Probability type=\"double\" value=\"1.0\"/>"
            + "<ItemList type=\"array\"><item>"
            + "<Id type=\"wstring\" value=\"ALLOWED_ITEM\"/>"
            + "<Count type=\"int\" value=\"2\"/></item></ItemList></item>"
            + "<item><InfoType type=\"wstring\" value=\"DEFAULT\"/>"
            + "<Probability type=\"double\" value=\"0.0\"/>"
            + "<ItemList type=\"array\"><item>"
            + "<Id type=\"wstring\" value=\"DISABLED_ZERO_ITEM\"/>"
            + "<Count type=\"int\" value=\"1\"/></item></ItemList></item>"
            + "</ContainedItems></item></PackageLists></item>";
    QuestRulesDao.Value rule = QuestRulesDao.parse(xml);

    Map<String, Integer> pendingZero = new LinkedHashMap<>();
    PackagePlan zeroPlan = PackageRewards.packageItems(
        rule, "WARRIOR", 40, 1, Map.of("DISABLED_ZERO_ITEM", 1), true, pendingZero);
    check(zeroPlan.issue() == SelectionIssue.INVALID_ITEM_OR_QUANTITY && pendingZero.isEmpty(),
        "Selection package must reject Probability=0.0 candidate, got: " + zeroPlan);

    Map<String, Integer> pendingOk = new LinkedHashMap<>();
    PackagePlan okPlan = PackageRewards.packageItems(
        rule, "WARRIOR", 40, 1, Map.of("ALLOWED_ITEM", 2), true, pendingOk);
    check(okPlan.issue() == SelectionIssue.NONE && okPlan.unsupportedReason().isEmpty()
            && Integer.valueOf(2).equals(pendingOk.get("ALLOWED_ITEM")),
        "Selection package must still allow positive-weight candidate, got: " + okPlan);

    String allZeroSelectionXml =
        "<item type=\"Apple::Sdb::ItemPackageInfo\">"
            + "<ItemPackageType type=\"wstring\" value=\"SELECTION\"/>"
            + "<ItemPackageOpenType type=\"wstring\" value=\"NORMAL\"/>"
            + "<PackageLists type=\"array\"><item>"
            + "<ContainedItems type=\"array\">"
            + "<item><InfoType type=\"wstring\" value=\"DEFAULT\"/>"
            + "<Probability type=\"double\" value=\"0.0\"/>"
            + "<ItemList type=\"array\"><item>"
            + "<Id type=\"wstring\" value=\"ONLY_ZERO_ITEM\"/>"
            + "<Count type=\"int\" value=\"1\"/></item></ItemList></item>"
            + "</ContainedItems></item></PackageLists></item>";
    Map<String, Integer> pendingAllZero = new LinkedHashMap<>();
    PackagePlan allZeroPlan = PackageRewards.packageItems(
        QuestRulesDao.parse(allZeroSelectionXml), "WARRIOR", 40, 1,
        Map.of("ONLY_ZERO_ITEM", 1), true, pendingAllZero);
    check((!allZeroPlan.unsupportedReason().isEmpty() || allZeroPlan.issue() != SelectionIssue.NONE)
            && pendingAllZero.isEmpty(),
        "All-zero selection package must refuse selection, got: " + allZeroPlan);
  }

  private static void testRandomZeroWeightTailAndAllZeroDrawGuard() throws Exception {
    List<Map<String, Integer>> pools = List.of(
        Map.of("FIRST_POS", 1), Map.of("LAST_POS", 1), Map.of("TAIL_ZERO", 1));
    List<Double> weights = List.of(0.1, 0.2, 0.0);
    double sum = 0.1 + 0.2;
    RandomGenerator exactBoundRandom = new RandomGenerator() {
      @Override
      public long nextLong() {
        return Long.MAX_VALUE;
      }

      @Override
      public double nextDouble(double bound) {
        return bound;
      }
    };
    Map<String, Integer> pending = new LinkedHashMap<>();
    PackageRewards.rewardRandomPackageDraws(10, pending, pools, weights, sum, exactBoundRandom);
    check(Integer.valueOf(10).equals(pending.get("LAST_POS"))
            && !pending.containsKey("TAIL_ZERO"),
        "Boundary draw must fall back to LAST_POS and never hit TAIL_ZERO, got: " + pending);

    boolean threw = false;
    try {
      PackageRewards.rewardRandomPackageDraws(
          1, new LinkedHashMap<>(),
          List.of(Map.of("ZERO_A", 1), Map.of("ZERO_B", 1)),
          List.of(0.0, 0.0), 1.0, exactBoundRandom);
    } catch (IllegalStateException expected) {
      threw = true;
    }
    check(threw, "rewardRandomPackageDraws must throw IllegalStateException when no weight > 0");

    // End-to-end random package with mixed positive + trailing 0.0 weight must prune 0.0 candidate.
    String mixedXml =
        "<item type=\"Apple::Sdb::ItemPackageInfo\">"
            + "<ItemPackageType type=\"wstring\" value=\"NORMAL\"/>"
            + "<ItemPackageOpenType type=\"wstring\" value=\"NORMAL\"/>"
            + "<PackageLists type=\"array\"><item><ContainedItems type=\"array\">"
            + "<item><InfoType type=\"wstring\" value=\"DEFAULT\"/>"
            + "<Probability type=\"double\" value=\"0.1\"/>"
            + "<ItemList type=\"array\"><item><Id type=\"wstring\" value=\"POS_A\"/>"
            + "<Count type=\"int\" value=\"1\"/></item></ItemList></item>"
            + "<item><InfoType type=\"wstring\" value=\"DEFAULT\"/>"
            + "<Probability type=\"double\" value=\"0.2\"/>"
            + "<ItemList type=\"array\"><item><Id type=\"wstring\" value=\"POS_B\"/>"
            + "<Count type=\"int\" value=\"1\"/></item></ItemList></item>"
            + "<item><InfoType type=\"wstring\" value=\"DEFAULT\"/>"
            + "<Probability type=\"double\" value=\"0.0\"/>"
            + "<ItemList type=\"array\"><item><Id type=\"wstring\" value=\"FORBIDDEN_ZERO\"/>"
            + "<Count type=\"int\" value=\"1\"/></item></ItemList></item>"
            + "</ContainedItems></item></PackageLists></item>";
    Map<String, Integer> pendingMixed = new LinkedHashMap<>();
    PackagePlan mixedPlan = PackageRewards.packageItems(
        QuestRulesDao.parse(mixedXml), "WARRIOR", 40, 200, Map.of(), true, pendingMixed);
    check(mixedPlan.issue() == SelectionIssue.NONE && mixedPlan.unsupportedReason().isEmpty()
            && !pendingMixed.containsKey("FORBIDDEN_ZERO")
            && pendingMixed.values().stream().mapToInt(Integer::intValue).sum() == 200,
        "Mixed random package must never draw 0.0 weight candidate, got: " + pendingMixed);

    // All-zero random package still preserves equalizeWeights fallback (e.g. legacy FIREWORK/JackPot).
    String allZeroRandomXml =
        "<item type=\"Apple::Sdb::ItemPackageInfo\">"
            + "<ItemPackageType type=\"wstring\" value=\"FIREWORK\"/>"
            + "<ItemPackageOpenType type=\"wstring\" value=\"EQUIPMENT\"/>"
            + "<PackageLists type=\"array\"><item><ContainedItems type=\"array\">"
            + "<item><InfoType type=\"wstring\" value=\"DEFAULT\"/>"
            + "<Probability type=\"double\" value=\"0.0\"/>"
            + "<ItemList type=\"array\"><item><Id type=\"wstring\" value=\"LEGACY_EQ_ITEM\"/>"
            + "<Count type=\"int\" value=\"1\"/></item></ItemList></item>"
            + "</ContainedItems></item></PackageLists></item>";
    Map<String, Integer> pendingEq = new LinkedHashMap<>();
    PackagePlan eqPlan = PackageRewards.packageItems(
        QuestRulesDao.parse(allZeroRandomXml), "WARRIOR", 40, 2, Map.of(), false, pendingEq);
    check(eqPlan.issue() == SelectionIssue.NONE && eqPlan.unsupportedReason().isEmpty()
            && Integer.valueOf(2).equals(pendingEq.get("LEGACY_EQ_ITEM")),
        "All-zero random package must preserve equalizeWeights fallback, got: " + pendingEq);
  }

  private static void testDuplicateItemListEntriesUseMergedTotalInSelectMap() throws Exception {
    String dupSameCandidateXml =
        "<item type=\"Apple::Sdb::ItemPackageInfo\">"
            + "<ItemPackageType type=\"wstring\" value=\"SELECTION\"/>"
            + "<ItemPackageOpenType type=\"wstring\" value=\"NORMAL\"/>"
            + "<PackageLists type=\"array\"><item>"
            + "<SelectionCount type=\"int\" value=\"1\"/>"
            + "<ContainedItems type=\"array\"><item>"
            + "<InfoType type=\"wstring\" value=\"DEFAULT\"/>"
            + "<Probability type=\"double\" value=\"1.0\"/>"
            + "<ItemList type=\"array\">"
            + "<item><Id type=\"wstring\" value=\"POTION\"/><Count type=\"int\" value=\"2\"/></item>"
            + "<item><Id type=\"wstring\" value=\"POTION\"/><Count type=\"int\" value=\"3\"/></item>"
            + "</ItemList></item></ContainedItems></item></PackageLists></item>";
    QuestRulesDao.Value dupRule = QuestRulesDao.parse(dupSameCandidateXml);

    Map<String, Integer> pendingMerged = new LinkedHashMap<>();
    PackagePlan mergedOk = PackageRewards.packageItems(
        dupRule, "WARRIOR", 40, 1, Map.of("POTION", 5), true, pendingMerged);
    check(mergedOk.issue() == SelectionIssue.NONE && mergedOk.unsupportedReason().isEmpty()
            && Integer.valueOf(5).equals(pendingMerged.get("POTION")),
        "Selection with merged total 5 must succeed, got: " + mergedOk);

    Map<String, Integer> pendingSingle = new LinkedHashMap<>();
    PackagePlan singleReject = PackageRewards.packageItems(
        dupRule, "WARRIOR", 40, 1, Map.of("POTION", 2), true, pendingSingle);
    check(singleReject.issue() == SelectionIssue.INVALID_ITEM_OR_QUANTITY
            && pendingSingle.isEmpty(),
        "Selection with unmerged single-entry count 2 must be rejected, got: " + singleReject);

    String conflictCandidatesXml =
        "<item type=\"Apple::Sdb::ItemPackageInfo\">"
            + "<ItemPackageType type=\"wstring\" value=\"SELECTION\"/>"
            + "<ItemPackageOpenType type=\"wstring\" value=\"NORMAL\"/>"
            + "<PackageLists type=\"array\"><item>"
            + "<SelectionCount type=\"int\" value=\"1\"/>"
            + "<ContainedItems type=\"array\">"
            + "<item><InfoType type=\"wstring\" value=\"DEFAULT\"/>"
            + "<Probability type=\"double\" value=\"1.0\"/>"
            + "<ItemList type=\"array\">"
            + "<item><Id type=\"wstring\" value=\"POTION\"/><Count type=\"int\" value=\"2\"/></item>"
            + "<item><Id type=\"wstring\" value=\"POTION\"/><Count type=\"int\" value=\"3\"/></item>"
            + "</ItemList></item>"
            + "<item><InfoType type=\"wstring\" value=\"DEFAULT\"/>"
            + "<Probability type=\"double\" value=\"1.0\"/>"
            + "<ItemList type=\"array\">"
            + "<item><Id type=\"wstring\" value=\"POTION\"/><Count type=\"int\" value=\"4\"/></item>"
            + "</ItemList></item>"
            + "</ContainedItems></item></PackageLists></item>";
    Map<String, Integer> pendingConflict = new LinkedHashMap<>();
    PackagePlan conflictPlan = PackageRewards.packageItems(
        QuestRulesDao.parse(conflictCandidatesXml), "WARRIOR", 40, 1,
        Map.of("POTION", 5), true, pendingConflict);
    check(!conflictPlan.unsupportedReason().isEmpty() && pendingConflict.isEmpty(),
        "Conflicting merged totals across candidates must be rejected, got: " + conflictPlan);
  }

  private static void testClassBranchFailClosedWithoutItemIdForClass() throws Exception {
    for (String infoType : List.of("CLASS", "CLASS_BASESTATUS")) {
      String xml =
          "<item type=\"Apple::Sdb::ItemPackageInfo\">"
              + "<ItemPackageType type=\"wstring\" value=\"NORMAL\"/>"
              + "<ItemPackageOpenType type=\"wstring\" value=\"NORMAL\"/>"
              + "<PackageLists type=\"array\"><item><ContainedItems type=\"array\">"
              + "<item><InfoType type=\"wstring\" value=\"" + infoType + "\"/>"
              + "<Probability type=\"double\" value=\"1.0\"/>"
              + "<ItemList type=\"array\"><item>"
              + "<Id type=\"wstring\" value=\"LEAKED_GENERIC_ITEM\"/>"
              + "<Count type=\"int\" value=\"1\"/></item></ItemList></item>"
              + "</ContainedItems></item></PackageLists></item>";
      QuestRulesDao.Value rule = QuestRulesDao.parse(xml);
      QuestRulesDao.Value candidate = rule.child("PackageLists").children().getFirst()
          .child("ContainedItems").children().getFirst();
      check(PackageRewards.resolveCandidateItems(candidate, infoType, "WARRIOR") == null,
          infoType + " without ItemIdForClass must resolve to null");

      Map<String, Integer> pending = new LinkedHashMap<>();
      PackagePlan plan = PackageRewards.packageItems(
          rule, "WARRIOR", 40, 1, Map.of(), false, pending);
      check(!plan.unsupportedReason().isEmpty() && pending.isEmpty(),
          infoType + " without ItemIdForClass must fail closed, got: " + plan);
    }
  }

  private static void testValidDefaultAndClassPackagesUnchanged() throws Exception {
    String defaultXml =
        "<item type=\"Apple::Sdb::ItemPackageInfo\">"
            + "<ItemPackageType type=\"wstring\" value=\"NORMAL\"/>"
            + "<ItemPackageOpenType type=\"wstring\" value=\"NORMAL\"/>"
            + "<PackageLists type=\"array\"><item><ContainedItems type=\"array\">"
            + "<item><InfoType type=\"wstring\" value=\"DEFAULT\"/>"
            + "<Probability type=\"double\" value=\"1.0\"/>"
            + "<ItemList type=\"array\"><item>"
            + "<Id type=\"wstring\" value=\"DEFAULT_REWARD\"/>"
            + "<Count type=\"int\" value=\"3\"/></item></ItemList></item>"
            + "</ContainedItems></item></PackageLists></item>";
    Map<String, Integer> pendingDefault = new LinkedHashMap<>();
    PackagePlan defaultPlan = PackageRewards.packageItems(
        QuestRulesDao.parse(defaultXml), "WARRIOR", 40, 2, Map.of(), false, pendingDefault);
    check(defaultPlan.issue() == SelectionIssue.NONE && defaultPlan.unsupportedReason().isEmpty()
            && Integer.valueOf(6).equals(pendingDefault.get("DEFAULT_REWARD")),
        "Normal DEFAULT package must remain unchanged, got: " + pendingDefault);

    String validClassXml =
        "<item type=\"Apple::Sdb::ItemPackageInfo\">"
            + "<ItemPackageType type=\"wstring\" value=\"NORMAL\"/>"
            + "<ItemPackageOpenType type=\"wstring\" value=\"NORMAL\"/>"
            + "<PackageLists type=\"array\"><item><ContainedItems type=\"array\">"
            + "<item><InfoType type=\"wstring\" value=\"CLASS_BASESTATUS\"/>"
            + "<Probability type=\"double\" value=\"1.0\"/>"
            + "<ItemIdForClass type=\"array\"><item>"
            + "<ClassList type=\"array\"><item type=\"wstring\" value=\"warrior\"/></ClassList>"
            + "<ItemList type=\"array\"><item>"
            + "<Id type=\"wstring\" value=\"WARRIOR_BLADE\"/>"
            + "<Count type=\"int\" value=\"1\"/></item></ItemList></item>"
            + "</ItemIdForClass></item></ContainedItems></item></PackageLists></item>";
    QuestRulesDao.Value classRule = QuestRulesDao.parse(validClassXml);
    Map<String, Integer> pendingWarrior = new LinkedHashMap<>();
    PackagePlan warriorPlan = PackageRewards.packageItems(
        classRule, "WARRIOR", 40, 1, Map.of(), false, pendingWarrior);
    check(warriorPlan.issue() == SelectionIssue.NONE && warriorPlan.unsupportedReason().isEmpty()
            && Integer.valueOf(1).equals(pendingWarrior.get("WARRIOR_BLADE")),
        "Valid CLASS_BASESTATUS package must reward matching class, got: " + pendingWarrior);

    Map<String, Integer> pendingRogue = new LinkedHashMap<>();
    PackagePlan roguePlan = PackageRewards.packageItems(
        classRule, "ROGUE", 40, 1, Map.of(), false, pendingRogue);
    check(!roguePlan.unsupportedReason().isEmpty() && pendingRogue.isEmpty(),
        "Valid CLASS_BASESTATUS package must reject unmatched class, got: " + roguePlan);
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError("FAIL: " + message);
    }
  }
}
