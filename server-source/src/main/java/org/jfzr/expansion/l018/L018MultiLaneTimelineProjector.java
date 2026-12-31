// 【模块职责】对齐 ZENITH_CINEMATIC_AUTHORED_ORDER 契约，校验轨道与 removals 合法性并输出确定性作者序编排步骤。
// 【上游入口与下游输出】读取 QuestCinematics.Line 列表，仅对单轨无 removals 且 duration > 0 剧本计算绝对时间窗；多轨仅输出作者序与活跃轨道。
// 【线程模型与不变量】无状态纯函数投影；不虚构多轨绝对时长，拒绝负位置、未激活移除与超限移除，单轨时长严格钳制在 MAX_DURATION_MS 内。
// 【安全修改指南（供人类与轻量 AI 阅读）】变更校验或三级职业变体解析后运行 L018CueQueueAndTimelineTest 核对单轨与多轨回归。

package org.jfzr.expansion.l018;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import org.jfzr.expansion.l018.L018ResolvedCue.ResolvedLine;
import org.jfzr.world.quest.QuestCinematics.Line;

public final class L018MultiLaneTimelineProjector {
  public static final int MAX_CUES = 64;
  public static final long MAX_DURATION_MS = 120_000L;

  public record TimelineFrame(
      int authoredIndex,
      int lane,
      float authoredSeconds,
      boolean timed,
      long startMs,
      long endMs,
      List<Integer> removedLanes,
      Set<Integer> activeLanes,
      String speaker,
      String text,
      String portrait,
      String sound,
      String bubble,
      String animation) {
    public TimelineFrame {
      if (authoredIndex < 0) {
        throw new IllegalArgumentException("authoredIndex must be non-negative");
      }
      if (lane < 0) {
        throw new IllegalArgumentException("lane must be non-negative");
      }
      if (!Float.isFinite(authoredSeconds) || authoredSeconds < 0.0f) {
        throw new IllegalArgumentException("authoredSeconds must be finite and non-negative");
      }
      if (timed) {
        if (startMs < 0L || endMs < startMs || endMs > MAX_DURATION_MS) {
          throw new IllegalArgumentException("Invalid frame timing bounds");
        }
      } else if (startMs != -1L || endMs != -1L) {
        throw new IllegalArgumentException("Untimed frame must not carry absolute timing bounds");
      }
      removedLanes = List.copyOf(removedLanes);
      activeLanes = Collections.unmodifiableSet(new TreeSet<>(activeLanes));
      speaker = speaker == null ? "" : speaker;
      text = text == null ? "" : text;
      portrait = portrait == null ? "" : portrait;
      sound = sound == null ? "" : sound;
      bubble = bubble == null ? "" : bubble;
      animation = animation == null ? "" : animation;
    }

    public int ordinal() {
      return authoredIndex;
    }

    public long durationMs() {
      return timed ? endMs - startMs : 0L;
    }
  }

