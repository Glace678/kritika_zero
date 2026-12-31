// 【模块职责】忠实解析原版多轨与 removals 剧情剧本，输出确定性帧序列并将总时长严格钳制在 120,000ms 内。
// 【上游入口与下游输出】读取 QuestCinematics.Line 列表，为单轨及 37 个双源一致多轨剧本产出 ProjectedTimeline，不改动存量时间轴类。
// 【线程模型与不变量】无状态纯函数投影；不猜测未声明重叠规则，帧时间单调递增，总时长永不超过 MAX_DURATION_MS。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更帧时长钳制或职业变体解析后运行 L018CueQueueAndTimelineTest 核对单轨与多轨回归。

package org.jfzr.expansion.l018;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import org.jfzr.world.quest.QuestCinematics.Line;
import org.jfzr.world.quest.QuestCinematics.Variant;

public final class L018MultiLaneTimelineProjector {
  public static final int MAX_CUES = 64;
  public static final long MAX_DURATION_MS = 120_000L;

  public record TimelineFrame(
      int ordinal,
      int lane,
      long startMs,
      long endMs,
      List<Integer> removedLanes,
      String speaker,
      String text,
      String portrait,
      String sound) {
    public TimelineFrame {
      if (ordinal < 0) {
        throw new IllegalArgumentException("ordinal must be non-negative");
      }
      if (startMs < 0L || endMs < startMs || endMs > MAX_DURATION_MS) {
        throw new IllegalArgumentException("Invalid frame timing bounds");
      }
      removedLanes = List.copyOf(removedLanes);
      speaker = speaker == null ? "" : speaker;
      text = text == null ? "" : text;
      portrait = portrait == null ? "" : portrait;
      sound = sound == null ? "" : sound;
    }

    public long durationMs() {
      return endMs - startMs;
    }
  }

  public record ProjectedTimeline(
      String questId,
      String scriptId,
      List<TimelineFrame> frames,
      long totalDurationMs,
      boolean multiLane,
      boolean clamped) {
    public ProjectedTimeline {
      if (questId == null || questId.isBlank()) {
        throw new IllegalArgumentException("Missing questId");
      }
      if (scriptId == null || scriptId.isBlank()) {
        throw new IllegalArgumentException("Missing scriptId");
      }
      frames = List.copyOf(frames);
      if (totalDurationMs < 0L || totalDurationMs > MAX_DURATION_MS) {
        throw new IllegalArgumentException("totalDurationMs exceeds cap");
      }
    }
  }

  private record ResolvedContent(String speaker, String text, String portrait, String sound) {}

  private L018MultiLaneTimelineProjector() {}

  public static ProjectedTimeline project(String questId, String scriptId, List<Line> lines) {
    return project(questId, scriptId, lines, "");
  }

  public static ProjectedTimeline project(
      String questId,
      String scriptId,
      List<Line> lines,
      String classCode) {
    validateInputs(questId, scriptId, lines);
    var frames = new ArrayList<TimelineFrame>(lines.size());
    var distinctLanes = new HashSet<Integer>();
    boolean hasRemovals = false;
    boolean clamped = false;
    long cursor = 0L;

    for (int ordinal = 0; ordinal < lines.size(); ordinal++) {
      Line line = Objects.requireNonNull(lines.get(ordinal), "line");
      long rawDurationMs = Math.round(line.seconds() * 1000.0);
      if (cursor >= MAX_DURATION_MS) {
        clamped = true;
        break;
      }
      long remaining = MAX_DURATION_MS - cursor;
      long effectiveDuration = Math.min(rawDurationMs, remaining);
      if (effectiveDuration < rawDurationMs) {
        clamped = true;
      }
      distinctLanes.add(line.position());
      if (!line.removals().isEmpty()) {
        hasRemovals = true;
      }
      ResolvedContent content = resolveContent(line, classCode);
      long endMs = cursor + effectiveDuration;
      frames.add(new TimelineFrame(
          ordinal,
          line.position(),
          cursor,
          endMs,
          line.removals(),
          content.speaker(),
          content.text(),
          content.portrait(),
          content.sound()));
      cursor = endMs;
      if (clamped) {
        break;
      }
    }

    boolean multiLane = distinctLanes.size() > 1 || hasRemovals;
    return new ProjectedTimeline(questId, scriptId, frames, cursor, multiLane, clamped);
  }

  private static void validateInputs(String questId, String scriptId, List<Line> lines) {
    if (questId == null || questId.isBlank()) {
      throw new IllegalArgumentException("Missing questId");
    }
    if (scriptId == null || scriptId.isBlank()) {
      throw new IllegalArgumentException("Missing scriptId");
    }
    if (lines == null || lines.isEmpty() || lines.size() > MAX_CUES) {
      throw new IllegalArgumentException("Unavailable or excessive cinematic script lines");
    }
  }

  private static ResolvedContent resolveContent(Line line, String classCode) {
    Variant matched = findVariant(line, classCode);
    if (matched == null) {
      return new ResolvedContent(line.teller(), line.text(), line.portrait(), line.sound());
    }
    String speaker = matched.teller().isEmpty() ? line.teller() : matched.teller();
    String text = matched.text().isEmpty() ? line.text() : matched.text();
    String portrait = matched.portrait().isEmpty() ? line.portrait() : matched.portrait();
    String sound = matched.sound().isEmpty() ? line.sound() : matched.sound();
    return new ResolvedContent(speaker, text, portrait, sound);
  }

  private static Variant findVariant(Line line, String classCode) {
    if (classCode == null || classCode.isBlank() || line.variants().isEmpty()) {
      return null;
    }
    for (Variant variant : line.variants()) {
      if (classCode.equals(variant.classId())) {
        return variant;
      }
    }
    return null;
  }
}
