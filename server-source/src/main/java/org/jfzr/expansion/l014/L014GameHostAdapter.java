// 【模块职责】为游戏服共享宿主提供 L014 同型签名薄门面，收敛工单路由、举报毫秒归一、称号结算发包与宠物可用挑选契约转换。
// 【上游入口与下游输出】供 Phase9GameplayRouter、PlayerSubmissionStore、StageClearRewards、P12ProgressionMiscService 与 Phase9WirePetGarden 次日 2 行挂载调用。
// 【线程模型与不变量】无共享可变状态，线程安全；禁止复制宿主业务逻辑，保持现网鉴权守卫与满包兜底能力不回退。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更方法签名或错误映射后，运行 L014WiringContractCompileTest 验证宿主契约兼容性。

package org.jfzr.expansion.l014;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import org.jfzr.data.Database;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.AuthoritativeStageClearEvent;
import org.jfzr.expansion.l014.L014HiddenAchievementEvaluator.EvaluationOutcome;
import org.jfzr.expansion.l014.L014PetitionGuardService.ReportRecord;
import org.jfzr.expansion.l014.L014TitleSyncCoordinator.ExpireSyncResult;
import org.jfzr.feature.ContractAndLuckyService.ActionResult;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Thin host-contract facade aligning L014 expansion services with live game-server host signatures.
 */
public final class L014GameHostAdapter {
  private static final Logger LOG = LoggerFactory.getLogger(L014GameHostAdapter.class);

  /** Matches {@code PlayerSubmissionStore.MILLIS_THRESHOLD} for epoch-ms vs epoch-sec detection. */
  public static final long MILLIS_THRESHOLD = 100_000_000_000L;

  private static final L014HiddenAchievementEvaluator DEFAULT_ACHIEVEMENT_EVALUATOR =
      new L014HiddenAchievementEvaluator();

  private L014GameHostAdapter() {}

  // ---------------------------------------------------------------------------
  // 1. Phase9GameplayRouter: 0xCF2E / 0xC50F unified dispatch after WearSync.selected
  // ---------------------------------------------------------------------------

  /** Returns {@code true} for petition opcodes handled by L014 ({@code 0xCF2E} and {@code 0xC50F}). */
  public static boolean isPetitionOpcode(int opcode) {
    return L014PetitionWireCodec.supportsRequestOpcode(opcode);
  }

  /**
   * Handles {@code 0xCF2E}/{@code 0xC50F} strictly after {@code WearSync.selected(ctx,
   * clientSession)} in {@code Phase9GameplayRouter.handle(...)}.
   *
   * <p>Supersedes {@code Phase9WireTown.petition} for {@code 0xC50F} so there is no double-wiring.
   */
  public static boolean tryHandlePetitionAfterWearSync(
      GameContext ctx, Session clientSession, Packet inputPacket) {
    if (ctx == null
        || clientSession == null
        || inputPacket == null
        || clientSession.isRevoked()
        || clientSession.characterId() <= 0
        || !isPetitionOpcode(inputPacket.opcode())) {
      return false;
    }
    return L014PetitionPacketHandler.tryHandle(ctx, clientSession, inputPacket);
  }

  // ---------------------------------------------------------------------------
  // 2. PlayerSubmissionStore.report: epoch ms/s normalization + exception-free ActionResult
  // ---------------------------------------------------------------------------

  /** Normalizes epoch milliseconds (>= {@value #MILLIS_THRESHOLD}) to epoch seconds. */
  public static long toEpochSeconds(long rawTimestamp) {
    return rawTimestamp >= MILLIS_THRESHOLD ? rawTimestamp / 1000L : rawTimestamp;
  }

