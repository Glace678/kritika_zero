// 【模块职责】只读核验 SessionVillagePose 坐标上限与掉落边界一致性，以及榜单回包字段与 p12_wire_schemas.tsv 的契约对齐性。
// 【上游入口与下游输出】供 L061 回归契约诊断测试与解冻窗口巡检调用；仅查询内存常量与编解码元数据，不修改业务状态或数据库。
// 【线程模型与不变量】无状态纯只读工具类；所有返回集合均为不可变副本，探测 Pose 校验使用隔离临时会话，零副作用。
// 【安全修改指南（供人类与轻量 AI 阅读）】调整榜单协议表或坐标上限后运行 L061_RegressionContractAuditTest 复核对齐结果。

package org.jfzr.redteam.guards;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jfzr.fairplay.FairPlayReportBridge;
import org.jfzr.feature.P12CombatStageService;
import org.jfzr.net.aoi.VillageMotionFields;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/**
 * Read-only contract auditor for L061 pose-bound hardening and stage-ranking wire schemas.
 */
public final class L061_WireAndPoseContractGuard {
  public static final int S2C_SEARCH_ARENA_RANK = 2884;
  public static final int S2C_SEARCH_MONSTER_WAVE_RANK = 12051;
  public static final int S2C_ARENA_RANK_LIST = 53940;
  public static final int S2C_MONSTER_WAVE_RANK_LIST = 32883;
  public static final String FIELD_UPDATE_DATE_TIME = "UpdateDateTime";
  private static final String STRUCT_HEADER_TYPE = "struct_hdr";

  private static final Set<String> ARENA_SEARCH_WRITTEN_FIELDS =
      orderedSet(
          "Result",
          "RankNumber",
          "OidPlayer",
          "PlayerId",
          "Level",
          "AttackPowerForSecond",
          "Point",
          FIELD_UPDATE_DATE_TIME,
          "ClearSectorCount",
          "TotalCount",
          "IsOvercome",
          "ClassType");

  private static final Set<String> MONSTER_WAVE_SEARCH_WRITTEN_FIELDS =
      orderedSet(
          "Result",
          "RankNumber",
          "OidPlayer",
          "PlayerId",
          "Level",
          "AttackPowerForSecond",
          "Point",
          FIELD_UPDATE_DATE_TIME,
          "IsOvercome",
          "ClassType");

  private static final Set<String> ARENA_LIST_WRITTEN_FIELDS =
      orderedSet(
          "Result",
          "TotalRankCount",
          "PageIndex",
          "PageCount",
          "RankNumber",
          "OidPlayer",
          "PlayerId",
          "Level",
          "AttackPowerForSecond",
          "Point",
          FIELD_UPDATE_DATE_TIME,
          "ClearSectorCount",
          "TotalCount",
          "IsOvercome",
          "ClassType",
          "IsMyRank",
          "Top100RankList");

  private static final Set<String> MONSTER_WAVE_LIST_WRITTEN_FIELDS =
      orderedSet(
          "Result",
          "TotalRankCount",
          "PageIndex",
          "PageCount",
          "RankNumber",
          "OidPlayer",
          "PlayerId",
          "Level",
          "AttackPowerForSecond",
          "Point",
          FIELD_UPDATE_DATE_TIME,
          "IsOvercome",
          "ClassType",
          "IsMyRank",
          "Top100RankList");

  public record PoseBoundVerdict(
      boolean poseAccepted,
      String poseError,
      boolean fairPlayWithinBounds,
      boolean consistent,
      String summary) {}

  public record WireFieldContractReport(
      int c2sOpcode,
      int s2cOpcode,
      String s2cMessage,
      String serializeVa,
      String onPacketVa,
      Set<String> declaredFields,
      Set<String> writtenFields,
      Set<String> droppedWrittenFields,
      Set<String> missingDeclaredFields,
      boolean aligned) {}

  private L061_WireAndPoseContractGuard() {}

  /** Returns the world coordinate ceiling enforced by {@code SessionVillagePose.MAX_SCENE_COORD}. */
  public static double worldCoordLimit() {
    return VillageMotionFields.DEFAULT_MAX_WORLD_COORD;
  }

  /**
   * Probes {@code Session.scenePosition} on an isolated ephemeral session and compares it with
   * {@link FairPlayReportBridge#isWithinBounds(float[])} used by {@code MonsterLootSync.pickup}.
   */
  public static PoseBoundVerdict auditPoseAndLootBounds(float[] candidate) {
    Session probe = new Session("l061-pose-audit", null, Stage.GAME);
    boolean poseAccepted = true;
    String poseError = "";
    try {
      probe.scenePosition(candidate == null ? null : candidate.clone());
    } catch (IllegalArgumentException rejected) {
      poseAccepted = false;
      poseError = rejected.getMessage() == null ? "IllegalArgumentException" : rejected.getMessage();
    }
    boolean fairPlayOk = FairPlayReportBridge.isWithinBounds(candidate);
    boolean consistent = !(fairPlayOk && !poseAccepted);
    String summary = describePoseVerdict(candidate, poseAccepted, fairPlayOk, poseError);
    return new PoseBoundVerdict(poseAccepted, poseError, fairPlayOk, consistent, summary);
  }

  /** Returns true when {@code Session.scenePosition} rejects the candidate as out-of-bounds. */
  public static boolean isExpectedOutOfBoundsPoseRejection(float[] candidate) {
    PoseBoundVerdict verdict = auditPoseAndLootBounds(candidate);
    return !verdict.poseAccepted() && !verdict.fairPlayWithinBounds();
  }

