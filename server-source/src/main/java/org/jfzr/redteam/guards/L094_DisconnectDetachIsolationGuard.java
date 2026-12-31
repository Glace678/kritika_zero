// 【模块职责】提供基于会话/角色代际的一次性幂等门闩与按步异常隔离编排器，防止断线清理级联中断与重复执行。
// 【上游入口与下游输出】供 SessionGatewayRouter/ConnectionHandler/GameHandler 断线清理接线调用；输出结构化 ExecutionReport 与 SLF4J 错误堆栈日志。
// 【线程模型与不变量】基于 ConcurrentHashMap 与 AtomicBoolean CAS 保证同代际严格单次执行；仅隔离 Exception，严禁吞掉 Error 级致命错误。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改隔离或代际键语义后须执行 L094_DisconnectDetachIsolationTest 与 server-source/build.py 回归验证。
package org.jfzr.redteam.guards;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * L094 断线清理按步异常隔离与幂等防重入胶囊。
 *
 * <p>用于在零冲突约束下保护断线清理链：每个代际（session generation）最多触发一轮实际清理，
 * 且单步 {@link Exception} 仅记录步骤名称与完整堆栈而不中断后续交易、PVP、组队、副本与状态落盘清理。
 */
public final class L094_DisconnectDetachIsolationGuard {
  private static final Logger log =
      LoggerFactory.getLogger(L094_DisconnectDetachIsolationGuard.class);

  private static final L094_DisconnectDetachIsolationGuard SHARED =
      new L094_DisconnectDetachIsolationGuard();

  private final ConcurrentHashMap<String, AtomicBoolean> generationLatches =
      new ConcurrentHashMap<>();

  public L094_DisconnectDetachIsolationGuard() {}

  /** 返回默认共享守卫实例，便于次日 1 行接线。 */
  public static L094_DisconnectDetachIsolationGuard shared() {
    return SHARED;
  }

  /** 构造具名清理步骤。 */
  public static NamedStep step(String name, Runnable action) {
    return new NamedStep(name, action);
  }

  /** 构造规范化的会话角色代际键。 */
  public static String generationKey(String sessionId, int characterId, long generation) {
    String normalizedSession = requireNonBlank(sessionId, "sessionId");
    if (generation < 0L) {
      throw new IllegalArgumentException("generation must be >= 0");
    }
    return normalizedSession + "#char=" + characterId + "#gen=" + generation;
  }

  /**
   * 使用调用方持有的 {@link AtomicBoolean} 一次性门闩执行隔离清理链（零额外 Map 分配）。
   *
   * <p>若门闩已被抢占，则直接返回 {@code executed=false} 的跳过摘要。
   */
  public static ExecutionReport executeOnce(
      String generationKey, AtomicBoolean latch, List<NamedStep> steps) {
    String key = requireNonBlank(generationKey, "generationKey");
    Objects.requireNonNull(latch, "latch");
    List<NamedStep> validatedSteps = validateSteps(steps);
    if (!latch.compareAndSet(false, true)) {
      log.debug("[L094] 跳过重复断线清理 generation={}", key);
      return ExecutionReport.skipped(key, validatedSteps.size());
    }
    return runIsolated(key, validatedSteps);
  }

  /**
   * 基于内部代际门闩注册表执行一次隔离清理链；同一代际并发或重入调用仅执行 1 轮。
   */
  public ExecutionReport executeOnce(String generationKey, List<NamedStep> steps) {
    String key = requireNonBlank(generationKey, "generationKey");
    List<NamedStep> validatedSteps = validateSteps(steps);
    AtomicBoolean latch = generationLatches.computeIfAbsent(key, ignored -> new AtomicBoolean(false));
    return executeOnce(key, latch, validatedSteps);
  }

  /** 基于 (sessionId, characterId, generation) 三元组执行一次性隔离清理链。 */
  public ExecutionReport executeOnceForGeneration(
      String sessionId, int characterId, long generation, List<NamedStep> steps) {
    return executeOnce(generationKey(sessionId, characterId, generation), steps);
  }

