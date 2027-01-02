// 【模块职责】无状态只读基线构造器，执行单账号中位代表值去重聚合与紧邻十分位局部回退（含顶配默认保护）。
// 【上游入口与下游输出】接收只读通关样本列表，输出不可变分桶分层基线映射供 L118SparseSafeOutlierDetector 消费。
// 【线程模型与不变量】无状态线程安全；单账号在基线计算中权重恒为 1，严禁跨全量 1..10 十分位混叠。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整回退门槛或顶配保护开关后须运行 L118SparseSafeOutlierDetectorTest 验证。

package org.jfzr.forensics;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;

public final class L118HierarchicalBaselineBuilder {
  private record ParentBucketKey(String stageId, String difficulty, String classType) {}

  private record CandidatePool(
      List<L118StageClearSample_PR1487> samples, Set<Integer> includedDeciles) {}

  /**
   * 稀疏安全基线构造配置。
   * 注意：allowTopDecileDownwardFallback 默认 false，因为 decile == 10 顶配存在显著非线性战力跃升；
   * 仅在显式开启时允许向下借用 decile == 9，且仅建议用于低置信度人工复核而非自动惩罚。
   */
  public record Config(
      int minExactDistinctAccounts,
      int minExactSamples,
      int minAdjacentDistinctAccounts,
      int minAdjacentSamples,
      boolean allowTopDecileDownwardFallback,
      boolean excludeTopDecileFromAdjacent,
      double minMadLogClearTime,
      double minMadEffectiveDps,
      double minMadSkillCasts) {

    public Config {
      requirePositiveInt(minExactDistinctAccounts, "minExactDistinctAccounts");
      requirePositiveInt(minExactSamples, "minExactSamples");
      requirePositiveInt(minAdjacentDistinctAccounts, "minAdjacentDistinctAccounts");
      requirePositiveInt(minAdjacentSamples, "minAdjacentSamples");
      requirePositiveFinite(minMadLogClearTime, "minMadLogClearTime");
      requirePositiveFinite(minMadEffectiveDps, "minMadEffectiveDps");
      requirePositiveFinite(minMadSkillCasts, "minMadSkillCasts");
    }

    public static Config defaults() {
      return new Config(10, 15, 10, 15, false, true, 0.03, 1.0, 0.5);
    }

    private static void requirePositiveInt(int value, String field) {
      if (value < 1) {
        throw new IllegalArgumentException(field + " must be >= 1: " + value);
      }
    }

    private static void requirePositiveFinite(double value, String field) {
      if (!Double.isFinite(value) || value <= 0.0) {
        throw new IllegalArgumentException(field + " must be finite and > 0: " + value);
      }
    }
  }

  private final Config config;

  public L118HierarchicalBaselineBuilder() {
    this(Config.defaults());
  }

  public L118HierarchicalBaselineBuilder(Config config) {
    this.config = Objects.requireNonNull(config, "config");
  }

  public Config config() {
    return config;
  }

  public Map<L118StageClearSample_PR1487.BucketKey, L118BaselineTier.L118HierarchicalBaseline>
      buildBaselines(List<L118StageClearSample_PR1487> samples) {
    Objects.requireNonNull(samples, "samples");
    if (samples.isEmpty()) {
      return Map.of();
    }
    Map<L118StageClearSample_PR1487.BucketKey, List<L118StageClearSample_PR1487>> exactBuckets =
        new LinkedHashMap<>();
    Map<ParentBucketKey, Map<Integer, List<L118StageClearSample_PR1487>>> parentIndex =
        new HashMap<>();
    indexSamples(samples, exactBuckets, parentIndex);

    Map<L118StageClearSample_PR1487.BucketKey, L118BaselineTier.L118HierarchicalBaseline> result =
        new LinkedHashMap<>(exactBuckets.size() * 2);
    for (Map.Entry<L118StageClearSample_PR1487.BucketKey, List<L118StageClearSample_PR1487>>
        entry : exactBuckets.entrySet()) {
      L118StageClearSample_PR1487.BucketKey key = entry.getKey();
      result.put(key, resolveSingleBucket(key, entry.getValue(), parentIndex));
    }
    return Collections.unmodifiableMap(result);
  }

