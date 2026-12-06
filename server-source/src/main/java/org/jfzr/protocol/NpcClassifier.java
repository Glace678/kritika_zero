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
  private static volatile String RES_ROOT = org.jfzr.config.ServerConfig.load().effectiveResourceRoot();
  private static final ConcurrentHashMap<String, NpcClassifier.Kind> CACHE = new ConcurrentHashMap<>();
  private static volatile Database database;
  private static final Set<String> QUEST_NPCS = ConcurrentHashMap.newKeySet();
  private static volatile String NPC_XML;
  private static final Object LOCK = new Object();
  private static final ConcurrentHashMap<String, List<String>> BASE_POP = new ConcurrentHashMap<>();

  public static synchronized void bindResourceRoot(String root) {
    String normalized = Path.of(root).toAbsolutePath().normalize().toString();
    if (!normalized.equals(RES_ROOT)) {
      RES_ROOT = normalized;
      CACHE.clear(); BASE_POP.clear(); QUEST_NPCS.clear(); synchronized (LOCK) { NPC_XML = null; }
    }
  }

  private NpcClassifier() {
  }

  public static void bindDatabase(Database var0) {
    synchronized (LOCK) {
      database = var0;
      CACHE.clear();
    }
  }

  public static void markQuestNpcs(Collection<String> var0) {
    if (var0 != null) {
      for (String var2 : var0) {
        if (var2 != null && !var2.isBlank()) {
          QUEST_NPCS.add(var2);
          CACHE.put(var2, NpcClassifier.Kind.FRIENDLY);
        }
      }

      log.info(
        "[classifier] \u2605\u5df2\u6ce8\u5165\u4efb\u52a1 NPC {} \u4e2a\uff08\u4e0d\u8ba1\u5165\u6e05\u573a\uff09\uff1a{}",
        QUEST_NPCS.size(),
        QUEST_NPCS.size() > 20 ? QUEST_NPCS.size() + " \u4e2a" : QUEST_NPCS
      );
    }
  }

  public static boolean isQuestNpc(String var0) {
    return var0 != null && QUEST_NPCS.contains(var0);
  }

  public static NpcClassifier.Kind kindOf(String var0) {
    if (var0 == null || var0.isEmpty()) {
      return NpcClassifier.Kind.UNKNOWN;
    } else if (QUEST_NPCS.contains(var0)) {
      return NpcClassifier.Kind.FRIENDLY;
    } else {
      NpcClassifier.Kind var1 = CACHE.get(var0);
      if (var1 != null) {
        return var1;
      } else {
        var1 = database == null ? classify(segment(var0)) : classifyDatabase(var0);
        CACHE.put(var0, var1);
        return var1;
      }
    }
  }

  private static NpcClassifier.Kind classifyDatabase(String var0) {
    try {
      NpcClassifier.Kind var7;
      try (
        Connection var1 = database.open();
        PreparedStatement var2 = var1.prepareStatement(
          "SELECT RaceId,Ignorable,AiScript,HpGaugeLine FROM (SELECT n.RaceId,n.Ignorable,n.AiScript,n.HpGaugeLine,0 AS priority,n.row_id FROM Npc n WHERE n.Id=? UNION ALL SELECT n.RaceId,COALESCE(a.Ignorable,n.Ignorable),n.AiScript,n.HpGaugeLine,1 AS priority,n.row_id FROM NamedNpc a JOIN Npc n ON n.Id=a.BaseNpcId WHERE a.Id=?) ORDER BY priority,row_id LIMIT 1"
        );
      ) {
        var2.setString(1, var0);
        var2.setString(2, var0);

        try (ResultSet var3 = var2.executeQuery()) {
          if (!var3.next()) {
            return classify(segment(var0));
          }

          boolean var4 = "true".equalsIgnoreCase(var3.getString(2)) || "1".equals(var3.getString(2));
          if ("Destructibleobject".equals(var3.getString(1))) {
            return var4 ? NpcClassifier.Kind.NEUTRAL : NpcClassifier.Kind.SCENE_OBJECT;
          }

          if (var4) {
            return NpcClassifier.Kind.FRIENDLY;
          }

          String var5 = var3.getString(3);
          String var6 = var3.getString(4);
          if (!"AI_Dummy".equals(var5) && !"AI_Object".equals(var5) || var6 != null && !var6.isBlank()) {
            return NpcClassifier.Kind.HOSTILE;
          }

          var7 = NpcClassifier.Kind.NEUTRAL;
        }
      }

      return var7;
    } catch (SQLException var14) {
      throw new IllegalStateException("Read configured NPC clear classification failed for " + var0, var14);
    }
  }

  public static boolean countsForClear(String var0) {
    return kindOf(var0) == NpcClassifier.Kind.HOSTILE;
  }

  public static String kindName(String var0) {
    return kindOf(var0).name();
  }

  private static NpcClassifier.Kind classify(String var0) {
    if (var0 == null) {
      return NpcClassifier.Kind.UNKNOWN;
    } else {
      String var1 = first(var0, "<Id type=\"wstring\" value=\"([^\"]*)\"");
      if (isQuestNpc(var1)) {
        return NpcClassifier.Kind.FRIENDLY;
      } else {
        var1 = first(var0, "<RaceId type=\"wstring\" value=\"([^\"]*)\"");
        String var2 = first(var0, "<AiScript type=\"wstring\" value=\"([^\"]*)\"");
        boolean var3 = var0.contains("<Ignorable type=\"bool\" value=\"true\"");
        boolean var4 = "Destructibleobject".equals(var1);
        if (var4) {
          return var3 ? NpcClassifier.Kind.NEUTRAL : NpcClassifier.Kind.SCENE_OBJECT;
        } else if (var3) {
          return NpcClassifier.Kind.FRIENDLY;
        } else {
          return ("AI_Dummy".equals(var2) || "AI_Object".equals(var2)) && !var0.contains("<HpGaugeLine")
            ? NpcClassifier.Kind.NEUTRAL
            : NpcClassifier.Kind.HOSTILE;
        }
      }
    }
  }

  private static String first(String var0, String var1) {
    Matcher var2 = Pattern.compile(var1).matcher(var0);
    return var2.find() ? var2.group(1) : "";
  }

  private static String segment(String var0) {
    String var1 = npcXml();
    int var2 = var1.indexOf("value=\"" + var0 + "\"");
    if (var2 < 0) {
      return null;
    } else {
      int var3 = var1.lastIndexOf("<item type=\"Apple::Sdb::Npc\">", var2);
      if (var3 < 0) {
        var3 = var2;
      }

      int var4 = var1.indexOf("</item>", var3);
      return var1.substring(var3, var4 > var3 ? var4 + 7 : Math.min(var1.length(), var3 + 4000));
    }
  }

  public static List<String> basePopInfos(String var0) {
    return var0 != null && !var0.isBlank() ? BASE_POP.computeIfAbsent(var0, NpcClassifier::loadBasePop) : List.of();
  }

  private static List<String> loadBasePop(String var0) {
    ArrayList var1 = new ArrayList();
    Path var2 = Path.of(RES_ROOT, "Common", "Database", "Stage");
    if (!Files.isDirectory(var2)) {
      return var1;
    } else {
      String var3 = "<Id type=\"wstring\" value=\"" + var0 + "\" />";

      try (Stream<Path> var4 = Files.walk(var2, 3)) {
        for (Path var6 : (java.lang.Iterable<Path>)(java.lang.Iterable<?>)(var4.filter(var0x -> Files.isRegularFile(var0x)).toList())) {
          String var7 = var6.getFileName().toString().toLowerCase();
          if (var7.startsWith("stage") && var7.endsWith(".xml")) {
            byte[] var8 = Files.readAllBytes(var6);
            String var9 = var8.length >= 2 && (var8[0] & 255) == 255 && (var8[1] & 255) == 254
              ? new String(var8, StandardCharsets.UTF_16LE)
              : new String(var8, StandardCharsets.UTF_8);
            int var10 = var9.indexOf(var3);
            if (var10 >= 0) {
              int var11 = var9.indexOf("<Id type=\"wstring\" value=\"Sector", var10 + var3.length());
              String var12 = var9.substring(var10, var11 > var10 ? var11 : var9.length());
              int var13 = var12.indexOf("<PopInfos type=\"array\">");
              if (var13 >= 0) {
                int var14 = var12.indexOf("</PopInfos>", var13);
                Matcher var15 = Pattern.compile("<NpcId type=\"wstring\" value=\"([^\"]+)\"").matcher(var12.substring(var13, var14));

                while (var15.find()) {
                  var1.add(var15.group(1));
                }

                if (!var1.isEmpty()) {
                  log.info("[npc] \u57fa\u7840 PopInfos \u8868 {}\uff1a{} \u6761\uff08{}\uff09", new Object[]{var0, var1.size(), var6.getFileName()});
                  break;
                }
              }
            }
          }
        }
      } catch (Exception var18) {
        log.warn("[npc] \u88c5\u8f7d\u57fa\u7840 PopInfos \u5931\u8d25 {}: {}", var0, var18.toString());
      }

      return var1;
    }
  }

  private static String npcXml() {
    String var0 = NPC_XML;
    if (var0 != null) {
      return var0;
    } else {
      synchronized (LOCK) {
        if (NPC_XML == null) {
          StringBuilder var2 = new StringBuilder();
          Path var3 = Path.of(RES_ROOT, "Common", "Database", "NpcList");
          if (Files.isDirectory(var3)) {
            try (Stream<Path> var4 = Files.walk(var3)) {
              for (Path var6 : (java.lang.Iterable<Path>)(java.lang.Iterable<?>)(var4.filter(var0x -> Files.isRegularFile(var0x)).toList())) {
                if (var6.toString().toLowerCase().endsWith(".xml")) {
                  byte[] var7 = Files.readAllBytes(var6);
                  var2.append(
                    var7.length >= 2 && (var7[0] & 255) == 255 && (var7[1] & 255) == 254
                      ? new String(var7, StandardCharsets.UTF_16LE)
                      : new String(var7, StandardCharsets.UTF_8)
                  );
                }
              }
            } catch (Exception var11) {
              log.warn("[npc] \u88c5\u8f7d NpcList \u5931\u8d25: {}", var11.toString());
            }
          }

          NPC_XML = var2.toString();
          log.info("[npc] NpcList SDB \u5df2\u88c5\u8f7d\uff08{} \u5b57\u7b26\uff0c\u5206\u7c7b\u5668\u5c31\u7eea\uff09", NPC_XML.length());
        }

        return NPC_XML;
      }
    }
  }

  public static enum Kind {
    HOSTILE,
    FRIENDLY,
    SCENE_OBJECT,
    NEUTRAL,
    UNKNOWN;

    private Kind() {
    }
  }
}
