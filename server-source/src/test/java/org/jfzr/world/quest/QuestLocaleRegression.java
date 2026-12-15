/*
 * 【模块职责】用实字典核验全部剧情事件与十二个精确 ClassId，保留冲突、空槽、缺键与错误字典反例。
 * 【上游入口与下游输出】只读 Resource、选定 Sdb 与 static-only.db，调用真实 QuestLocalePreview 与 Locale.zh。
 * 【线程模型与不变量】独立 QA JVM；仅报告可预览范围，不向数据库写译文、不播放、不调用奖励逻辑。
 * 【安全修改指南（供人类与轻量 AI 阅读）】更换来源时重新独立冻结摘要；运行 zenith_quest_verify.py 验证。
 */
package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestCorpusRegression.require;

import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.jfzr.world.quest.QuestCinematics.Line;
import org.jfzr.world.quest.QuestLocalePreview.Cue;
import org.jfzr.world.quest.QuestLocalePreview.Status;
import org.jfzr.world.quest.QuestSceneIndex.Event;
import org.jfzr.world.quest.QuestSceneIndex.When;

public final class QuestLocaleRegression {
  private static final String FONT = "9f1dc8c1c6980110180caaf0334969329fd8964a6ca3dd43f439c024f8516a07";
  private static final String FIRST = "Ep01Stage01_001";
  private static final String SCRIPT = "CD_Ep01Stage02_002";
  private static final Set<String> CLASSES = Set.of("WARRIOR", "THIEF", "MAGICGUNNER", "F_SCYTHE_00",
      "SIDECHARACTER1", "F_LOLITA_00", "MONK", "SIDECHARACTER2", "SIDECHARACTER3", "F_WARRIOR",
      "SIDECHARACTER4", "SIDECHARACTER5");

