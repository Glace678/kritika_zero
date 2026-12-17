// 【模块职责】只读取当前资源清单列出的技能表，避免编辑器备份或旧目录改变可施法集合。
// 【上游入口与下游输出】SkillCast 首次加载资源目录时请求按声明排序的 XML；无清单的旧数据仍按文件名顺序。
// 【线程模型与不变量】一次加载只使用一个资源根；有清单就不得补扫未声明文件，缺失或重复不得降级。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改资源格式时同步核对客户端 SkillList 和 ZenithSkillCatalogRegression。
package org.jfzr.combat;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.List;
import org.w3c.dom.Element;

record SkillManifest(List<Path> files, boolean required) {
  private static final String PREFIX = "/Database/Skill/";

  SkillManifest {
    files = List.copyOf(files);
  }

  static SkillManifest read(Path root) throws Exception {
    Path database = root.resolve("Common/Database");
    Path folder = database.resolve("Skill");
    Path index = database.resolve("SkillList.xml");
    if (Files.notExists(index, LinkOption.NOFOLLOW_LINKS)) {
      return new SkillManifest(legacyFiles(folder), false);
    }
    if (!Files.isRegularFile(index, LinkOption.NOFOLLOW_LINKS)) {
      throw new IOException("Skill list is not a regular file");
    }
    var lists = CombatXml.children(CombatXml.load(index), "SkillList");
    if (lists.size() != 1 || !"array".equals(lists.getFirst().getAttribute("type"))) {
      throw new IOException("Expected a single skill manifest");
    }
    LinkedHashSet<Path> sources = new LinkedHashSet<>();
    Path directory = folder.toRealPath();
    for (Element item : CombatXml.children(lists.getFirst(), "item")) {
      Path file = entry(directory, item);
      if (!sources.add(file)) {
        throw new IOException("Duplicate skill manifest entry");
      }
    }
    if (sources.isEmpty()) {
      throw new IOException("Empty skill manifest");
    }
    return new SkillManifest(List.copyOf(sources), true);
  }

  private static Path entry(Path directory, Element item) throws IOException {
    String value = item.getAttribute("value");
    if (!"resource".equals(item.getAttribute("type"))
        || !value.startsWith(PREFIX) || !value.endsWith(".xml") || value.indexOf('\\') >= 0) {
      throw new IOException("Expected a skill XML resource");
    }
    Path relative = Path.of(value.substring(PREFIX.length()));
    Path file = directory.resolve(relative).normalize();
    if (relative.isAbsolute() || !file.startsWith(directory) || !relative.equals(relative.normalize())
        || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS) || !file.toRealPath().startsWith(directory)) {
      throw new IOException("Invalid or missing skill resource");
    }
    return file;
  }

  private static List<Path> legacyFiles(Path folder) throws IOException {
    if (!Files.isDirectory(folder)) {
      return List.of();
    }
    try (var files = Files.walk(folder)) {
      return files.filter(file -> Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS))
          .filter(file -> file.toString().endsWith(".xml"))
          .sorted()
          .toList();
    }
  }
}