  /** 释放已彻底关闭连接的代际门闩记录，避免长生命周期进程中的键累积。 */
  public boolean forgetGeneration(String generationKey) {
    String key = requireNonBlank(generationKey, "generationKey");
    return generationLatches.remove(key) != null;
  }

  /** 按三元组释放代际门闩记录。 */
  public boolean forgetGeneration(String sessionId, int characterId, long generation) {
    return forgetGeneration(generationKey(sessionId, characterId, generation));
  }

  /** 返回当前跟踪中的代际门闩数量（用于诊断与测试断言）。 */
  public int trackedGenerationCount() {
    return generationLatches.size();
  }

  /**
   * 顺序执行具名清理步骤，单步 {@link Exception} 被捕获并记录步骤名与完整堆栈，
   * {@link Error} 级致命错误直接透传。
   */
  public static ExecutionReport runIsolated(String generationKey, List<NamedStep> steps) {
    String key = requireNonBlank(generationKey, "generationKey");
    List<NamedStep> validatedSteps = validateSteps(steps);
    int succeeded = 0;
    List<StepFailure> failures = new ArrayList<>();
    for (NamedStep namedStep : validatedSteps) {
      StepFailure failure = executeSingleStep(key, namedStep);
      if (failure == null) {
        succeeded++;
      } else {
        failures.add(failure);
      }
    }
    return new ExecutionReport(key, true, validatedSteps.size(), succeeded, failures);
  }

  private static StepFailure executeSingleStep(String generationKey, NamedStep namedStep) {
    try {
      namedStep.action().run();
      return null;
    } catch (Exception ex) {
      log.error(
          "[L094] 断线清理步骤异常隔离 generation={} step={} error={}",
          generationKey,
          namedStep.name(),
          ex.toString(),
          ex);
      return new StepFailure(namedStep.name(), ex);
    }
  }

  private static List<NamedStep> validateSteps(List<NamedStep> steps) {
    Objects.requireNonNull(steps, "steps");
    List<NamedStep> copy = new ArrayList<>(steps.size());
    for (int i = 0; i < steps.size(); i++) {
      NamedStep item = steps.get(i);
      if (item == null) {
        throw new IllegalArgumentException("steps[" + i + "] must not be null");
      }
      copy.add(item);
    }
    return copy;
  }

  private static String requireNonBlank(String value, String fieldName) {
    if (value == null || value.isBlank()) {
      throw new IllegalArgumentException(fieldName + " must not be null or blank");
    }
    return value;
  }

  /** 具名清理步骤：要求显式步骤名与非空执行体，确保异常日志可定位。 */
  public record NamedStep(String name, Runnable action) {
    public NamedStep {
      name = requireNonBlank(name, "step.name");
      Objects.requireNonNull(action, "step.action");
    }
  }

  /** 单步失败记录：保留步骤名与原始异常（含完整堆栈）。 */
  public record StepFailure(String stepName, Exception cause) {
    public StepFailure {
      stepName = requireNonBlank(stepName, "stepName");
      Objects.requireNonNull(cause, "cause");
    }
  }

  /** 结构化执行摘要：记录是否实际执行、总步数、成功步数与失败详情列表。 */
  public record ExecutionReport(
      String generationKey,
      boolean executed,
      int totalSteps,
      int succeededSteps,
      List<StepFailure> failures) {
    public ExecutionReport {
      generationKey = requireNonBlank(generationKey, "generationKey");
      Objects.requireNonNull(failures, "failures");
      failures = Collections.unmodifiableList(new ArrayList<>(failures));
    }

    static ExecutionReport skipped(String generationKey, int totalSteps) {
      return new ExecutionReport(generationKey, false, totalSteps, 0, List.of());
    }

    public boolean skippedAsDuplicate() {
      return !executed;
    }

    public boolean allSucceeded() {
      return executed && failures.isEmpty();
    }

    public int failedSteps() {
      return failures.size();
    }

    public List<String> failedStepNames() {
      List<String> names = new ArrayList<>(failures.size());
      for (StepFailure failure : failures) {
        names.add(failure.stepName());
      }
      return Collections.unmodifiableList(names);
    }
  }
}
