// 【模块职责】无状态纯只读模型适配层，桥接快照遥测、聚类遥测与网吧高熵门控三套 L119 模型。
// 【上游入口与下游输出】接收 L119ReadOnlySnapshotReader.SnapshotData 与可选网络元数据，输出 L119ForensicsModels 与 L119ForensicModels 输入。
// 【线程模型与不变量】无状态线程安全且零写库；统一经 L119BehaviorSignalExtractor 计算 50ms 线性分桶熵，严禁混用对数分桶熵尺度。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改动作码映射或熵提取逻辑后，须运行 L119UnifiedPipelineEndToEndTest 验证端到端契约。

package org.jfzr.forensics;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
import org.jfzr.forensics.L119BehaviorFingerprintExtractor.BehaviorFingerprint;
import org.jfzr.forensics.L119ForensicsModels.AccountTelemetry;
import org.jfzr.forensics.L119ForensicsModels.ActionEvent;
import org.jfzr.forensics.L119ForensicsModels.ActionType;
import org.jfzr.forensics.L119ForensicsModels.TransferEdge;
import org.jfzr.forensics.L119ReadOnlySnapshotReader.SnapshotData;

/**
 * Pure read-only model adapter bridging PR #1438 snapshot records, PR #1439 correlator models, and
 * PR #1440 cybercafe guard fingerprints.
 */
public final class L119SnapshotTelemetryAdapter {
  private static final int HOURS_PER_DAY = 24;
  private static final double ACTIVE_HOUR_RATIO_FLOOR = 0.05;
  private static final double ACTIVE_HOUR_ABS_FLOOR = 0.01;
  private static final Map<String, ActionType> ACTION_CODE_MAP =
      Map.of(
          L119BehaviorFingerprintExtractor.ACTION_DUNGEON_ENTER, ActionType.ENTER_STAGE,
          L119BehaviorFingerprintExtractor.ACTION_DUNGEON_EXIT, ActionType.EXIT_STAGE,
          L119BehaviorFingerprintExtractor.ACTION_QUEST_ACCEPT, ActionType.ACCEPT_QUEST,
          L119BehaviorFingerprintExtractor.ACTION_QUEST_COMPLETE, ActionType.COMPLETE_QUEST,
          L119BehaviorFingerprintExtractor.ACTION_QUEST_SUBMIT, ActionType.COMPLETE_QUEST,
          L119BehaviorFingerprintExtractor.ACTION_MERCHANT_SALE, ActionType.SELL_VENDOR);

  private L119SnapshotTelemetryAdapter() {}

  public record AccountNetworkMeta(String subnetCidr, String remoteIp, String deviceHash) {
    public static final AccountNetworkMeta EMPTY = new AccountNetworkMeta("", "", "");

    public AccountNetworkMeta {
      subnetCidr = normalizeOptional(subnetCidr);
      remoteIp = normalizeOptional(remoteIp);
      deviceHash = normalizeOptional(deviceHash);
    }
  }

  public record AdaptedSnapshot(
      List<AccountTelemetry> accounts,
      List<TransferEdge> transfers,
      Map<String, BehaviorFingerprint> snapshotFingerprints,
      int skippedActionCount,
      int skippedTransferCount) {
    public AdaptedSnapshot {
      accounts = List.copyOf(Objects.requireNonNull(accounts, "accounts"));
      transfers = List.copyOf(Objects.requireNonNull(transfers, "transfers"));
      Objects.requireNonNull(snapshotFingerprints, "snapshotFingerprints");
      snapshotFingerprints = Collections.unmodifiableMap(new LinkedHashMap<>(snapshotFingerprints));
    }
  }

  public static AdaptedSnapshot adaptSnapshot(SnapshotData snapshot) {
    return adaptSnapshot(snapshot, Map.of());
  }

