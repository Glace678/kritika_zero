// 【模块职责】承载 L018 双源强校验过场派发结果与完整变体台词元数据。
// 【上游入口与下游输出】L018CinematicVariantDispatcher 解析产出；供在线下发槽与清扇区影片查询只读消费。
// 【线程模型与不变量】全字段不可变值对象；questId/scriptId 非空，phase 非 null，lines 不可变拷贝。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更字段后同步运行 org.jfzr.expansion.L018VariantDispatcherTest。

package org.jfzr.expansion.l018;

import java.util.List;
import java.util.Objects;
import org.jfzr.world.quest.QuestSceneIndex.When;

public record L018ResolvedCue(
    String questId,
    When phase,
    String matchedClassCode,
    boolean fallbackUsed,
    String scriptId,
    String moviePath,
    List<ResolvedLine> lines) {

  public L018ResolvedCue {
    if (questId == null || questId.isBlank()) {
      throw new IllegalArgumentException("Missing questId");
    }
    Objects.requireNonNull(phase, "phase");
    if (scriptId == null || scriptId.isBlank()) {
      throw new IllegalArgumentException("Missing scriptId");
    }
    matchedClassCode = nonNull(matchedClassCode);
    moviePath = nonNull(moviePath);
    Objects.requireNonNull(lines, "lines");
    lines = List.copyOf(lines);
  }

  public record ResolvedLine(
      String teller,
      String text,
      String portrait,
      String sound,
      String bubble,
      String animation) {
    public ResolvedLine {
      teller = nonNull(teller);
      text = nonNull(text);
      portrait = nonNull(portrait);
      sound = nonNull(sound);
      bubble = nonNull(bubble);
      animation = nonNull(animation);
    }
  }

  private static String nonNull(String value) {
    return value == null ? "" : value;
  }
}
