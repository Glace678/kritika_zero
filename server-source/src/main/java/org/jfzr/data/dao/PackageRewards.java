// 【模块职责】按原始候选、等级、职业和数量选择礼包奖励。
// 【上游入口与下游输出】PackageClaims 交入已解析源数据，本模块只计算选择结果。
// 【线程模型与不变量】不访问数据库；保留权重、数量及选择分支原语义。
// 【安全修改指南（供人类与轻量 AI 阅读）】同时覆盖随机礼包、选择礼包、未知修饰和空候选。
package org.jfzr.data.dao;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map.Entry;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.ToIntFunction;
import java.util.random.RandomGenerator;
import org.jfzr.data.dao.ConsumableUseDao.SelectionIssue;

final class PackageRewards {
  private PackageRewards() {}

  record PackagePlan(
      SelectionIssue issue, String unsupportedReason, long requiredGold, Map<String, Integer> requiredKeys) {
    static PackagePlan ok() {
      return new PackagePlan(SelectionIssue.NONE, "", 0L, Map.of());
    }
    static PackagePlan ok(long gold, Map<String, Integer> keys) {
      return new PackagePlan(SelectionIssue.NONE, "", gold, keys);
    }
    static PackagePlan issue(SelectionIssue issue) {
      return new PackagePlan(issue, "", 0L, Map.of());
    }
    static PackagePlan unsupported(String reason) {
      return new PackagePlan(SelectionIssue.NONE, reason, 0L, Map.of());
    }
  }

  static PackagePlan packageItems(
      QuestRulesDao.Value inputValue, String charClass, int charLevel, int openCount,
      Map<String, Integer> picks, boolean viaPackageRoute, Map<String, Integer> pending) {
    return packageItems(
        inputValue, charClass, charLevel, openCount, picks, viaPackageRoute, pending, null);
  }

  static PackagePlan packageItems(
      QuestRulesDao.Value inputValue, String charClass, int charLevel, int openCount,
      Map<String, Integer> picks, boolean viaPackageRoute, Map<String, Integer> pending,
      ToIntFunction<String> keyInventoryCounter) {
    String pkgType = inputValue.value("ItemPackageType").trim().toUpperCase(java.util.Locale.ROOT);
    String openType = inputValue.value("ItemPackageOpenType").trim().toUpperCase(java.util.Locale.ROOT);
    if (!Set.of("", "NORMAL", "SELECTION", "FIREWORK", "FEVER").contains(pkgType)
        || !Set.of("", "NORMAL", "EQUIPMENT", "CASH").contains(openType)) {
      return PackagePlan.unsupported("Unsupported package type: " + pkgType + "/" + openType);
    }
    boolean isSelection = "SELECTION".equals(pkgType);
    List<QuestRulesDao.Value> branch =
        selectEligibleBranch(inputValue.child("PackageLists").children(), charLevel);
    if (branch.isEmpty()) {
      return PackagePlan.unsupported("No eligible package branch for level " + charLevel);
    }
    QuestRulesDao.Value chosen = chooseBranchByKeys(branch, openCount, keyInventoryCounter);
    if (!chosen.child("RemainLockExpirationRange").empty()) {
      return PackagePlan.unsupported("Package has unverified lock-expiration modifier");
    }
    return evaluatePackageBranch(
        chosen, charClass, openCount, picks, viaPackageRoute, isSelection, pending);
  }

  private static QuestRulesDao.Value chooseBranchByKeys(
      List<QuestRulesDao.Value> branches, int openCount, ToIntFunction<String> keyInventoryCounter) {
    if (branches.size() <= 1 || keyInventoryCounter == null) {
      return branches.getFirst();
    }
    for (QuestRulesDao.Value candidate : branches) {
      if (hasRequiredKeys(candidate, openCount, keyInventoryCounter)) {
        return candidate;
      }
    }
    return branches.getFirst();
  }

  private static boolean hasRequiredKeys(
      QuestRulesDao.Value candidate, int openCount, ToIntFunction<String> keyInventoryCounter) {
    for (Entry<String, Integer> req : readRequiredKeys(candidate).entrySet()) {
      int need;
      try {
        need = Math.multiplyExact(req.getValue(), openCount);
      } catch (ArithmeticException overflow) {
        return false;
      }
      if (keyInventoryCounter.applyAsInt(req.getKey()) < need) {
        return false;
      }
    }
    return true;
  }

  static List<QuestRulesDao.Value> selectEligibleBranch(
      List<QuestRulesDao.Value> branches, int charLevel) {
    List<QuestRulesDao.Value> emptyKeyMatches = new ArrayList<>();
    List<QuestRulesDao.Value> keyedMatches = new ArrayList<>();
    for (QuestRulesDao.Value b : branches) {
      if (!levelRangeMatches(b.child("LevelRange"), charLevel)) {
        continue;
      }
      if (b.child("RequireItemIds").empty()) {
        emptyKeyMatches.add(b);
      } else {
        keyedMatches.add(b);
      }
    }
    return !emptyKeyMatches.isEmpty() ? List.of(emptyKeyMatches.getFirst()) : keyedMatches;
  }

