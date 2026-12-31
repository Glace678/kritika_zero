/* 【模块职责】定义 L018 0x1B6D 事件任务激活校验的不可变结果模型与拒绝错误码枚举。
 * 【上游入口与下游输出】由 L018EventQuestActivationGuard、拓扑校验器与空间半径校验器构造并返回给上游路由层。
 * 【线程模型与不变量】全字段不可变；accepted 为 true 时 errorCode 必为 OK 且 activatedQuestIds 非空。
 * 【安全修改指南（供人类与轻量 AI 阅读）】修改后运行 python3 server-source/build.py 与 org.jfzr.expansion.L018EventActivationGuardTest。
 */

package org.jfzr.expansion.l018;

import java.util.List;
import java.util.Objects;

/** Immutable verdict returned by {@link L018EventQuestActivationGuard}. */
public record L018ActivationResult(
    boolean accepted,
    ErrorCode errorCode,
    String reason,
    List<String> activatedQuestIds) {

  public enum ErrorCode {
    OK(0),
    INVALID_REQUEST(1),
    CHARACTER_NOT_FOUND(2),
    QUEST_NOT_FOUND(3),
    PRECEDING_QUEST_REQUIRED(4),
    PRECEDING_QUEST_OR_REQUIRED(5),
    EXCLUSIVE_QUEST_CONFLICT(6),
    QUEST_ALREADY_COMPLETED(7),
    LEVEL_REQUIRED(8),
    CLASS_REQUIRED(9),
    STAGE_MISMATCH(10),
    LOCATION_OUT_OF_RANGE(11),
    NPC_NOT_IN_SCENE(12),
    NPC_OUT_OF_RANGE(13),
    REPLAY_ALREADY_CONSUMED(14),
    CUTSCENE_LOCKED(15);

    private final int code;

    ErrorCode(int code) {
      this.code = code;
    }

    public int code() {
      return code;
    }
  }

  public L018ActivationResult {
    Objects.requireNonNull(errorCode, "errorCode");
    reason = reason == null ? "" : reason;
    activatedQuestIds = activatedQuestIds == null ? List.of() : List.copyOf(activatedQuestIds);
  }

  public static L018ActivationResult ok(List<String> activatedQuestIds) {
    return new L018ActivationResult(true, ErrorCode.OK, "", activatedQuestIds);
  }

  public static L018ActivationResult reject(ErrorCode errorCode, String reason) {
    return new L018ActivationResult(false, errorCode, reason, List.of());
  }
}
