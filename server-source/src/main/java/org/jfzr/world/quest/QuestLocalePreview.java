/*
 * 【模块职责】在双源一致的对白中精确选职业槽并检查本地化键；不把空台词、缺键或韩文当作已翻译。
 * 【上游入口与下游输出】QuestCatalogInspector 的独立进程读取指定字典，经 Locale.zh 输出行号、职业槽和状态。
 * 【线程模型与不变量】仅只读 QA，拒绝预加载的未知字典，不借其他职业台词、不输出原文、不播放或结算。
 * 【安全修改指南（供人类与轻量 AI 阅读）】扩展职业映射前先核验 XML、SDB 与字典，运行 QuestLocaleRegression。
 */
package org.jfzr.world.quest;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import org.jfzr.data.Locale;
import org.jfzr.world.quest.QuestCinematics.Line;
import org.jfzr.world.quest.QuestSceneIndex.Event;

public final class QuestLocalePreview {
  public enum Status {
    EMPTY, MISSING, BLANK, HANGUL, REVIEW, BOUND, NO_EXACT_SLOT
  }

  public record Cue(int ordinal, int classSlot, Status text, Status speaker) {}

  private static final String DICTIONARY = "FontConfig_zh-Hans.txt";
  private final QuestSceneIndex index;
  private final Path dictionaryRoot;
  private final QuestSourceSnapshot.FileStamp dictionaryStamp;

  private QuestLocalePreview(QuestSceneIndex index, Path dictionaryRoot, QuestSourceSnapshot.FileStamp stamp) {
    this.index = index;
    this.dictionaryRoot = dictionaryRoot;
    this.dictionaryStamp = stamp;
  }

  public static QuestLocalePreview open(QuestSceneIndex index, Path resource, String expected) throws Exception {
    if (expected == null || !expected.matches("[a-fA-F0-9]{64}")) {
      throw new IllegalArgumentException("An independent Chinese dictionary SHA-256 is required");
    }
    Path selected = resource.toRealPath();
    Path root = selected.resolve("Common/Database").toRealPath();
    var before = QuestSourceSnapshot.stamp(root, DICTIONARY);
    if (!before.digest().equalsIgnoreCase(expected)) {
      throw new IllegalArgumentException("Chinese dictionary digest mismatch");
    }
    synchronized (Locale.class) {
      if (Locale.isLoaded()) {
        throw new IllegalStateException("Use a fresh QA process without a preloaded dictionary");
      }
      Locale.load(selected.toString());
      if (!Locale.isLoaded() || !before.equals(QuestSourceSnapshot.stamp(root, DICTIONARY))) {
        throw new IllegalStateException("Chinese dictionary unavailable or changed");
      }
    }
    return new QuestLocalePreview(index, root, before);
  }

  public List<Cue> preview(Event event, String script, String profession) {
    if (profession == null || !index.scriptClasses().contains(profession)) {
      throw new IllegalArgumentException("Choose an exact cinematic ClassId, not a promotion alias");
    }
    var lines = index.preview(event, script);
    var cues = new ArrayList<Cue>(lines.size());
    for (int ordinal = 0; ordinal < lines.size(); ordinal++) {
      cues.add(select(lines.get(ordinal), ordinal, profession));
    }
    return List.copyOf(cues);
  }

  static Cue select(Line line, int ordinal, String profession) {
    if (line.variants().isEmpty()) {
      return new Cue(ordinal, -1, status(line.text()), status(line.teller()));
    }
    int exact = -1;
    for (int slot = 0; slot < line.variants().size(); slot++) {
      if (!line.variants().get(slot).classId().equals(profession)) {
        continue;
      }
      if (exact >= 0) {
        return unmatched(ordinal);
      }
      exact = slot;
    }
    if (exact < 0) {
      return unmatched(ordinal);
    }
    var variant = line.variants().get(exact);
    String speaker = variant.teller().isEmpty() ? line.teller() : variant.teller();
    return new Cue(ordinal, exact, status(variant.text()), status(speaker));
  }