  static boolean levelRangeMatches(QuestRulesDao.Value range, int level) {
    if (range.empty()) {
      return true;
    }
    String[] parts = range.text().replace("(", "").replace(")", "").split(",");
    if (parts.length != 2) {
      return false;
    }
    int lo = Integer.parseInt(parts[0].trim());
    int hi = Integer.parseInt(parts[1].trim());
    return (lo <= 0 || level >= lo) && (hi <= 0 || level <= hi);
  }

  static PackagePlan evaluatePackageBranch(
      QuestRulesDao.Value branch, String charClass, int openCount, Map<String, Integer> picks,
      boolean viaPackageRoute, boolean isSelection, Map<String, Integer> pending) {
    long requiredGold = Math.max(0L, branch.number("RequiredGold", 0L));
    Map<String, Integer> requiredKeys = readRequiredKeys(branch);
    long selectionsPerPkg = branch.number("SelectionCount", 0L);
    Map<String, Integer> selectMap = new LinkedHashMap<>();
    List<Map<String, Integer>> pools = new ArrayList<>();
    List<Double> weights = new ArrayList<>();
    double totalWeight = 0.0;
    for (QuestRulesDao.Value candidate : branch.child("ContainedItems").children()) {
      double w = appendPackageCandidate(candidate, charClass, isSelection, selectMap, pools, weights);
      if (w < 0.0) {
        return PackagePlan.unsupported("Unsupported package candidate modifier");
      }
      totalWeight += w;
    }
    if (isSelection) {
      if (!viaPackageRoute) {
        return PackagePlan.issue(SelectionIssue.PACKAGE_ROUTE_REQUIRED);
      }
      long perPkg = selectionsPerPkg;
      if (perPkg < 1L) {
        perPkg = selectMap.isEmpty() ? 0L : 1L;
      }
      PackagePlan plan = planSelectedPackageItems(picks, openCount, pending, selectMap, perPkg);
      return plan.issue() == SelectionIssue.NONE && plan.unsupportedReason().isEmpty()
          ? PackagePlan.ok(requiredGold, requiredKeys)
          : plan;
    }
    if (!picks.isEmpty()) {
      return PackagePlan.issue(SelectionIssue.UNEXPECTED_FOR_DIRECT);
    }
    if (pools.isEmpty()) {
      return PackagePlan.unsupported("No matching package reward candidates");
    }
    if (totalWeight > 0.0) {
      pruneZeroWeightCandidates(pools, weights);
    }
    if (!Double.isFinite(totalWeight) || totalWeight <= 0.0) {
      totalWeight = equalizeWeights(weights);
    }
    rewardRandomPackageDraws(openCount, pending, pools, weights, totalWeight);
    return PackagePlan.ok(requiredGold, requiredKeys);
  }

  private static void pruneZeroWeightCandidates(
      List<Map<String, Integer>> pools, List<Double> weights) {
    for (int i = weights.size() - 1; i >= 0; i--) {
      if (weights.get(i) <= 0.0) {
        weights.remove(i);
        pools.remove(i);
      }
    }
  }

  static Map<String, Integer> readRequiredKeys(QuestRulesDao.Value branch) {
    int count = Math.max(1, Math.toIntExact(branch.number("RequireItemCount", 1L)));
    Map<String, Integer> keys = new LinkedHashMap<>();
    for (String id : branch.child("RequireItemIds").strings()) {
      if (id != null && !id.isBlank()) {
        keys.merge(id, count, Math::addExact);
      }
    }
    return Map.copyOf(keys);
  }

  static double equalizeWeights(List<Double> weights) {
    for (int i = 0; i < weights.size(); i++) {
      weights.set(i, 1.0);
    }
    return weights.size();
  }

  static double appendPackageCandidate(
      QuestRulesDao.Value value2, String charClass, boolean isSelection,
      Map<String, Integer> selectMap, List<Map<String, Integer>> pools, List<Double> weights) {
    String probText = value2.value("Probability");
    double prob = probText.isBlank() ? 1.0 : Double.parseDouble(probText);
    if (!Double.isFinite(prob) || prob < 0.0) {
      return -1.0;
    }
    String infoType = value2.value("InfoType").trim().toUpperCase(java.util.Locale.ROOT);
    if (infoType.isEmpty()) {
      infoType = "DEFAULT";
    }
    if (!Set.of("DEFAULT", "CLASS", "CLASS_BASESTATUS").contains(infoType)) {
      return -1.0;
    }
    QuestRulesDao.Value itemList = resolveCandidateItems(value2, infoType, charClass);
    if (itemList == null) {
      return 0.0;
    }
    if (hasUnknownCandidateField(value2)) {
      return -1.0;
    }
    return collectCandidateItems(itemList, isSelection, selectMap, pools, weights, prob);
  }