  /**
   * Returns the immutable field set written by {@code StageRankingStore.writeSearchRankOverrides}
   * and {@code StageRankingStore.writeRankEntryFields}.
   */
  public static Set<String> expectedRankingSearchWrittenFields(boolean isMonsterWave) {
    return isMonsterWave ? MONSTER_WAVE_SEARCH_WRITTEN_FIELDS : ARENA_SEARCH_WRITTEN_FIELDS;
  }

  /**
   * Returns the immutable field set written by {@code StageRankingStore.writeListRankOverrides}
   * for non-empty pages.
   */
  public static Set<String> expectedRankingListWrittenFields(boolean isMonsterWave) {
    return isMonsterWave ? MONSTER_WAVE_LIST_WRITTEN_FIELDS : ARENA_LIST_WRITTEN_FIELDS;
  }

  /** Audits S2C 2884 ({@code SearchPlayerFromArenaRank}) against {@code p12_wire_schemas.tsv}. */
  public static WireFieldContractReport auditArenaSearchContract() {
    return auditRouteFieldContract(
        P12CombatStageService.OP_SEARCH_ARENA_RANK, ARENA_SEARCH_WRITTEN_FIELDS);
  }

  /** Audits S2C 12051 ({@code SearchPlayerFromMonsterWaveRank}) against {@code p12_wire_schemas.tsv}. */
  public static WireFieldContractReport auditMonsterWaveSearchContract() {
    return auditRouteFieldContract(
        P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK, MONSTER_WAVE_SEARCH_WRITTEN_FIELDS);
  }

  /** Audits S2C 53940 ({@code ArenaRankList}) against {@code p12_wire_schemas.tsv}. */
  public static WireFieldContractReport auditArenaListContract() {
    return auditRouteFieldContract(
        P12CombatStageService.OP_REQUEST_ARENA_RANK, ARENA_LIST_WRITTEN_FIELDS);
  }

  /** Audits S2C 32883 ({@code MonsterWaveRankList}) against {@code p12_wire_schemas.tsv}. */
  public static WireFieldContractReport auditMonsterWaveListContract() {
    return auditRouteFieldContract(
        P12CombatStageService.OP_MONSTER_WAVE_RANK, MONSTER_WAVE_LIST_WRITTEN_FIELDS);
  }

  /** Audits all four stage ranking routes (search 2884/12051 and list 53940/32883). */
  public static Map<Integer, WireFieldContractReport> auditAllStageRankingContracts() {
    Map<Integer, WireFieldContractReport> reports = new LinkedHashMap<>();
    addReport(reports, auditArenaSearchContract());
    addReport(reports, auditMonsterWaveSearchContract());
    addReport(reports, auditArenaListContract());
    addReport(reports, auditMonsterWaveListContract());
    return Collections.unmodifiableMap(reports);
  }

  /**
   * Compares a writer's override key set against the non-header field declarations in
   * {@code /p12_wire_schemas.tsv} for the given C2S opcode.
   */
  public static WireFieldContractReport auditRouteFieldContract(
      int c2sOpcode, Set<String> writtenFields) {
    Objects.requireNonNull(writtenFields, "writtenFields");
    P12BinaryWireCodec.RouteSchema route = P12BinaryWireCodec.route(c2sOpcode);
    if (route == null || !route.emitsReply()) {
      throw new IllegalArgumentException("Unknown or non-reply P12 route: " + c2sOpcode);
    }
    Set<String> declared = extractDeclaredValueFields(route.fields());
    Set<String> writtenCopy = Collections.unmodifiableSet(new LinkedHashSet<>(writtenFields));
    Set<String> dropped = diff(writtenCopy, declared);
    Set<String> missing = diff(declared, writtenCopy);
    boolean aligned = dropped.isEmpty() && missing.isEmpty();
    return new WireFieldContractReport(
        route.c2sOpcode(),
        route.s2cOpcode(),
        route.s2cMessage(),
        route.serializeVa(),
        route.onPacketVa(),
        declared,
        writtenCopy,
        dropped,
        missing,
        aligned);
  }

  private static Set<String> extractDeclaredValueFields(List<P12BinaryWireCodec.FieldSpec> specs) {
    LinkedHashSet<String> names = new LinkedHashSet<>();
    for (P12BinaryWireCodec.FieldSpec spec : specs) {
      if (!STRUCT_HEADER_TYPE.equals(spec.type())) {
        names.add(spec.name());
      }
    }
    return Collections.unmodifiableSet(names);
  }

  private static Set<String> diff(Set<String> source, Set<String> subtract) {
    LinkedHashSet<String> result = new LinkedHashSet<>();
    for (String item : source) {
      if (!subtract.contains(item)) {
        result.add(item);
      }
    }
    return Collections.unmodifiableSet(result);
  }

  private static String describePoseVerdict(
      float[] candidate, boolean poseAccepted, boolean fairPlayOk, String poseError) {
    if (candidate == null) {
      return "NULL_POSE_REJECTED_BY_LOOT_BOUNDS";
    }
    if (poseAccepted && fairPlayOk) {
      return "BOTH_ACCEPT";
    }
    if (!poseAccepted && !fairPlayOk) {
      return "BOTH_REJECT:" + poseError;
    }
    if (poseAccepted) {
      return "POSE_ACCEPT_LOOT_REJECT_STRICT_Y";
    }
    return "INCONSISTENT_POSE_REJECT_LOOT_ACCEPT:" + poseError;
  }

  private static void addReport(
      Map<Integer, WireFieldContractReport> reports, WireFieldContractReport report) {
    reports.put(report.s2cOpcode(), report);
  }

  private static Set<String> orderedSet(String... items) {
    LinkedHashSet<String> set = new LinkedHashSet<>();
    Collections.addAll(set, items);
    return Collections.unmodifiableSet(set);
  }
}
