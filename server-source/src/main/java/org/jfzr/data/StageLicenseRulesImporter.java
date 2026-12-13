package org.jfzr.data;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import javax.xml.stream.XMLInputFactory;
import javax.xml.stream.XMLStreamException;
import javax.xml.stream.XMLStreamReader;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class StageLicenseRulesImporter {
  private static final Logger log = LoggerFactory.getLogger(StageLicenseRulesImporter.class);
  private static final String IMPORT_VERSION = "stage-license-rules-v1";

  private StageLicenseRulesImporter() {
  }

  public static void apply(Database var0, String var1) {
    Path var2 = var1 != null && !var1.isBlank() ? Path.of(var1).toAbsolutePath().normalize() : var0.file().getParent().resolve("../../Resource").normalize();

    try {
      try (Connection var3 = var0.open()) {
        Path var4 = var2.resolve("Common/Database").toRealPath();
        var3.setAutoCommit(false);

        try {
          StageLicenseRulesImporter.Selection var5 = selectSources(var3, "StageInfo", false);
          StageLicenseRulesImporter.Selection var6 = selectSources(var3, "Quest", true);
          TreeMap<String, StageLicenseRulesImporter.Source> var7 = new TreeMap<>();

          for (String var9 : var5.files()) {
            var7.computeIfAbsent(var9, StageLicenseRulesImporter.Source::new);
          }

          for (String var26 : var6.files()) {
            var7.computeIfAbsent(var26, StageLicenseRulesImporter.Source::new);
          }

          var5.owners().forEach((var1x, var2x) -> ((StageLicenseRulesImporter.Source)var7.get(var2x)).stages.add(var1x));
          var6.owners().forEach((var1x, var2x) -> ((StageLicenseRulesImporter.Source)var7.get(var2x)).quests.add(var1x));
          String var25 = Files.exists(var4.resolve("GeneralInfo_CN.xml")) ? "GeneralInfo_CN.xml" : "GeneralInfo.xml";
          var7.computeIfAbsent(var25, StageLicenseRulesImporter.Source::new).general = true;
          java.util.Map<String, String> prior = new java.util.HashMap<>();
          try (PreparedStatement stmt = var3.prepareStatement("SELECT source,stamp FROM gameplay_import_state WHERE source LIKE ?")) {
            stmt.setString(1, IMPORT_VERSION + ":%");
            try (ResultSet rs = stmt.executeQuery()) { while (rs.next()) prior.put(rs.getString(1), rs.getString(2)); }
          }
          int var27 = 0;
          var sourcesList = new ArrayList<StageLicenseRulesImporter.Source>(var7.values());
          var resolvedPaths = new Path[sourcesList.size()];
          for (int idx = 0; idx < sourcesList.size(); idx++) {
            resolvedPaths[idx] = safeFile(var4, sourcesList.get(idx).relative);
          }
          String[] computedStamps = new String[sourcesList.size()];
          int threads = Math.min(Math.max(1, Runtime.getRuntime().availableProcessors()), Math.min(4, Math.max(1, sourcesList.size())));
          if (threads > 1 && sourcesList.size() >= 4) {
            var pool = java.util.concurrent.Executors.newFixedThreadPool(threads);
            try {
              var futures = new ArrayList<java.util.concurrent.Future<String>>(sourcesList.size());
              for (int idx = 0; idx < sourcesList.size(); idx++) {
                final Path fp = resolvedPaths[idx];
                final StageLicenseRulesImporter.Source src = sourcesList.get(idx);
                futures.add(pool.submit(() -> stamp(fp, src)));
              }
              for (int idx = 0; idx < futures.size(); idx++) {
                try {
                  computedStamps[idx] = futures.get(idx).get();
                } catch (java.util.concurrent.ExecutionException ee) {
                  if (ee.getCause() instanceof Exception ex) throw ex;
                  throw new IllegalStateException(ee.getCause());
                }
              }
            } finally {
              pool.shutdownNow();
            }
          } else {
            for (int idx = 0; idx < sourcesList.size(); idx++) {
              computedStamps[idx] = stamp(resolvedPaths[idx], sourcesList.get(idx));
            }
          }

          for (int idx = 0; idx < sourcesList.size(); idx++) {
            StageLicenseRulesImporter.Source var11 = sourcesList.get(idx);
            Path var12 = resolvedPaths[idx];
            String var13 = computedStamps[idx];
            String var14 = "stage-license-rules-v1:" + var11.relative;
            if (!var13.equals(prior.get(var14))) {
              importFile(var3, var12, var11);

              try (PreparedStatement var15 = var3.prepareStatement(
                  "INSERT INTO gameplay_import_state(source,stamp) VALUES(?,?) ON CONFLICT(source) DO UPDATE SET stamp=excluded.stamp"
                )) {
                var15.setString(1, var14);
                var15.setString(2, var13);
                var15.executeUpdate();
              }

              var27++;
            }
          }

          var3.commit();
          log.info("[stage-license-import] Imported {} changed source files; administrator values preserved", var27);
        } catch (Exception var21) {
          var3.rollback();
          throw var21;
        }
      }
    } catch (Exception var23) {
      throw new IllegalStateException("Import stage difficulty/license rules failed", var23);
    }
  }

  private static StageLicenseRulesImporter.Selection selectSources(Connection var0, String var1, boolean var2) throws Exception {
    LinkedHashMap var3 = new LinkedHashMap();
    LinkedHashSet var4 = new LinkedHashSet();

    try (
      Statement var5 = var0.createStatement();
      ResultSet var6 = var5.executeQuery("SELECT Id,src_file FROM " + var1 + " ORDER BY row_id");
    ) {
      while (var6.next()) {
        String var7 = var6.getString(2);
        if (var7 != null && !var7.isBlank()) {
          var7 = var7.replace('\\', '/');
          var4.add(var7);
          String var8 = var6.getString(1);
          if (var8 != null && !var8.isBlank()) {
            String var9 = (String)var3.get(var8);
            if (var9 == null || var2 && questPriority(var7) < questPriority(var9)) {
              var3.put(var8, var7);
            }
          }
        }
      }
    }

    return new StageLicenseRulesImporter.Selection(var3, var4);
  }

  private static int questPriority(String var0) {
    String var1 = var0.toLowerCase(java.util.Locale.ROOT);
    if (var1.equals("quest/quest_cn.xml")) {
      return 0;
    } else {
      String var2 = var1.substring(var1.lastIndexOf(47) + 1);
      if (!var2.startsWith("cn_") && !var2.contains("_cn.") && !var2.contains("_cn_")) {
        return var1.equals("quest/quest.xml") ? 2 : 3;
      } else {
        return 1;
      }
    }
  }

  private static Path safeFile(Path var0, String var1) throws Exception {
    Path var2 = Path.of(var1);
    if (var2.isAbsolute()) {
      throw new IllegalArgumentException("Absolute static source path: " + var1);
    } else {
      Path var3 = var0.resolve(var2).normalize();
      if (!var3.startsWith(var0)) {
        throw new IllegalArgumentException("Static source escapes database root: " + var1);
      } else {
        Path var4 = var3.toRealPath();
        if (var4.startsWith(var0) && Files.isRegularFile(var4)) {
          return var4;
        } else {
          throw new IllegalArgumentException("Invalid static source file: " + var1);
        }
      }
    }
  }

  private static String stamp(Path var0, StageLicenseRulesImporter.Source var1) throws Exception {
    MessageDigest var2 = MessageDigest.getInstance("SHA-256");

    for (String var4 : var1.stages) {
      var2.update(("stage:" + var4 + "\u0000").getBytes(StandardCharsets.UTF_8));
    }

    for (String var6 : var1.quests) {
      var2.update(("quest:" + var6 + "\u0000").getBytes(StandardCharsets.UTF_8));
    }

    var2.update((byte)(var1.general ? 1 : 0));
    // Restored resources may keep both size and timestamp. Hash the bytes and their owner set with a 64 KiB buffer.
    byte[] buf = new byte[65536];
    try (InputStream in = Files.newInputStream(var0)) {
      int read;
      while ((read = in.read(buf)) != -1) {
        var2.update(buf, 0, read);
      }
    }
    return var0 + ":" + HexFormat.of().formatHex(var2.digest());
  }

  private static void importFile(Connection var0, Path var1, StageLicenseRulesImporter.Source var2) throws Exception {
    XMLInputFactory var3 = XMLInputFactory.newFactory();
    var3.setProperty("javax.xml.stream.supportDTD", false);
    var3.setProperty("javax.xml.stream.isSupportingExternalEntities", false);
    var3.setXMLResolver((var0x, var1x, var2x, var3x) -> {
      throw new XMLStreamException("External XML references are forbidden");
    });

    try (
      InputStream var4 = Files.newInputStream(var1);
      PreparedStatement var5 = var0.prepareStatement("INSERT OR IGNORE INTO stage_difficulty_rule(stage_id,difficulty,rule_value,source) VALUES(?,?,?,?)");
      PreparedStatement var6 = var0.prepareStatement(
        "INSERT OR IGNORE INTO quest_stage_license_reward(quest_id,event,stage_id,difficulty,source) VALUES(?,?,?,?,?)"
      );
      PreparedStatement var7 = var0.prepareStatement("INSERT OR IGNORE INTO stage_default_license(class_code,stage_id,difficulty,source) VALUES(?,?,?,?)");
    ) {
      XMLStreamReader var8 = var3.createXMLStreamReader(var4);

      try {
        while (var8.hasNext()) {
          int var9 = var8.next();
          forbidDtd(var9);
          if (var9 == 1) {
            String var10 = var8.getAttributeValue(null, "type");
            if (var10 != null && var10.endsWith("::StageInfo")) {
              readRecord(var8, var2, false, var5, var6);
            } else if (var10 != null && var10.endsWith("::Quest")) {
              readRecord(var8, var2, true, var5, var6);
            } else if (var2.general && var8.getLocalName().equals("DefaultLicenses")) {
              readDefaults(readElement(var8, 0), "", var2.relative, var7);
            } else if (var2.general && var8.getLocalName().equals("DefaultLicensesByClass")) {
              StageLicenseRulesImporter.Element var11 = readElement(var8, 0);

              for (StageLicenseRulesImporter.Element var13 : var11.children) {
                if (isPair(var13)) {
                  String var14 = required(var13.child("key"), "default license class").trim();
                  if (var14.isEmpty()) {
                    throw new IllegalArgumentException("Empty default-license class");
                  }

                  StageLicenseRulesImporter.Element var15 = var13.child("value");
                  if (var15 == null) {
                    throw new IllegalArgumentException("Missing per-class default-license array");
                  }

                  readDefaults(var15, var14, var2.relative, var7);
                }
              }
            }
          }
        }

        var5.executeBatch();
        var6.executeBatch();
        var7.executeBatch();
      } finally {
        var8.close();
      }
    }
  }

  private static void readRecord(XMLStreamReader var0, StageLicenseRulesImporter.Source var1, boolean var2, PreparedStatement var3, PreparedStatement var4) throws Exception {
    String var5 = null;
    ArrayList var6 = new ArrayList();
    ArrayList var7 = new ArrayList();
    int var8 = 1;

    while (var0.hasNext() && var8 > 0) {
      int var9 = var0.next();
      forbidDtd(var9);
      if (var9 == 1) {
        if (++var8 == 2) {
          String var10 = var0.getLocalName();
          if (var10.equals("Id")) {
            var5 = var0.getAttributeValue(null, "value");
          } else if (!var2 && var10.equals("DifficultyInfos")) {
            StageLicenseRulesImporter.Element var19 = readElement(var0, 0);

            for (StageLicenseRulesImporter.Element var21 : var19.children) {
              if (isPair(var21)) {
                var6.add(
                  new StageLicenseRulesImporter.Rule(required(var21.child("key"), "difficulty").trim(), required(var21.child("value"), "difficulty rule"))
                );
              }
            }

            var8--;
          } else if (var2 && (var10.equals("AcceptReward") || var10.equals("CompleteReward"))) {
            StageLicenseRulesImporter.Element var11 = readElement(var0, 0);
            StageLicenseRulesImporter.Element var12 = var11.child("LicensesToGive");
            if (var12 != null) {
              for (StageLicenseRulesImporter.Element var14 : var12.children) {
                if (isPair(var14)) {
                  var7.add(
                    new StageLicenseRulesImporter.Reward(
                      var10.equals("AcceptReward") ? "ACCEPT" : "COMPLETE",
                      required(var14.child("key"), "reward stage").trim(),
                      required(var14.child("value"), "reward difficulty").trim()
                    )
                  );
                }
              }
            }

            var8--;
          }
        }
      } else if (var9 == 2) {
        var8--;
      }
    }

    if (var8 != 0) {
      throw new XMLStreamException("Incomplete static record");
    } else if (var5 != null && !var5.isBlank()) {
      if (!var2 && var1.stages.contains(var5)) {
        for (StageLicenseRulesImporter.Rule var17 : (java.lang.Iterable<StageLicenseRulesImporter.Rule>)(java.lang.Iterable<?>)(var6)) {
          if (var17.difficulty.isEmpty()) {
            throw new IllegalArgumentException("Empty stage difficulty for " + var5);
          }

          var3.setString(1, var5);
          var3.setString(2, var17.difficulty);
          var3.setString(3, var17.raw);
          var3.setString(4, var1.relative);
          var3.addBatch();
        }
      }

      if (var2 && var1.quests.contains(var5)) {
        for (StageLicenseRulesImporter.Reward var18 : (java.lang.Iterable<StageLicenseRulesImporter.Reward>)(java.lang.Iterable<?>)(var7)) {
          if (var18.stage.isEmpty() || var18.difficulty.isEmpty()) {
            throw new IllegalArgumentException("Empty quest license for " + var5);
          }

          var4.setString(1, var5);
          var4.setString(2, var18.event);
          var4.setString(3, var18.stage);
          var4.setString(4, var18.difficulty);
          var4.setString(5, var1.relative);
          var4.addBatch();
        }
      }
    }
  }

  private static StageLicenseRulesImporter.Element readElement(XMLStreamReader var0, int var1) throws Exception {
    if (var1 > 32) {
      throw new XMLStreamException("Static license subtree is too deep");
    } else {
      String var2 = var0.getLocalName();
      String var3 = var0.getAttributeValue(null, "type");
      String var4 = var0.getAttributeValue(null, "value");
      ArrayList var5 = new ArrayList();

      while (var0.hasNext()) {
        int var6 = var0.next();
        forbidDtd(var6);
        if (var6 == 1) {
          var5.add(readElement(var0, var1 + 1));
        } else if (var6 == 2) {
          return new StageLicenseRulesImporter.Element(var2, var3, var4, var5);
        }
      }

      throw new XMLStreamException("Incomplete static license subtree");
    }
  }

  private static void readDefaults(StageLicenseRulesImporter.Element var0, String var1, String var2, PreparedStatement var3) throws Exception {
    for (StageLicenseRulesImporter.Element var5 : var0.children) {
      StageLicenseRulesImporter.Element var6 = var5.child("StageId");
      StageLicenseRulesImporter.Element var7 = var5.child("Difficulty");
      if (var6 != null && var7 != null) {
        String var8 = required(var6, "default stage").trim();
        String var9 = required(var7, "default difficulty").trim();
        if (!var8.isEmpty() && !var9.isEmpty()) {
          var3.setString(1, var1);
          var3.setString(2, var8);
          var3.setString(3, var9);
          var3.setString(4, var2);
          var3.addBatch();
          continue;
        }

        throw new IllegalArgumentException("Empty default-license value");
      }

      throw new IllegalArgumentException("Malformed default-license item");
    }
  }

  private static boolean isPair(StageLicenseRulesImporter.Element var0) {
    return var0.name.equals("item") && "pair".equals(var0.type);
  }

  private static String required(StageLicenseRulesImporter.Element var0, String var1) {
    if (var0 != null && var0.value != null) {
      return var0.value;
    } else {
      throw new IllegalArgumentException("Missing static " + var1);
    }
  }

  private static void forbidDtd(int var0) throws XMLStreamException {
    if (var0 == 11) {
      throw new XMLStreamException("DTD is forbidden in static license sources");
    }
  }

  private static record Element(String name, String type, String value, List<StageLicenseRulesImporter.Element> children) {
    StageLicenseRulesImporter.Element child(String var1) {
      for (StageLicenseRulesImporter.Element var3 : this.children) {
        if (var3.name.equals(var1)) {
          return var3;
        }
      }

      return null;
    }
  }

  private static record Reward(String event, String stage, String difficulty) {
  }

  private static record Rule(String difficulty, String raw) {
  }

  private static record Selection(Map<String, String> owners, Set<String> files) {
  }

  private static final class Source {
    final String relative;
    final Set<String> stages = new TreeSet<>();
    final Set<String> quests = new TreeSet<>();
    boolean general;

    Source(String var1) {
      this.relative = var1;
    }
  }
}