  private static void indexSamples(
      List<L118StageClearSample_PR1487> samples,
      Map<L118StageClearSample_PR1487.BucketKey, List<L118StageClearSample_PR1487>> exactBuckets,
      Map<ParentBucketKey, Map<Integer, List<L118StageClearSample_PR1487>>> parentIndex) {
    for (L118StageClearSample_PR1487 sample : samples) {
      Objects.requireNonNull(sample, "sample element must not be null");
      L118StageClearSample_PR1487.BucketKey key = sample.bucketKey();
      exactBuckets.computeIfAbsent(key, ignored -> new ArrayList<>()).add(sample);
      ParentBucketKey parentKey =
          new ParentBucketKey(sample.stageId(), sample.difficulty(), sample.classType());
      parentIndex
          .computeIfAbsent(parentKey, ignored -> new HashMap<>())
          .computeIfAbsent(sample.combatPowerDecile(), ignored -> new ArrayList<>())
          .add(sample);
    }
  }

  private L118BaselineTier.L118HierarchicalBaseline resolveSingleBucket(
      L118StageClearSample_PR1487.BucketKey key,
      List<L118StageClearSample_PR1487> exactSamples,
      Map<ParentBucketKey, Map<Integer, List<L118StageClearSample_PR1487>>> parentIndex) {
    Map<Long, List<L118StageClearSample_PR1487>> exactByAccount = groupByAccount(exactSamples);
    int exactDistinct = exactByAccount.size();
    int exactRaw = exactSamples.size();
    if (exactDistinct >= config.minExactDistinctAccounts()
        && exactRaw >= config.minExactSamples()) {
      L118BucketBaseline baseline = computeAccountRepresentativeBaseline(key, exactByAccount);
      return new L118BaselineTier.L118HierarchicalBaseline(
          key,
          L118BaselineTier.EXACT_BUCKET,
          Set.of(key.combatPowerDecile()),
          exactDistinct,
          exactRaw,
          baseline);
    }

    int decile = key.combatPowerDecile();
    if (decile == L118StageClearSample_PR1487.MAX_DECILE
        && !config.allowTopDecileDownwardFallback()) {
      return insufficient(key, exactDistinct, exactRaw);
    }

    return resolveAdjacentOrInsufficient(key, exactDistinct, exactRaw, parentIndex);
  }

  private L118BaselineTier.L118HierarchicalBaseline resolveAdjacentOrInsufficient(
      L118StageClearSample_PR1487.BucketKey key,
      int exactDistinct,
      int exactRaw,
      Map<ParentBucketKey, Map<Integer, List<L118StageClearSample_PR1487>>> parentIndex) {
    List<Integer> candidateDeciles = allowedAdjacentDeciles(key.combatPowerDecile());
    ParentBucketKey parentKey =
        new ParentBucketKey(key.stageId(), key.difficulty(), key.classType());
    Map<Integer, List<L118StageClearSample_PR1487>> decileMap = parentIndex.get(parentKey);
    if (decileMap == null) {
      return insufficient(key, exactDistinct, exactRaw);
    }

    CandidatePool pool = collectCandidatePool(decileMap, candidateDeciles);
    Map<Long, List<L118StageClearSample_PR1487>> adjByAccount = groupByAccount(pool.samples());
    int adjDistinct = adjByAccount.size();
    int adjRaw = pool.samples().size();
    if (adjDistinct >= config.minAdjacentDistinctAccounts()
        && adjRaw >= config.minAdjacentSamples()) {
      L118BucketBaseline baseline = computeAccountRepresentativeBaseline(key, adjByAccount);
      return new L118BaselineTier.L118HierarchicalBaseline(
          key,
          L118BaselineTier.ADJACENT_DECILE_BUCKET,
          pool.includedDeciles(),
          adjDistinct,
          adjRaw,
          baseline);
    }
    return insufficient(key, exactDistinct, exactRaw);
  }

  private List<Integer> allowedAdjacentDeciles(int decile) {
    if (decile == L118StageClearSample_PR1487.MAX_DECILE) {
      return List.of(decile - 1, decile);
    }
    List<Integer> candidates = new ArrayList<>(3);
    if (decile > L118StageClearSample_PR1487.MIN_DECILE) {
      candidates.add(decile - 1);
    }
    candidates.add(decile);
    int upper = decile + 1;
    boolean upperAllowed =
        upper <= L118StageClearSample_PR1487.MAX_DECILE
            && !(config.excludeTopDecileFromAdjacent()
                && upper == L118StageClearSample_PR1487.MAX_DECILE);
    if (upperAllowed) {
      candidates.add(upper);
    }
    return candidates;
  }

  private static CandidatePool collectCandidatePool(
      Map<Integer, List<L118StageClearSample_PR1487>> decileMap, List<Integer> candidateDeciles) {
    List<L118StageClearSample_PR1487> merged = new ArrayList<>();
    Set<Integer> included = new TreeSet<>();
    for (int d : candidateDeciles) {
      List<L118StageClearSample_PR1487> group = decileMap.get(d);
      if (group != null && !group.isEmpty()) {
        merged.addAll(group);
        included.add(d);
      }
    }
    return new CandidatePool(merged, included);
  }

