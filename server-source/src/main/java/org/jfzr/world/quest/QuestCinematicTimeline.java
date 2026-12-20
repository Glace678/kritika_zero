// 【模块职责】把双源一致的任务触发和简中剧本变为工坊字幕时间轴，不发布游戏帧。
// 【上游入口与下游输出】QuestCatalogInspector 的私有控制台读取精确事件，构建可手动逐行的时间轴。
// 【线程模型与不变量】取不变的静态快照；返回后不触碰玩家、任务、奖励或游戏会话。
// 【安全修改指南】定时路径仅接受单槽；手动阅读仅显示原始元数据，不猜重叠或移除语义。

package org.jfzr.world.quest;

import java.util.ArrayList;
import java.util.List;
import org.jfzr.world.quest.QuestSceneIndex.Event;
import org.jfzr.world.quest.QuestSceneIndex.Status;
import org.jfzr.world.quest.QuestTriggerEvidence.Origin;

public final class QuestCinematicTimeline {
  private static final int MAX_CUES = 64;
  private static final long MAX_DURATION_MS = 120_000L;
  private static final String SUPPORTED_LANGUAGE = "zh-Hans";

  private QuestCinematicTimeline() {}

  record ReadingCue(int lane, float authoredSeconds, List<Integer> removals, String speaker, String text) {
    ReadingCue {
      removals = List.copyOf(removals);
    }
  }

  public record Subtitle(long startMs, long endMs, String speaker, String text) {}

  public record Timeline(String quest, String script, Event event, String language, List<Subtitle> subtitles) {
    public Timeline {
      subtitles = List.copyOf(subtitles);
    }
  }

  public static Timeline project(QuestReferenceIndex.Snapshot source, QuestLocalePreview localized,
      Event event, String profession, String language) throws Exception {
    String script = verifiedScript(source, event, language);
    return new Timeline(event.quest(), script, event, language,
        subtitles(source.scenes(), localized, event, script, profession));
  }

  static String verifiedScript(QuestReferenceIndex.Snapshot source, Event event, String language) {
    require(SUPPORTED_LANGUAGE.equals(language), "Unsupported cinematic language");
    require(source.enabled().contains(event.quest()), "Quest is not enabled");
    var matches = source.scenes().matches(event);
    require(matches.size() == 1 && matches.getFirst().status() == Status.MATCHED, "No unique dual-source script");
    var link = matches.getFirst();
    var evidence = QuestTriggerEvidence.from(source).source(link);
    require(evidence.origin() == Origin.EXACT && evidence.xml() == 1 && evidence.binary() == 1,
        "Cinematic event is not a unique dual-source trigger");
    return link.scriptId();
  }

  private static List<Subtitle> subtitles(QuestSceneIndex index, QuestLocalePreview localized,
      Event event, String script, String profession) throws Exception {
    var scriptLines = index.preview(event, script);
    require(!scriptLines.isEmpty() && scriptLines.size() <= MAX_CUES,
        "Unavailable or excessive subtitle timeline");
    return ordered(scriptLines, translations(localized, event, script, profession, scriptLines));
  }

  static List<ReadingCue> readingCues(QuestSceneIndex index, QuestLocalePreview localized,
      Event event, String profession, String script) throws Exception {
    var scriptLines = index.preview(event, script);
    require(!scriptLines.isEmpty() && scriptLines.size() <= MAX_CUES,
        "Unavailable or excessive reading sequence");
    var translations = translations(localized, event, script, profession, scriptLines);
    var result = new ArrayList<ReadingCue>();
    for (int ordinal = 0; ordinal < scriptLines.size(); ordinal++) {
      var line = scriptLines.get(ordinal);
      require(line.seconds() <= MAX_DURATION_MS / 1000.0 && line.removals().size() <= MAX_CUES,
          "Excessive authored reading metadata");
      var translation = translations.get(ordinal);
      result.add(new ReadingCue(line.position(), line.seconds(), line.removals(),
          translation.speaker(), translation.text()));
    }
    return List.copyOf(result);
  }

  private static List<QuestLocalePreview.Resolved> translations(QuestLocalePreview localized, Event event,
      String script, String profession, List<QuestCinematics.Line> scriptLines) throws Exception {
    var selection = localized.preview(event, script, profession);
    var keys = new ArrayList<QuestLocalePreview.TranslationKeys>();
    for (int ordinal = 0; ordinal < scriptLines.size(); ordinal++) {
      keys.add(QuestLocalePreview.keys(scriptLines.get(ordinal), selection.get(ordinal)));
    }
    return localized.resolve(keys);
  }

  private static List<Subtitle> ordered(List<QuestCinematics.Line> scriptLines,
      List<QuestLocalePreview.Resolved> translations) {
    var result = new ArrayList<Subtitle>();
    long cursor = 0;
    int position = scriptLines.getFirst().position();
    for (int ordinal = 0; ordinal < scriptLines.size(); ordinal++) {
      var line = scriptLines.get(ordinal);
      require(line.position() == position && line.removals().isEmpty(), "Unsupported multi-lane cinematic");
      long duration = Math.round(line.seconds() * 1000.0);
      require(duration > 0 && duration <= MAX_DURATION_MS - cursor, "Unsupported cinematic timing");
      var localizedLine = translations.get(ordinal);
      result.add(new Subtitle(cursor, cursor + duration, localizedLine.speaker(), localizedLine.text()));
      cursor += duration;
    }
    return result;
  }

  private static void require(boolean test, String reason) {
    if (!test) {
      throw new IllegalArgumentException(reason);
    }
  }
}