  public static AdaptedSnapshot adaptSnapshot(
      SnapshotData snapshot, Map<String, AccountNetworkMeta> networkMeta) {
    Objects.requireNonNull(snapshot, "snapshot");
    Map<String, AccountNetworkMeta> safeMeta = networkMeta == null ? Map.of() : networkMeta;
    List<L119ReadOnlySnapshotReader.AccountTelemetry> sortedAccounts =
        sortSnapshotAccounts(snapshot.accountTelemetry());

    List<AccountTelemetry> adaptedAccounts = new ArrayList<>(sortedAccounts.size());
    Map<String, BehaviorFingerprint> fingerprints = new LinkedHashMap<>();
    int skippedActions = 0;

    for (L119ReadOnlySnapshotReader.AccountTelemetry source : sortedAccounts) {
      String accountId = String.valueOf(source.accountId());
      BehaviorFingerprint fp =
          L119BehaviorFingerprintExtractor.extract(source.accountId(), source.events());
      fingerprints.put(accountId, fp);

      EventConversion converted = convertSnapshotEvents(source.events());
      skippedActions += converted.skippedCount();
      AccountNetworkMeta meta = safeMeta.getOrDefault(accountId, AccountNetworkMeta.EMPTY);
      adaptedAccounts.add(
          new AccountTelemetry(
              accountId,
              meta.subnetCidr(),
              meta.deviceHash(),
              converted.events(),
              fp.hourlyActivity()));
    }

    TransferAggregation transferAgg = aggregateTransfers(snapshot.transferEdges());
    return new AdaptedSnapshot(
        adaptedAccounts,
        transferAgg.edges(),
        fingerprints,
        skippedActions,
        transferAgg.skippedCount());
  }

  public static ActionType mapActionCode(String actionCode) {
    if (actionCode == null) {
      return null;
    }
    return ACTION_CODE_MAP.get(actionCode);
  }

  public static L119ForensicModels.BehaviorFingerprint extractGuardFingerprint(
      AccountTelemetry telemetry) {
    Objects.requireNonNull(telemetry, "telemetry");
    List<ActionEvent> events = telemetry.events();
    long[] timestamps = new long[events.size()];
    for (int i = 0; i < events.size(); i++) {
      timestamps[i] = events.get(i).timestampMs();
    }
    Arrays.sort(timestamps);
    double onlineRatio24h = computeOnlineRatio24h(telemetry.hourlyActivity24(), timestamps);
    return L119BehaviorSignalExtractor.extract(telemetry.accountId(), timestamps, onlineRatio24h);
  }

  public static L119ForensicModels.AccountProfile toGuardProfile(
      AccountTelemetry telemetry, AccountNetworkMeta meta, double onlineRatio24h) {
    Objects.requireNonNull(telemetry, "telemetry");
    String remoteIp = resolveRemoteIp(telemetry, meta);
    String deviceHash = resolveDeviceHash(telemetry, meta);
    double clampedOnline = Math.max(0.0, Math.min(1.0, onlineRatio24h));
    return new L119ForensicModels.AccountProfile(
        telemetry.accountId(), remoteIp, deviceHash, clampedOnline);
  }

  private static List<L119ReadOnlySnapshotReader.AccountTelemetry> sortSnapshotAccounts(
      Map<Long, L119ReadOnlySnapshotReader.AccountTelemetry> rawAccounts) {
    List<L119ReadOnlySnapshotReader.AccountTelemetry> list = new ArrayList<>(rawAccounts.values());
    list.sort(Comparator.comparing(acc -> String.valueOf(acc.accountId())));
    return list;
  }

  private static EventConversion convertSnapshotEvents(
      List<L119BehaviorFingerprintExtractor.ActionEvent> rawEvents) {
    List<ActionEvent> converted = new ArrayList<>(rawEvents.size());
    int skipped = 0;
    for (L119BehaviorFingerprintExtractor.ActionEvent event : rawEvents) {
      ActionType mapped = mapActionCode(event.actionCode());
      if (mapped == null) {
        skipped++;
        continue;
      }
      if (event.timestampMs() < 0L) {
        skipped++;
        continue;
      }
      converted.add(new ActionEvent(event.timestampMs(), mapped, event.actionCode()));
    }
    return new EventConversion(converted, skipped);
  }