  record Resolved(String speaker, String text) {}

  record TranslationKeys(String speaker, String text) {}

  static TranslationKeys keys(Line line, Cue cue) {
    if (cue.text() != Status.BOUND || (cue.speaker() != Status.BOUND && cue.speaker() != Status.EMPTY)) {
      throw new IllegalArgumentException("Unresolved cinematic translation at line " + cue.ordinal());
    }
    String text = line.text();
    String speaker = line.teller();
    if (cue.classSlot() >= 0) {
      var variant = line.variants().get(cue.classSlot());
      text = variant.text();
      if (!variant.teller().isEmpty()) {
        speaker = variant.teller();
      }
    }
    return new TranslationKeys(speaker, text);
  }

  private void verifyUniqueKeys(List<TranslationKeys> selections) throws Exception {
    var chosen = new HashSet<String>();
    for (var selection : selections) {
      if (!selection.speaker().isEmpty()) {
        chosen.add(selection.speaker());
      }
      chosen.add(selection.text());
    }
    var counts = new HashMap<String, Integer>();
    try (var reader = Files.newBufferedReader(dictionaryRoot.resolve(DICTIONARY))) {
      for (String row = reader.readLine(); row != null; row = reader.readLine()) {
        countSelectedKey(row, chosen, counts);
      }
    }
    if (chosen.stream().anyMatch(key -> counts.getOrDefault(key, 0) != 1)
        || !dictionaryStamp.equals(QuestSourceSnapshot.stamp(dictionaryRoot, DICTIONARY))) {
      throw new IllegalArgumentException("Duplicate, missing or changed cinematic translation");
    }
  }

  private static void countSelectedKey(String line, HashSet<String> chosen, HashMap<String, Integer> counts) {
    if (line.startsWith("tr \"")) {
      int end = line.indexOf('"', 4);
      if (end > 4) {
        String key = line.substring(4, end);
        if (chosen.contains(key)) {
          counts.merge(key, 1, Integer::sum);
        }
      }
    }
  }

  List<Resolved> resolve(List<TranslationKeys> keys) throws Exception {
    verifyUniqueKeys(keys);
    return keys.stream().map(QuestLocalePreview::translate).toList();
  }

  private static Resolved translate(TranslationKeys selection) {
    String speaker = selection.speaker().isEmpty() ? "" : privateText(selection.speaker());
    return new Resolved(speaker, privateText(selection.text()));
  }

  private static String privateText(String key) {
    String text = Locale.zh(key);
    if (text == null || text.length() > 4000 || text.codePoints().anyMatch(QuestLocalePreview::unsafeControl)) {
      throw new IllegalArgumentException("Unsafe or unavailable private console translation");
    }
    return text;
  }

  private static boolean unsafeControl(int unit) {
    return (Character.isISOControl(unit) && unit != '\n' && unit != '\t')
        || Character.getType(unit) == Character.FORMAT;
  }

  private static Cue unmatched(int ordinal) {
    return new Cue(ordinal, -1, Status.NO_EXACT_SLOT, Status.NO_EXACT_SLOT);
  }

  static Status status(String key) {
    if (key.isEmpty()) {
      return Status.EMPTY;
    }
    String text = Locale.zh(key);
    if (text == null) {
      return Status.MISSING;
    }
    if (text.isBlank()) {
      return Status.BLANK;
    }
    if (text.chars().anyMatch(unit -> unit >= 0xAC00 && unit <= 0xD7A3)) {
      return Status.HANGUL;
    }
    if (text.indexOf(0xFFFD) >= 0 || text.indexOf(0x25A1) >= 0 || text.contains("???")
        || text.contains("UI_STRING_KEY_")) {
      return Status.REVIEW;
    }
    return Status.BOUND;
  }
}
