/* 【模块职责】为明文 QuestList 和直接 Quest/*.xml 计算稳定来源清单。
 * 【上游入口与下游输出】对照独立收到的完整文件集指纹，不接受待检查 SQLite 自报值。
 * 【线程模型与不变量】离线串行，只读普通 XML 文件；不进入游戏资源包、不操作玩家库。
 * 【安全修改指南】分隔编码必须与 p18_quest_xml_inputs.py 的 UTF-8 路径、大小、摘要约定一致。
 */
package org.jfzr.world.quest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;

final class QuestXmlStockFiles {
  record FileInfo(long bytes, String sha256) {}
  record Inventory(Map<String, FileInfo> files, String fingerprint) {}

  private QuestXmlStockFiles() {}

  static Inventory read(Path root, String expected) throws Exception {
    if (!expected.matches("[0-9a-f]{64}")) {
      throw new IllegalArgumentException("Supply independent SHA-256 of the loose XML member list");
    }
    Path real = root.toRealPath();
    var files = new TreeMap<String, FileInfo>();
    collect(files, real, "QuestList.xml");
    Path directory = real.resolve("Quest");
    if (Files.isSymbolicLink(directory) || !Files.isDirectory(directory, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException("Expected direct Quest directory");
    }
    try (var members = Files.list(directory)) {
      for (Path member : members.sorted().toList()) {
        String file = member.getFileName().toString();
        if (file.matches("[A-Za-z0-9_-]+[.]xml")) {
          collect(files, real, "Quest/" + file);
        }
      }
    }
    var digest = MessageDigest.getInstance("SHA-256");
    for (var pair : files.entrySet()) {
      var value = pair.getValue();
      String line = pair.getKey() + "\t" + value.bytes() + "\t" + value.sha256() + "\n";
      digest.update(line.getBytes(StandardCharsets.UTF_8));
    }
    String actual = HexFormat.of().formatHex(digest.digest());
    if (!actual.equals(expected)) {
      throw new IllegalArgumentException("Loose quest XML inputs do not match the approved source fingerprint");
    }
    return new Inventory(Map.copyOf(files), actual);
  }

  private static void collect(Map<String, FileInfo> files, Path root, String name) throws Exception {
    Path file = root.resolve(name);
    if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().startsWith(root)) {
      throw new IllegalArgumentException("Direct loose XML required: " + name);
    }
    long size = Files.size(file);
    if (size < 1 || size > 16 * 1024 * 1024) {
      throw new IllegalArgumentException("Unexpected quest table size: " + name);
    }
    files.put(name, new FileInfo(size, QuestXmlCorpus.digest(file)));
  }
}
