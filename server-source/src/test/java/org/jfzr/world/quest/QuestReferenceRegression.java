/*
 * 【模块职责】验证显式选库、错误摘要、缓存复用和同长度替换；避免旧缓存掩盖变化。
 * 【上游入口与下游输出】QuestCorpusRegression 传入合成数据库和静态源；使用单独冻结的三库摘要。
 * 【线程模型与不变量】独立回归 JVM，退出时恢复所有测试属性；只改自己新建的短文本。
 * 【安全修改指南（供人类与轻量 AI 阅读）】切换资源版本后独立校验三个 SHA，不能直接信任运行时的待验文件。
 */
package org.jfzr.world.quest;

import static org.jfzr.world.quest.QuestCorpusRegression.require;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Properties;
import org.jfzr.data.Database;
import org.jfzr.data.QuestRulesMigration;

final class QuestReferenceRegression {
  private static final String QUEST_SHA = "18a78924eca5313c80fcb4530c80fedb7e16d5b637ba4e127a65a2d806e1ddd3";
  private static final String DIALOG_SHA = "f15b03401df03cc0732a734a3f3886035a9693576534e5978fa7d026136a8716";
  private static final String MISSION_SHA = "95696ab573cfc3ab543d139641ccf52b3d27e4232da4437326176dabf6e98fa1";

  private QuestReferenceRegression() {}

  static QuestReferenceIndex.Trust trust() {
    return new QuestReferenceIndex.Trust(QUEST_SHA, DIALOG_SHA, MISSION_SHA);
  }

  static void verify(Database database, Path resource, Path sdb, Path scratch) throws Exception {
    Path root = resource.resolve("Common/Database");
    require(QuestReferenceIndex.configured(root).isEmpty(), "default should not select the binary catalog");
    Properties previous = System.getProperties();
    try {
      var scoped = new Properties();
      scoped.putAll(previous);
      System.setProperties(scoped);
      System.setProperty("jfzr.quest.sdbRoot", sdb.toRealPath().toString());
      System.setProperty("jfzr.quest.questListSha256", QUEST_SHA);
      System.setProperty("jfzr.quest.cinematicSha256", DIALOG_SHA);
      System.setProperty("jfzr.quest.subMissionSha256", MISSION_SHA);
      QuestRulesMigration.apply(database, resource.toString());
      var first = QuestReferenceIndex.configured(root).orElseThrow();
      require(first == QuestReferenceIndex.configured(root).orElseThrow(), "changed cached identity");
      require(first.verifiedFiles() == 29 && first.binaryQuests().size() == 401, "reference coverage");
      require(first.enabled().size() == 2067 && first.reachability().blocked().size() == 2, "authority");
      require(first.stages().size() == 19 && first.missions().size() == 301, "stage cache");
      require(first.differences().get("binaryOnly") == 79, "lost cross-version difference");
      rejectWrongHash(database, resource);
      require(first == QuestReferenceIndex.configured(root).orElseThrow(), "invalid digest tainted cache");
      QuestCatalogInspector.detail(first, "stage", "Guild01_Lv70_St01_01");
      QuestCatalogInspector.detail(first, "quest", "RgEx_St03_001");
    } finally {
      System.setProperties(previous);
    }
    verifyStamps(scratch);
    QuestCatalogInspector.main(new String[] {
        resource.toString(), sdb.toString(), QUEST_SHA, DIALOG_SHA, MISSION_SHA, "quest", "Ep01Stage01_001"
    });
    System.out.println("referenceWarm=true selectedFiles=29 cachedIdentity=true staleDigestRejected=true"
        + " sameSizeSameMtimeDetected=true renamedFileDetected=true memoryOnly=true");
  }

  private static void rejectWrongHash(Database database, Path resource) {
    System.setProperty("jfzr.quest.questListSha256", DIALOG_SHA);
    boolean refused = false;
    try {
      QuestRulesMigration.apply(database, resource.toString());
    } catch (IllegalStateException failure) {
      refused = failure.getCause().getMessage().contains("Untrusted quest source digest");
    } finally {
      System.setProperty("jfzr.quest.questListSha256", QUEST_SHA);
    }
    require(refused, "wrong SHA accepted after cache warm");
  }

  private static void verifyStamps(Path scratch) throws Exception {
    Path file = Files.createTempFile(scratch, "stamp-check-", ".txt");
    Path renamed = file.resolveSibling(file.getFileName() + ".moved");
    try {
      Files.writeString(file, "quest-A", StandardCharsets.UTF_8);
      var initial = QuestSourceSnapshot.stamp(scratch, file.getFileName().toString());
      Files.writeString(file, "quest-B", StandardCharsets.UTF_8);
      Files.setLastModifiedTime(file, initial.metadata().modified());
      var changed = QuestSourceSnapshot.stamp(scratch, file.getFileName().toString());
      require(initial.metadata().equals(changed.metadata()), "metadata not preserved");
      require(!changed.equals(initial), "missed equal-length substitution");
      Files.move(file, renamed);
      var moved = QuestSourceSnapshot.stamp(scratch, renamed.getFileName().toString());
      require(!moved.equals(changed) && moved.digest().equals(changed.digest()), "missed new identity");
    } finally {
      Files.deleteIfExists(file);
      Files.deleteIfExists(renamed);
    }
  }
}