  /**
   * Drop-in adapter for {@code PlayerSubmissionStore.report(Database, long, String, int, String,
   * long)} that normalizes millisecond timestamps to seconds and wraps all failures into {@link
   * ActionResult} without throwing.
   */
  public static ActionResult submitReport(
      Database db, long reporter, String target, int category, String reason, long now) {
    if (db == null || reporter <= 0L || now <= 0L) {
      return new ActionResult(false, "invalid_report", Map.of());
    }
    long nowSec = toEpochSeconds(now);
    if (nowSec <= 0L) {
      return new ActionResult(false, "invalid_report", Map.of());
    }
    try {
      ReportRecord record =
          L014PetitionGuardService.submitReport(db, reporter, target, category, reason, nowSec);
      return new ActionResult(
          true,
          "submitted",
          Map.of(
              "ReportId", record.reportId(),
              "TargetName", record.targetName(),
              "Category", record.category()));
    } catch (IllegalStateException ex) {
      String msg = ex.getMessage() == null ? "" : ex.getMessage().toLowerCase(Locale.ROOT);
      if (msg.contains("duplicate")) {
        return new ActionResult(false, "duplicate_report", Map.of());
      }
      return new ActionResult(false, "rate_limited", Map.of());
    } catch (IllegalArgumentException ex) {
      return new ActionResult(false, "invalid_report", Map.of());
    } catch (SQLException ex) {
      String msg = ex.getMessage() == null ? "" : ex.getMessage().toUpperCase(Locale.ROOT);
      if (msg.contains("UNIQUE")) {
        return new ActionResult(false, "duplicate_report", Map.of());
      }
      LOG.warn("[L014-Report] submitReport SQL error reporter={}", reporter, ex);
      return new ActionResult(false, "internal_error", Map.of());
    } catch (RuntimeException ex) {
      LOG.warn("[L014-Report] submitReport unexpected error reporter={}", reporter, ex);
      return new ActionResult(false, "internal_error", Map.of());
    }
  }

  // ---------------------------------------------------------------------------
  // 3. StageClearRewards: GameContext.sendPacket(clientSession, frame) callback adapter
  // ---------------------------------------------------------------------------

  /**
   * Evaluates authoritative stage-clear hidden achievements and dispatches post-commit frames
   * ({@code 0xE4FA}/{@code 0x297C}) via {@code ctx.sendPacket(clientSession, frame)}.
   */
  public static EvaluationOutcome evaluateAndDispatchStageClear(
      GameContext ctx, Session clientSession, AuthoritativeStageClearEvent event) {
    if (ctx == null || ctx.database() == null || clientSession == null || event == null) {
      return EvaluationOutcome.rejected();
    }
    return evaluateAndDispatchStageClear(
        DEFAULT_ACHIEVEMENT_EVALUATOR,
        ctx.database(),
        event,
        frame -> ctx.sendPacket(clientSession, frame));
  }

  /** Testable overload accepting an explicit evaluator and frame sink. */
  public static EvaluationOutcome evaluateAndDispatchStageClear(
      L014HiddenAchievementEvaluator evaluator,
      Database db,
      AuthoritativeStageClearEvent event,
      Consumer<Packet> frameSender) {
    if (evaluator == null || db == null || event == null) {
      return EvaluationOutcome.rejected();
    }
    try {
      EvaluationOutcome outcome = evaluator.onAuthoritativeStageClear(db, event);
      if (frameSender != null && outcome.committed()) {
        for (Packet frame : outcome.postCommitFrames()) {
          frameSender.accept(frame);
        }
      }
      return outcome;
    } catch (Exception ex) {
      LOG.warn(
          "[L014-Achievement] stage clear evaluation failed char={} stage={}",
          event.characterId(),
          event.stageId(),
          ex);
      return EvaluationOutcome.rejected();
    }
  }

  // ---------------------------------------------------------------------------
  // 4. Phase9WirePetGarden.pickAvailablePet: nullable String wrapper
  // ---------------------------------------------------------------------------

  /**
   * Drop-in adapter for {@code Phase9WirePetGarden.pickAvailablePet(Connection, long)}, unwrapping
   * {@code Optional<String>} to {@code String} (or {@code null} when no account pet is idle).
   */
  public static String pickAvailablePet(Connection connection, long owner) throws SQLException {
    return L014PetMutexArbiter.pickAccountAvailablePet(connection, owner).orElse(null);
  }

  // ---------------------------------------------------------------------------
  // 5. P12ProgressionMiscService: 0x9484 TitleSystem sync with GameContext
  // ---------------------------------------------------------------------------

  /**
   * Thin helper for {@code P12ProgressionMiscService.handleWave4AuxiliarySystems} on {@code
   * "TitleSystem"} ({@code 0x9484}) once {@code GameContext} is threaded through from {@code
   * P12WaveHandlers.applyBusinessLogic}.
   */
  public static ExpireSyncResult handleTitleExpired0x9484(
      L014TitleSyncCoordinator coordinator, GameContext context, Session clientSession) {
    if (coordinator == null || context == null || clientSession == null) {
      return null;
    }
    return coordinator.handleTitleExpired0x9484(
        context, clientSession, Instant.now().getEpochSecond());
  }
}