  public record ProjectedTimeline(
      String questId,
      String scriptId,
      List<TimelineFrame> frames,
      boolean timed,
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
      if (timed) {
        if (totalDurationMs < 0L || totalDurationMs > MAX_DURATION_MS) {
          throw new IllegalArgumentException("totalDurationMs exceeds cap");
        }
      } else if (totalDurationMs != 0L || clamped) {
        throw new IllegalArgumentException("Untimed projection must have zero totalDurationMs");
      }
    }
  }

  private record ScriptShape(
      boolean multiLane, boolean singleLaneTimed, List<Set<Integer>> activeLanesPerStep) {}

  private L018MultiLaneTimelineProjector() {}

  public static ProjectedTimeline project(String questId, String scriptId, List<Line> lines) {
    return project(questId, scriptId, lines, "", "");
  }

  public static ProjectedTimeline project(
      String questId,
      String scriptId,
      List<Line> lines,
      String classCode) {
    return project(questId, scriptId, lines, classCode, "");
  }

  public static ProjectedTimeline project(
      String questId,
      String scriptId,
      List<Line> lines,
      String classCode,
      String baseClassCode) {
    validateInputs(questId, scriptId, lines);
    ScriptShape shape = inspectAndValidateScript(lines);
    if (shape.singleLaneTimed()) {
      return projectSingleLaneTimed(questId, scriptId, lines, classCode, baseClassCode, shape);
    }
    return projectAuthoredOrder(questId, scriptId, lines, classCode, baseClassCode, shape);
  }

  private static ProjectedTimeline projectSingleLaneTimed(
      String questId,
      String scriptId,
      List<Line> lines,
      String classCode,
      String baseClassCode,
      ScriptShape shape) {
    var frames = new ArrayList<TimelineFrame>(lines.size());
    boolean clamped = false;
    long cursor = 0L;
    for (int index = 0; index < lines.size(); index++) {
      Line line = lines.get(index);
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
      ResolvedLine content =
          L018CinematicVariantDispatcher.resolveLineContent(line, classCode, baseClassCode);
      long endMs = cursor + effectiveDuration;
      frames.add(
          new TimelineFrame(
              index,
              line.position(),
              line.seconds(),
              true,
              cursor,
              endMs,
              line.removals(),
              shape.activeLanesPerStep().get(index),
              content.teller(),
              content.text(),
              content.portrait(),
              content.sound(),
              content.bubble(),
              content.animation()));
      cursor = endMs;
      if (clamped) {
        break;
      }
    }
    return new ProjectedTimeline(questId, scriptId, frames, true, cursor, false, clamped);
  }

  private static ProjectedTimeline projectAuthoredOrder(
      String questId,
      String scriptId,
      List<Line> lines,
      String classCode,
      String baseClassCode,
      ScriptShape shape) {
    var frames = new ArrayList<TimelineFrame>(lines.size());
    for (int index = 0; index < lines.size(); index++) {
      Line line = lines.get(index);
      ResolvedLine content =
          L018CinematicVariantDispatcher.resolveLineContent(line, classCode, baseClassCode);
      frames.add(
          new TimelineFrame(
              index,
              line.position(),
              line.seconds(),
              false,
              -1L,
              -1L,
              line.removals(),
              shape.activeLanesPerStep().get(index),
              content.teller(),
              content.text(),
              content.portrait(),
              content.sound(),
              content.bubble(),
              content.animation()));
    }
    return new ProjectedTimeline(
        questId, scriptId, frames, false, 0L, shape.multiLane(), false);
  }

  private static ScriptShape inspectAndValidateScript(List<Line> lines) {
    var distinctLanes = new HashSet<Integer>();
    var activeLanes = new TreeSet<Integer>();
    var snapshots = new ArrayList<Set<Integer>>(lines.size());
    boolean hasRemovals = false;
    boolean allPositiveDuration = true;

    for (int index = 0; index < lines.size(); index++) {
      Line line = Objects.requireNonNull(lines.get(index), "line");
      validateLinePositionAndRemovals(index, line, activeLanes);
      activeLanes.add(line.position());
      snapshots.add(Collections.unmodifiableSet(new TreeSet<>(activeLanes)));
      distinctLanes.add(line.position());
      if (!line.removals().isEmpty()) {
        hasRemovals = true;
      }
      if (Math.round(line.seconds() * 1000.0) <= 0L) {
        allPositiveDuration = false;
      }
    }

    boolean multiLane = distinctLanes.size() > 1 || hasRemovals;
    boolean singleLaneTimed = !multiLane && allPositiveDuration;
    return new ScriptShape(multiLane, singleLaneTimed, snapshots);
  }

  private static void validateLinePositionAndRemovals(
      int authoredIndex, Line line, Set<Integer> activeLanes) {
    if (line.position() < 0) {
      throw new IllegalArgumentException(
          "Negative lane position at index " + authoredIndex + ": " + line.position());
    }
    List<Integer> removals = line.removals();
    if (removals.size() > MAX_CUES) {
      throw new IllegalArgumentException(
          "Excessive removals at index " + authoredIndex + ": " + removals.size());
    }
    for (Integer targetLane : removals) {
      if (targetLane == null || targetLane < 0) {
        throw new IllegalArgumentException(
            "Invalid negative removal lane at index " + authoredIndex + ": " + targetLane);
      }
      if (!activeLanes.remove(targetLane)) {
        throw new IllegalArgumentException(
            "Removal references inactive lane at index " + authoredIndex + ": " + targetLane);
      }
    }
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
}