  static QuestRulesDao.Value resolveCandidateItems(
      QuestRulesDao.Value candidate, String infoType, String charClass) {
    QuestRulesDao.Value classBranch = candidate.child("ItemIdForClass");
    if (classBranch.empty()) {
      return "DEFAULT".equals(infoType) ? candidate.child("ItemList") : null;
    }
    for (QuestRulesDao.Value branch : classBranch.children()) {
      boolean match = branch.child("ClassList").strings().stream()
          .anyMatch(c -> c != null && c.equalsIgnoreCase(charClass));
      if (match) {
        return branch.child("ItemList");
      }
    }
    return null;
  }

  static boolean hasUnknownCandidateField(QuestRulesDao.Value candidate) {
    Set<String> allowed =
        Set.of("InfoType", "Probability", "ItemList", "ItemIdForClass", "IsJackPot", "PreviewItems");
    return candidate.children().stream()
        .anyMatch(child -> !allowed.contains(child.name()) && !child.empty());
  }

  static double collectCandidateItems(
      QuestRulesDao.Value itemList, boolean isSelection, Map<String, Integer> selectMap,
      List<Map<String, Integer>> pools, List<Double> weights, double prob) {
    LinkedHashMap<String, Integer> entryMap = new LinkedHashMap<>();
    for (QuestRulesDao.Value item : itemList.children()) {
      String id = item.value("Id");
      int count = Math.toIntExact(item.number("Count", 0L));
      boolean badField = item.children().stream()
          .anyMatch(c -> !Set.of("Id", "Count").contains(c.name()) && !c.empty());
      if (id.isBlank() || count <= 0 || badField) {
        return -1.0;
      }
      entryMap.merge(id, count, Math::addExact);
    }
    if (entryMap.isEmpty()) {
      return 0.0;
    }
    if (isSelection) {
      if (prob == 0.0) {
        return 0.0;
      }
      for (Entry<String, Integer> entry : entryMap.entrySet()) {
        Integer existing = selectMap.putIfAbsent(entry.getKey(), entry.getValue());
        if (existing != null && !existing.equals(entry.getValue())) {
          return -1.0;
        }
      }
    }
    pools.add(Map.copyOf(entryMap));
    weights.add(prob);
    return prob;
  }

  static void rewardRandomPackageDraws(
      int index,
      Map<String, Integer> inputLookup,
      List<Map<String, Integer>> currentEntries,
      List<Double> localEntries,
      double amount) {
    rewardRandomPackageDraws(
        index, inputLookup, currentEntries, localEntries, amount, ThreadLocalRandom.current());
  }

  static void rewardRandomPackageDraws(
      int index,
      Map<String, Integer> inputLookup,
      List<Map<String, Integer>> currentEntries,
      List<Double> localEntries,
      double amount,
      RandomGenerator random) {
    for (int currentIndex = 0; currentIndex < index; currentIndex++) {
      double nextDouble = random.nextDouble(amount);
      double currentAmount = 0.0;
      int number = -1;
      int lastPositive = -1;

      for (int localIndex = 0; localIndex < localEntries.size(); localIndex++) {
        double weight = localEntries.get(localIndex);
        if (weight > 0.0) {
          lastPositive = localIndex;
        }
        currentAmount += weight;
        if (weight > 0.0 && nextDouble < currentAmount) {
          number = localIndex;
          break;
        }
      }
      if (number < 0 && lastPositive < 0) {
        throw new IllegalStateException("No positive-weight package candidate available");
      }
      if (number < 0) {
        number = lastPositive;
      }
      for (Entry<String, Integer> entry : currentEntries.get(number).entrySet()) {
        inputLookup.merge(entry.getKey(), entry.getValue(), Math::addExact);
      }
    }
  }

  static PackagePlan planSelectedPackageItems(
      Map<String, Integer> lookup,
      int index,
      Map<String, Integer> pending,
      Map<String, Integer> candidates,
      long selectionsPerPackage) {
    if (selectionsPerPackage < 1L) {
      return PackagePlan.unsupported("Missing selected-item count");
    }
    long choices = 0L;
    for (var selection : lookup.entrySet()) {
      Integer unit = candidates.get(selection.getKey());
      Integer quantity = selection.getValue();
      if (unit == null || unit < 1 || quantity == null || quantity < 1 || quantity % unit != 0) {
        return PackagePlan.issue(SelectionIssue.INVALID_ITEM_OR_QUANTITY);
      }
      choices = Math.addExact(choices, (long) (quantity / unit));
    }
    if (choices != Math.multiplyExact(selectionsPerPackage, index)) {
      return PackagePlan.issue(SelectionIssue.COUNT_MISMATCH);
    }
    pending.putAll(lookup);
    return PackagePlan.ok();
  }
}
