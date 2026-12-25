/* 【模块职责】识别场景 NPC 类型以及哪些实体应计入清场。
 * 【上游入口与下游输出】GameContext 绑定资源根和数据库；读取 Npc、NamedNpc，并由战斗与经验模块查询。
 * 【线程模型与不变量】每次绑定替换同一个目录视图；旧任务不能将旧库的友方身份带到新库。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改分类时跑 RecoveryRegression、ToughnessRegression，核对剧情对象不会计入清场。
 */

package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class NpcClassifier {
  private static final Logger log = LoggerFactory.getLogger(NpcClassifier.class);
  private static volatile Catalog current;

  private static final class Catalog {
    final String root;
    final Database database;
    final Set<String> questNpcs = ConcurrentHashMap.newKeySet();
    final ConcurrentHashMap<String, Kind> kinds = new ConcurrentHashMap<>();
    final ConcurrentHashMap<String, List<String>> sectors;

    Catalog(String root, Database database, Catalog prior) {
      this.root = Path.of(root).toAbsolutePath().normalize().toString();
      this.database = database;
      this.sectors = prior != null && this.root.equals(prior.root) ? prior.sectors : new ConcurrentHashMap<>();
    }
  }

  private NpcClassifier() {}

  private static Catalog catalog() {
    Catalog active = current;
    return active != null ? active : defaultCatalog();
  }

  private static synchronized Catalog defaultCatalog() {
    if (current == null) {
      current = new Catalog(org.jfzr.config.ServerConfig.load().effectiveResourceRoot(), null, null);
    }
    return current;
  }

  public static synchronized void bindSources(String root, Database database) {
    current = new Catalog(root, database, current);
  }

  public static synchronized void bindResourceRoot(String root) {
    Catalog prior = current;
    if (prior == null || !Path.of(root).toAbsolutePath().normalize().toString().equals(prior.root)) {
      current = new Catalog(root, prior == null ? null : prior.database, prior);
    }
  }

  public static synchronized void bindDatabase(Database database) {
    Catalog prior = catalog();
    current = new Catalog(prior.root, database, prior);
  }

  public static void markQuestNpcs(Collection<String> values) {
    register(catalog(), values);
  }

  public static void markQuestNpcs(Database owner, Collection<String> values) {
    Catalog active = catalog();
    if (active.database == owner) {
      register(active, values);
    }
  }

  private static void register(Catalog active, Collection<String> values) {
    if (values == null) {
      return;
    }
    for (String id : values) {
      if (id != null && !id.isBlank()) {
        active.questNpcs.add(id);
      }
    }
    log.info("[classifier] Registered {} quest NPCs; excluded from clear counts", active.questNpcs.size());
  }

  public static boolean isQuestNpc(String id) {
    return id != null && catalog().questNpcs.contains(id);
  }

  public static Kind kindOf(String id) {
    if (id == null || id.isEmpty()) {
      return Kind.UNKNOWN;
    }
    Catalog active = catalog();
    if (active.questNpcs.contains(id)) {
      return Kind.FRIENDLY;
    }
    return active.kinds.computeIfAbsent(id, name -> classifySource(active, name));
  }

  private static Kind classifySource(Catalog active, String id) {
    if (active.database != null) {
      try (var connection = active.database.open()) {
        Kind result = NpcKindSource.fromDatabase(connection, id);
        if (result != null) {
          return result;
        }
      } catch (SQLException failure) {
        throw new IllegalStateException("Read configured NPC classification failed for " + id, failure);
      }
    }
    return NpcKindSource.fromXml(active.root, id);
  }

  public static boolean countsForClear(String id) {
    return kindOf(id) == Kind.HOSTILE;
  }

  public static String kindName(String id) {
    return kindOf(id).name();
  }

  public static List<String> basePopInfos(String sector) {
    if (sector == null || sector.isBlank()) {
      return List.of();
    }
    Catalog active = catalog();
    return active.sectors.computeIfAbsent(sector, key -> loadBasePop(active.root, key));
  }

  private static List<String> loadBasePop(String root, String basePopKey) {
    List<String> entries = new ArrayList<>();
    Path path = Path.of(root, "Common", "Database", "Stage");
    if (!Files.isDirectory(path)) {
      return List.of();
    }
    String text = "<Id type=\"wstring\" value=\"" + basePopKey + "\" />";
    try (Stream<Path> stream = Files.walk(path, 3)) {
      for (Path currentPath : stream.filter(Files::isRegularFile).toList()) {
        String currentText = currentPath.getFileName().toString().toLowerCase();
        if (!currentText.startsWith("stage") || !currentText.endsWith(".xml")) {
          continue;
        }
        appendNpcIdsFromSector(currentPath, text, entries);
        if (!entries.isEmpty()) {
          log.info(
              "[npc] 基础 PopInfos 表 {}：{} 条（{}）",
              new Object[] {basePopKey, entries.size(), currentPath.getFileName()});
          break;
        }
      }
    } catch (Exception failure) {
      log.warn("[npc] 加载基础 PopInfos 失败 {}: {}", basePopKey, failure.toString());
    }
    return List.copyOf(entries);
  }

  private static void appendNpcIdsFromSector(Path currentPath, String text, List<String> entries)
      throws java.io.IOException {
    byte[] allBytes = Files.readAllBytes(currentPath);
    String localText =
        allBytes.length >= 2 && (allBytes[0] & 255) == 255 && (allBytes[1] & 255) == 254
            ? new String(allBytes, StandardCharsets.UTF_16LE)
            : new String(allBytes, StandardCharsets.UTF_8);
    int indexOf = localText.indexOf(text);
    if (indexOf < 0) {
      return;
    }
    int currentIndexOf =
        localText.indexOf("<Id type=\"wstring\" value=\"Sector", indexOf + text.length());
    String text2 =
        localText.substring(
            indexOf, currentIndexOf > indexOf ? currentIndexOf : localText.length());
    int localIndexOf = text2.indexOf("<PopInfos type=\"array\">");
    if (localIndexOf < 0) {
      return;
    }
    int indexOf2 = text2.indexOf("</PopInfos>", localIndexOf);
    Matcher matcher =
        Pattern.compile("<NpcId type=\"wstring\" value=\"([^\"]+)\"")
            .matcher(text2.substring(localIndexOf, indexOf2));

    while (matcher.find()) {
      entries.add(matcher.group(1));
    }
  }

  public static enum Kind {
    HOSTILE,
    FRIENDLY,
    SCENE_OBJECT,
    NEUTRAL,
    UNKNOWN;

    private Kind() {}
  }
}