  private static L118BaselineTier.L118HierarchicalBaseline insufficient(
      L118StageClearSample_PR1487.BucketKey key, int exactDistinct, int exactRaw) {
    return new L118BaselineTier.L118HierarchicalBaseline(
        key,
        L118BaselineTier.INSUFFICIENT_BASELINE,
        Set.of(key.combatPowerDecile()),
        exactDistinct,
        exactRaw,
        null);
  }

  private static Map<Long, List<L118StageClearSample_PR1487>> groupByAccount(
      List<L118StageClearSample_PR1487> samples) {
    Map<Long, List<L118StageClearSample_PR1487>> byAccount = new LinkedHashMap<>();
    for (L118StageClearSample_PR1487 sample : samples) {
      byAccount.computeIfAbsent(sample.accountId(), ignored -> new ArrayList<>()).add(sample);
    }
    return byAccount;
  }

  private L118BucketBaseline computeAccountRepresentativeBaseline(
      L118StageClearSample_PR1487.BucketKey key,
      Map<Long, List<L118StageClearSample_PR1487>> byAccount) {
    int accountCount = byAccount.size();
    double[] repLogTimes = new double[accountCount];
    double[] repDps = new double[accountCount];
    double[] repCasts = new double[accountCount];
    double[] repDmgPerCast = new double[accountCount];

    int idx = 0;
    for (List<L118StageClearSample_PR1487> runs : byAccount.values()) {
      fillAccountRepresentative(runs, idx, repLogTimes, repDps, repCasts, repDmgPerCast);
      idx++;
    }
    return buildBaselineFromRepresentatives(
        key, accountCount, repLogTimes, repDps, repCasts, repDmgPerCast);
  }

  private static void fillAccountRepresentative(
      List<L118StageClearSample_PR1487> runs,
      int idx,
      double[] repLogTimes,
      double[] repDps,
      double[] repCasts,
      double[] repDmgPerCast) {
    int n = runs.size();
    double[] logTimes = new double[n];
    double[] dpsValues = new double[n];
    double[] castCounts = new double[n];
    double[] dmgPerCast = new double[n];
    for (int i = 0; i < n; i++) {
      L118StageClearSample_PR1487 sample = runs.get(i);
      logTimes[i] = sample.logClearTime();
      dpsValues[i] = sample.effectiveDps();
      castCounts[i] = sample.skillCastCount();
      dmgPerCast[i] = sample.damagePerCast();
    }
    repLogTimes[idx] = L118ForensicsMath.median(logTimes);
    repDps[idx] = L118ForensicsMath.median(dpsValues);
    repCasts[idx] = L118ForensicsMath.median(castCounts);
    repDmgPerCast[idx] = L118ForensicsMath.median(dmgPerCast);
  }

  private L118BucketBaseline buildBaselineFromRepresentatives(
      L118StageClearSample_PR1487.BucketKey key,
      int accountCount,
      double[] repLogTimes,
      double[] repDps,
      double[] repCasts,
      double[] repDmgPerCast) {
    Arrays.sort(repLogTimes);
    Arrays.sort(repDps);
    Arrays.sort(repCasts);
    Arrays.sort(repDmgPerCast);

    double medLogTime = L118ForensicsMath.medianOfSorted(repLogTimes);
    double madLogTime =
        L118ForensicsMath.scaledMad(repLogTimes, medLogTime, config.minMadLogClearTime());
    double p01Ms = Math.exp(medLogTime - L118ForensicsMath.NORMAL_P01_Z * madLogTime);
    double medDps = L118ForensicsMath.medianOfSorted(repDps);
    double madDps = L118ForensicsMath.scaledMad(repDps, medDps, config.minMadEffectiveDps());
    double medCasts = L118ForensicsMath.medianOfSorted(repCasts);
    double madCasts = L118ForensicsMath.scaledMad(repCasts, medCasts, config.minMadSkillCasts());
    double medDmgPerCast = L118ForensicsMath.medianOfSorted(repDmgPerCast);
    double madDmgPerCast =
        L118ForensicsMath.scaledMad(repDmgPerCast, medDmgPerCast, config.minMadEffectiveDps());

    return new L118BucketBaseline(
        key,
        accountCount,
        medLogTime,
        madLogTime,
        p01Ms,
        medDps,
        madDps,
        medCasts,
        madCasts,
        medDmgPerCast,
        madDmgPerCast);
  }
}
