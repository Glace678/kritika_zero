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
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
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
    if (values != null) {
      for (String text : values) {
        if (text != null && !text.isBlank()) {
          QUEST_NPCS.add(text);
          CACHE.put(text, NpcClassifier.Kind.FRIENDLY);
        }
      }

      log.info(
          "[classifier] ★已注入任务 NPC {} 个（不计入清场）：{}",
          QUEST_NPCS.size(),
          QUEST_NPCS.size() > 20 ? QUEST_NPCS.size() + " \u4e2a" : QUEST_NPCS);
    }
  }

  public static boolean isQuestNpc(String isQuestNpcKey) {
    return isQuestNpcKey != null && QUEST_NPCS.contains(isQuestNpcKey);
  }

  public static NpcClassifier.Kind kindOf(String kindOfKey) {
    if (kindOfKey == null || kindOfKey.isEmpty()) {
      return NpcClassifier.Kind.UNKNOWN;
    } else if (QUEST_NPCS.contains(kindOfKey)) {
      return NpcClassifier.Kind.FRIENDLY;
    } else {
      NpcClassifier.Kind kind = CACHE.get(kindOfKey);
      if (kind != null) {
        return kind;
      } else {
        kind = database == null ? classify(segment(kindOfKey)) : classifyDatabase(kindOfKey);
        CACHE.put(kindOfKey, kind);
        return kind;
      }
    }
  }

  private static NpcClassifier.Kind classifyDatabase(String classifyDatabaseKey) {
    try {
      NpcClassifier.Kind kind;
      try (Connection connection = database.open();
          PreparedStatement findNpc =
              connection.prepareStatement(
                  "SELECT RaceId,Ignorable,AiScript,HpGaugeLine FROM (SELECT n.RaceId,n.Ignorable,n.AiScript,n.HpGaugeLine,0 AS priority,n.row_id FROM Npc n WHERE n.Id=? UNION ALL SELECT n.RaceId,COALESCE(a.Ignorable,n.Ignorable),n.AiScript,n.HpGaugeLine,1 AS priority,n.row_id FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId WHERE a.Id=?) ORDER BY priority,row_id LIMIT 1"); ) {
        findNpc.setString(1, classifyDatabaseKey);
        findNpc.setString(2, classifyDatabaseKey);

        try (ResultSet rows = findNpc.executeQuery()) {
          if (!rows.next()) {
            return classify(segment(classifyDatabaseKey));
          }

          boolean enabled =
              "true".equalsIgnoreCase(rows.getString(2)) || "1".equals(rows.getString(2));
          if ("Destructibleobject".equals(rows.getString(1))) {
            return enabled ? NpcClassifier.Kind.NEUTRAL : NpcClassifier.Kind.SCENE_OBJECT;
          }

          if (enabled) {
            return NpcClassifier.Kind.FRIENDLY;
          }

          String text = rows.getString(3);
          String currentText = rows.getString(4);
          if (!"AI_Dummy".equals(text) && !"AI_Object".equals(text)
              || currentText != null && !currentText.isBlank()) {
            return NpcClassifier.Kind.HOSTILE;
          }

          kind = NpcClassifier.Kind.NEUTRAL;
        }
      }

      return kind;
    } catch (SQLException sqlFailure) {
      throw new IllegalStateException(
          "Read configured NPC clear classification failed for " + classifyDatabaseKey, sqlFailure);
    }
  }

  public static boolean countsForClear(String countsForClearKey) {
    return kindOf(countsForClearKey) == NpcClassifier.Kind.HOSTILE;
  }

  public static String kindName(String kindNameKey) {
    return kindOf(kindNameKey).name();
  }

  private static NpcClassifier.Kind classify(String classifyKey) {
    if (classifyKey == null) {
      return NpcClassifier.Kind.UNKNOWN;
    } else {
      String currentFirst = first(classifyKey, "<Id type=\"wstring\" value=\"([^\"]*)\"");
      if (isQuestNpc(currentFirst)) {
        return NpcClassifier.Kind.FRIENDLY;
      } else {
        currentFirst = first(classifyKey, "<RaceId type=\"wstring\" value=\"([^\"]*)\"");
        String localFirst = first(classifyKey, "<AiScript type=\"wstring\" value=\"([^\"]*)\"");
        boolean contains = classifyKey.contains("<Ignorable type=\"bool\" value=\"true\"");
        boolean enabled = "Destructibleobject".equals(currentFirst);
        if (enabled) {
          return contains ? NpcClassifier.Kind.NEUTRAL : NpcClassifier.Kind.SCENE_OBJECT;
        } else if (contains) {
          return NpcClassifier.Kind.FRIENDLY;
        } else {
          return ("AI_Dummy".equals(localFirst) || "AI_Object".equals(localFirst))
                  && !classifyKey.contains("<HpGaugeLine")
              ? NpcClassifier.Kind.NEUTRAL
              : NpcClassifier.Kind.HOSTILE;
        }
      }
    }
  }

  private static String first(String firstKey, String inputFirstKey) {
    Matcher matcher = Pattern.compile(inputFirstKey).matcher(firstKey);
    return matcher.find() ? matcher.group(1) : "";
  }

  private static String segment(String id) {
    return NpcXmlCatalog.segment(RES_ROOT, id);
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