  private QuestLocaleRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length != 3) {
      throw new IllegalArgumentException("Resource, static Sdb directory and static-only.db required");
    }
    Path resource = Path.of(args[0]).toRealPath();
    Path root = resource.resolve("Common/Database");
    Path sdb = Path.of(args[1]).toRealPath();
    Path seed = Path.of(args[2]).toRealPath();
    require(seed.getFileName().toString().equals("static-only.db"), "Not the isolated static seed");
    var trust = QuestReferenceRegression.trust();
    var inputs = QuestSourceSnapshot.capture(root, sdb, trust);
    var snapshot = new QuestReferenceIndex().load(root, sdb, trust);
    var scenes = snapshot.scenes();
    require(scenes.scriptClasses().equals(CLASSES), "Cinematic base class inventory");
    var preview = selected(scenes, resource);
    var xml = QuestCinematics.xml(root);
    var binary = QuestCinematics.binary(sdb);
    String url = "jdbc:sqlite:" + seed.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var reference = DriverManager.getConnection(url); var statement = reference.createStatement()) {
      statement.execute("PRAGMA query_only=ON");
      QuestLocaleInventory.verify(root, snapshot, xml, binary, reference);
      QuestLocaleRows.verify(reference, xml);
    }
    events(scenes, preview);
    QuestTriggerRegression.verify(snapshot, preview);
    controls(scenes, preview);
    require(inputs.equals(QuestSourceSnapshot.capture(root, sdb, trust)), "Static sources changed");
    require(FONT.equals(QuestXmlCorpus.digest(root.resolve("FontConfig_zh-Hans.txt"))), "Dictionary changed");
    System.out.printf("localeRegression=passed fontSha256=%s readOnly=true playback=false payouts=false%n", FONT);
  }

  private static QuestLocalePreview selected(QuestSceneIndex index, Path resource) throws Exception {
    try {
      QuestLocalePreview.open(index, resource, "0".repeat(64));
      throw new AssertionError("Incorrect dictionary accepted");
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage().contains("digest mismatch"), "Unexpected digest failure");
    }
    var preview = QuestLocalePreview.open(index, resource, FONT);
    try {
      QuestLocalePreview.open(index, resource, FONT);
      throw new AssertionError("Preloaded dictionary accepted without provenance");
    } catch (IllegalStateException expected) {
      require(expected.getMessage().contains("fresh QA"), "Unexpected preloaded dictionary failure");
    }
    return preview;
  }

  private record Key(String script, int line, int slot) {}

  private static void events(QuestSceneIndex scenes, QuestLocalePreview preview) {
    var unique = new HashSet<Key>();
    int checked = 0;
    int denied = 0;
    int additional = 0;
    int mappedText = 0;
    int empty = 0;
    int review = 0;
    for (var link : scenes.links()) {
      var script = scenes.preview(link.event(), link.scriptId());
      for (var profession : CLASSES) {
        checked++;
        var cues = preview.preview(link.event(), link.scriptId(), profession);
        if (link.status() != QuestSceneIndex.Status.MATCHED) {
          require(cues.isEmpty(), "Unverified source used");
          denied++;
          continue;
        }
        require(!cues.isEmpty() && script.size() == cues.size(), "Truncated cue list");
        for (var cue : cues) {
          verifyCue(script.get(cue.ordinal()), profession, cue);
          var key = new Key(link.scriptId(), cue.ordinal(), cue.classSlot());
          if (!unique.add(key)) {
            continue;
          }
          additional += cue.classSlot() >= 2 ? 1 : 0;
          mappedText += cue.classSlot() >= 2 && cue.text() == Status.BOUND ? 1 : 0;
          empty += cue.text() == Status.EMPTY ? 1 : 0;
          review += cue.text() == Status.REVIEW ? 1 : 0;
        }
      }
    }
    long links = scenes.links().stream().distinct().count();
    require(checked == 5328 && denied == 384 && links == 443, "Scene guard coverage");
    require(unique.size() == 6685 && additional == 5280 && mappedText == 3239, "Bound QA coverage");
    System.out.printf("localeEvents=%d blocked=%d checked=%d uniqueCues=%d extraClassCues=%d",
        checked, denied, checked - denied, unique.size(), additional);
    System.out.printf(" extraBound=%d allEmpty=%d allReview=%d distinctLinks=%d%n",
        mappedText, empty, review, links);
  }

  private static void verifyCue(Line line, String profession, Cue cue) {
    if (line.variants().isEmpty()) {
      require(cue.classSlot() == -1, "Invented class slot");
      require(cue.text() == QuestLocalePreview.status(line.text()), "Default text not selected");
      require(cue.speaker() == QuestLocalePreview.status(line.teller()), "Default speaker not selected");
      return;
    }
    require(cue.classSlot() >= 0 && line.variants().size() == CLASSES.size(), "Missing class slot");
    var variant = line.variants().get(cue.classSlot());
    require(variant.classId().equals(profession), "Borrowed other class");
    require(cue.text() == QuestLocalePreview.status(variant.text()), "Incorrect class text classification");
    String speaker = variant.teller().isEmpty() ? line.teller() : variant.teller();
    require(cue.speaker() == QuestLocalePreview.status(speaker), "Incorrect class speaker classification");
  }

  private static void controls(QuestSceneIndex index, QuestLocalePreview preview) {
    var exact = new Event(FIRST, When.ENTER_SECTOR, "Ep01Stage02", "Sector03", "NORMAL", "");
    var mismatch = new Event(FIRST, When.ENTER_SECTOR, "Ep01Stage02", "Sector03", "HELL", "");
    var cues = preview.preview(exact, SCRIPT, "SIDECHARACTER3");
    require(cues.size() == 2 && cues.get(1).classSlot() == 8, "Class 27 script selection");
    require(cues.get(1).text() == Status.BOUND, "Expected exact translated text key");
    require(preview.preview(mismatch, SCRIPT, "SIDECHARACTER3").isEmpty(), "Wrong difficulty");
    require(preview.preview(exact, "missing", "SIDECHARACTER3").isEmpty(), "Wrong script");
    require(QuestLocalePreview.status("NO_SUCH_QA_DICTIONARY_KEY") == Status.MISSING, "Absent key");
    var source = index.preview(exact, SCRIPT).get(1);
    var first = source.variants().getFirst();
    var duplicate = new Line("", 0, "", List.of(first, first), "", "", 0, List.of(), "", "");
    require(QuestLocalePreview.select(duplicate, 0, first.classId()).text() == Status.NO_EXACT_SLOT,
        "Duplicate class accepted");
    require(QuestLocalePreview.select(duplicate, 0, "THIEF").text() == Status.NO_EXACT_SLOT,
        "Missing class borrowed");
    try {
      preview.preview(exact, SCRIPT, "F_SCYTHE_02");
      throw new AssertionError("Unverified base-class alias accepted");
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage().contains("exact cinematic"), "Wrong rejection");
    }
    System.out.println("localeControls=8 wrongDigest=1 preloaded=1 difficulty=1 script=1 absentKey=1"
        + " duplicate=1 missingSlot=1 alias=1");
  }
}