  private static TransferAggregation aggregateTransfers(
      List<L119ReadOnlySnapshotReader.TransferEdge> rawEdges) {
    Map<TransferPairKey, TransferCounter> counters = new TreeMap<>();
    int skipped = 0;
    for (L119ReadOnlySnapshotReader.TransferEdge edge : rawEdges) {
      if (edge.fromAccountId() == edge.toAccountId() || edge.amount() <= 0L) {
        skipped++;
        continue;
      }
      TransferPairKey key =
          new TransferPairKey(
              String.valueOf(edge.fromAccountId()), String.valueOf(edge.toAccountId()));
      TransferCounter counter = counters.computeIfAbsent(key, ignored -> new TransferCounter());
      counter.add(edge.amount());
    }
    List<TransferEdge> result = new ArrayList<>(counters.size());
    for (Map.Entry<TransferPairKey, TransferCounter> entry : counters.entrySet()) {
      TransferPairKey key = entry.getKey();
      TransferCounter counter = entry.getValue();
      result.add(new TransferEdge(key.fromId(), key.toId(), counter.sumAmount, counter.count));
    }
    return new TransferAggregation(result, skipped);
  }

  private static double computeOnlineRatio24h(double[] hourlyActivity24, long[] timestamps) {
    int activeHours = countActiveHoursFromVector(hourlyActivity24);
    if (activeHours == 0 && timestamps.length > 0) {
      activeHours = countActiveHoursFromTimestamps(timestamps);
    }
    return (double) activeHours / HOURS_PER_DAY;
  }

  private static int countActiveHoursFromVector(double[] hourly) {
    double maxVal = 0.0;
    for (double v : hourly) {
      if (v > maxVal) {
        maxVal = v;
      }
    }
    if (maxVal <= ACTIVE_HOUR_ABS_FLOOR) {
      return 0;
    }
    double floor = Math.max(ACTIVE_HOUR_ABS_FLOOR, maxVal * ACTIVE_HOUR_RATIO_FLOOR);
    int active = 0;
    for (double v : hourly) {
      if (v >= floor) {
        active++;
      }
    }
    return active;
  }

  private static int countActiveHoursFromTimestamps(long[] timestamps) {
    boolean[] active = new boolean[HOURS_PER_DAY];
    int count = 0;
    for (long ts : timestamps) {
      int hour = Instant.ofEpochMilli(ts).atOffset(ZoneOffset.UTC).getHour();
      if (!active[hour]) {
        active[hour] = true;
        count++;
      }
    }
    return count;
  }

  private static String resolveRemoteIp(AccountTelemetry telemetry, AccountNetworkMeta meta) {
    if (meta != null && !meta.remoteIp().isEmpty()) {
      return meta.remoteIp();
    }
    String cidr = telemetry.subnetCidr();
    if (cidr.isEmpty()) {
      return "";
    }
    int slash = cidr.indexOf('/');
    return slash > 0 ? cidr.substring(0, slash) : cidr;
  }

  private static String resolveDeviceHash(AccountTelemetry telemetry, AccountNetworkMeta meta) {
    if (!telemetry.deviceHash().isEmpty()) {
      return telemetry.deviceHash();
    }
    return meta == null ? "" : meta.deviceHash();
  }

  private static String normalizeOptional(String value) {
    return value == null ? "" : value.trim();
  }

  private record EventConversion(List<ActionEvent> events, int skippedCount) {}

  private record TransferAggregation(List<TransferEdge> edges, int skippedCount) {}

  private record TransferPairKey(String fromId, String toId)
      implements Comparable<TransferPairKey> {
    @Override
    public int compareTo(TransferPairKey other) {
      int cmp = fromId.compareTo(other.fromId);
      return cmp != 0 ? cmp : toId.compareTo(other.toId);
    }
  }

  private static final class TransferCounter {
    long sumAmount;
    int count;

    void add(long amount) {
      if (Long.MAX_VALUE - sumAmount < amount) {
        sumAmount = Long.MAX_VALUE;
      } else {
        sumAmount += amount;
      }
      count++;
    }
  }
}
