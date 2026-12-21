/*
 * 【模块职责】识别场景 NPC 类型以及哪些实体应计入清场。
 * 【上游入口与下游输出】GameContext 绑定资源根和数据库；读取 Npc、NamedNpc，并由战斗与经验模块查询。
 * 【线程模型与不变量】有静态缓存；切资源和库须按现有绑定顺序，不可把未知身份随意视作敌人。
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
  private static volatile String RES_ROOT =
      org.jfzr.config.ServerConfig.load().effectiveResourceRoot();
  private static final ConcurrentHashMap<String, NpcClassifier.Kind> CACHE =
      new ConcurrentHashMap<>();
  private static volatile Database database;
  private static final Set<String> QUEST_NPCS = ConcurrentHashMap.newKeySet();
  private static final Object LOCK = new Object();
  private static final ConcurrentHashMap<String, List<String>> BASE_POP = new ConcurrentHashMap<>();

  public static synchronized void bindResourceRoot(String root) {
    String normalized = Path.of(root).toAbsolutePath().normalize().toString();
    if (!normalized.equals(RES_ROOT)) {
      RES_ROOT = normalized;
      CACHE.clear();
      BASE_POP.clear();
      QUEST_NPCS.clear();
    }
  }

  private NpcClassifier() {}

  public static void bindDatabase(Database inputDatabase) {
    synchronized (LOCK) {
      database = inputDatabase;
      CACHE.clear();
    }
  }

  public static void markQuestNpcs(Collection<String> values) {
    if (values == null) {
      return;
    }
    for (String id : values) {
      if (id != null && !id.isBlank()) {
        QUEST_NPCS.add(id);
        CACHE.put(id, Kind.FRIENDLY);
      }
    }
    log.info("[classifier] Registered {} quest NPCs; excluded from clear counts", QUEST_NPCS.size());
  }

  public static boolean isQuestNpc(String isQuestNpcKey) {
    return isQuestNpcKey != null && QUEST_NPCS.contains(isQuestNpcKey);
  }

  public static Kind kindOf(String id) {
    if (id == null || id.isEmpty()) {
      return Kind.UNKNOWN;
    }
    if (isQuestNpc(id)) {
      return Kind.FRIENDLY;
    }
    Kind known = CACHE.get(id);
    if (known != null) {
      return known;
    }
    Kind result = classifySource(id);
    CACHE.put(id, result);
    return result;
  }

  private static Kind classifySource(String id) {
    Database source = database;
    if (source != null) {
      try (var connection = source.open()) {
        Kind result = NpcKindSource.fromDatabase(connection, id);
        if (result != null) {
          return result;
        }
      } catch (SQLException failure) {
        throw new IllegalStateException("Read configured NPC classification failed for " + id, failure);
      }
    }
    return NpcKindSource.fromXml(RES_ROOT, id);
  }

  public static boolean countsForClear(String id) {
    return kindOf(id) == Kind.HOSTILE;
  }

  public static String kindName(String id) {
    return kindOf(id).name();
  }

  public static List<String> basePopInfos(String basePopInfosKey) {
    return basePopInfosKey != null && !basePopInfosKey.isBlank()
        ? BASE_POP.computeIfAbsent(basePopInfosKey, NpcClassifier::loadBasePop)
        : List.of();
  }

  private static List<String> loadBasePop(String basePopKey) {
    List<String> entries = new ArrayList<>();
    Path path = Path.of(RES_ROOT, "Common", "Database", "Stage");
    if (!Files.isDirectory(path)) {
      return entries;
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
    return entries;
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
