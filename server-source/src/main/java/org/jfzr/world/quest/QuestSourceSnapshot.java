/*
 * 【模块职责】把显式选择的三库摘要、规范路径、文件身份、大小、修改时间和内容哈希绑定到一次读取。
 * 【上游入口与下游输出】QuestReferenceIndex 在取缓存前与冷构建后各检查一次；任何版本不符均拒绝复用。
 * 【线程模型与不变量】只读启动/离线线程；不搜索其他资源根，不从待验库本身推导可信摘要。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改文件清单后同步 QuestSdbRegression 的错摘要、改名、替换和变更反例。
 */
package org.jfzr.world.quest;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.FileTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

final class QuestSourceSnapshot {
  record Metadata(Path path, long size, FileTime modified, Object key) {}

  record FileStamp(Metadata metadata, String digest) {}

  record Key(Path source, Path directory, QuestReferenceIndex.Trust trust, Map<String, FileStamp> files) {
    Key {
      files = Map.copyOf(files);
    }
  }

  private QuestSourceSnapshot() {}

  static Key capture(Path source, Path directory, QuestReferenceIndex.Trust trust) throws Exception {
    Path root = source.toRealPath();
    Path sdb = directory.toRealPath();
    var files = new LinkedHashMap<String, FileStamp>();
    for (String name : List.of("QuestList", "CinematicDialogInfo", "SubMissionInfo", "SubMissionStageInfo")) {
      files.put(name + ".xml", stamp(root, name + ".xml"));
    }
    Path quest = root.resolve("Quest");
    if (!Files.isDirectory(quest, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("Missing real quest directory");
    }
    try (var entries = Files.list(quest)) {
      for (Path entry : entries.sorted().toList()) {
        if (entry.getFileName().toString().endsWith(".xml")) {
          String name = "Quest/" + entry.getFileName();
          files.put(name, stamp(root, name));
        }
      }
    }
    for (var table : QuestSdbReader.Table.values()) {
      String name = table.name() + ".db";
      FileStamp file = stamp(sdb, name);
      if (!file.digest().equals(trust.expected(table))) {
        throw new IllegalArgumentException("Untrusted quest source digest: " + name);
      }
      files.put(name, file);
    }
    return new Key(root, sdb, trust, files);
  }

  static FileStamp stamp(Path root, String name) throws Exception {
    Path path = root.resolve(name);
    Metadata before = metadata(root, path);
    String digest = QuestXmlCorpus.digest(path);
    Metadata after = metadata(root, path);
    if (!before.equals(after)) {
      throw new IllegalStateException("Quest source changed during hashing: " + name);
    }
    return new FileStamp(before, digest);
  }

  private static Metadata metadata(Path root, Path path) throws Exception {
    var attributes = Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    Path canonical = path.toRealPath();
    if (!attributes.isRegularFile() || attributes.isSymbolicLink() || !canonical.startsWith(root)) {
      throw new IllegalArgumentException("External or non-regular quest source");
    }
    return new Metadata(canonical, attributes.size(), attributes.lastModifiedTime(), attributes.fileKey());
  }
}
