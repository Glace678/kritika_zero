package org.jfzr.game;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.Map.Entry;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterPromotionDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.data.dao.QuestAuxiliaryDao;
import org.jfzr.data.dao.VipEffectsDao;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class PlayerStatusCalculator {
  private static final Logger log = LoggerFactory.getLogger(PlayerStatusCalculator.class);
  private static final String NUMBER = "[-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?";
  private static final Pattern GROWTH = Pattern.compile(
    "PlayerStatus\\[\"([A-Za-z0-9_]+)\"\\]\\[\"([A-Za-z0-9_]+)\"\\]\\.(Basis|Increment)\\s*=\\s*([-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?)\\s*;"
  );
  private static final Pattern SETTER = Pattern.compile(
    "actor:Set(Int64|Int|Float)\\(\\s*\"([^\"]+)\"\\s*,\\s*([-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?)\\s*\\)\\s*;?"
  );
  private static final Pattern RANGE = Pattern.compile(
    "\\(\\s*([-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?)\\s*,\\s*([-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?)\\s*\\)"
  );
  private static final Set<String> COMBAT_DEFAULTS = Set.of(
    "CriticalDamageRate", "DamagePlusRate", "DamagePlus", "DamageMinusRate", "DamageMinus", "TierAttackPower", "CriticalDamageRatePlusToMonster"
  );
  private final Database db;
  private final String resourceRoot;
  private final Path formulaRoot;
  private final Map<Long, Set<String>> equipmentKeys = new HashMap<>();
  private final Set<String> enhancementWarnings = new HashSet<>();
  private PlayerStatusCalculator.Formula formula;
  private String fileStamp;
  private record CacheKey(String cls,int level,String equipment,String formula,org.jfzr.feature.Phase3Gear.Revision state){}
  private record Cached(CacheKey key,Result result){}
  private final java.util.LinkedHashMap<Long,Cached> cached=new java.util.LinkedHashMap<>(32,.75f,true);
  private Map<String,Metadata> catalogMetadata;

  public PlayerStatusCalculator(Database var1, String var2) {
    this.db = var1;
    Path var3 = var2 != null && !var2.isBlank() ? Path.of(var2).toAbsolutePath().normalize() : var1.file().getParent().resolve("../../Resource").normalize();
    this.resourceRoot = var3.toString();
    this.formulaRoot = var3.resolve("Common/Script/Formula");
  }

  public synchronized PlayerStatusCalculator.Result calculate(String var1, int var2, EquipmentSnapshot var3) {
    if (var2 >= 1 && var3 != null) {
      try {
        PlayerStatusCalculator.Formula var4 = this.loadFormula();
        boolean available=org.jfzr.feature.SoloGuildProgress.catalog(db)!=null;
        var rev=available?org.jfzr.feature.Phase3Gear.revision(db,var3.characterId()):null;
        var ck=new CacheKey(var1,var2,var3.revision(),var4.version(),rev);
        var last=cached.get(var3.characterId());
        if(rev!=null&&last!=null&&last.key.equals(ck))return last.result;
        if(catalogMetadata==null)catalogMetadata=java.util.Collections.unmodifiableMap(this.readMetadata());
        Map var5=catalogMetadata;
        TreeMap<String, Double> var6 = new TreeMap<>();
        Map var7 = var4.classes().get(var1);
        if (var7 == null) {
          String var8 = new CharacterPromotionDao(this.db).templateClass(var1);
          var7 = var8 == null ? var4.classes().get("DEFAULT") : var4.classes().getOrDefault(var8, var4.classes().get("DEFAULT"));
        }

        if (var7 == null) {
          throw new IllegalStateException("PlayerStatus.lua has no DEFAULT class");
        } else {
          for (Entry var9 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(var7.entrySet())) {
            PlayerStatusCalculator.Growth var10 = (PlayerStatusCalculator.Growth)var9.getValue();
            var6.put((String)var9.getKey(), var10.basis() + var10.increment() * (double)(var2 - 1));
          }

          HashMap var20 = new HashMap<>(var4.types());
          VipEffectsDao var21 = new VipEffectsDao(this.db);

          for (String var11 : var21.allStatusKeys()) {
            var6.putIfAbsent(var11, 0.0);
          }

          Set var23 = this.equipmentKeys.computeIfAbsent(var3.characterId(), var0 -> new TreeSet<>());

          for (EquipmentSnapshot.Item var12 : var3.items()) {
            var23.addAll(var12.status().keySet());
            var23.addAll(var12.baseStatus().keySet());
            if (!db.solo().enabled() && var12.enhanceLevel() != 0 && this.enhancementWarnings.add(var12.definitionId())) {
              log.warn(
                "Enhance.lua defines fees, not stat scaling; final equipment Status must already include resolved enhancement for {}", var12.definitionId()
              );
            }
          }

          for (String var27 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var23)) {
            PlayerStatusCalculator.Metadata var13 = (PlayerStatusCalculator.Metadata)var5.get(var27);
            if (var13 != null && var13.numeric() || var20.containsKey(var27)) {
              var6.putIfAbsent(var27, 0.0);
            }
          }

          HashSet var26 = new HashSet(var6.keySet());
          var26.addAll(COMBAT_DEFAULTS);
          var4.commonDefaults().forEach((var2x, var3x) -> {
            if (var26.contains(var2x)) {
              var6.put(var2x, var3x);
            }
          });
          var4.playerDefaults().forEach((var2x, var3x) -> {
            if (var26.contains(var2x)) {
              var6.put(var2x, var3x);
            }
          });

          for (EquipmentSnapshot.Item var30 : var3.items()) {
            for (Entry var15 : var30.baseStatus().entrySet()) {
              PlayerStatusCalculator.Metadata var16 = (PlayerStatusCalculator.Metadata)var5.get(var15.getKey());
              String var17 = var16 == null ? (String)var20.get(var15.getKey()) : var16.type();
              if (!numeric(var17)) {
                throw new IllegalArgumentException("Base status is not a numeric actor field: " + (String)var15.getKey());
              }

              var6.merge((String)var15.getKey(), db.solo().equipment((String)var15.getKey(),var30.enhanceLevel(),((Float)var15.getValue()).doubleValue()), Double::sum);
            }

            if (var30.panelAttackPower() != null) {
              var6.merge("AttackPower", db.solo().equipment("AttackPower",var30.enhanceLevel(),var30.panelAttackPower()), Double::sum);
            }

            for (Entry var35 : var30.status().entrySet()) {
              PlayerStatusCalculator.Metadata var37 = (PlayerStatusCalculator.Metadata)var5.get(var35.getKey());
              String var39 = var37 == null ? (String)var20.get(var35.getKey()) : var37.type();
              if (!numeric(var39)) {
                throw new IllegalArgumentException("Equipment status is not a known numeric actor field: " + (String)var35.getKey());
              }

              if (!Float.isFinite((Float)var35.getValue())) {
                throw new IllegalArgumentException("Non-finite equipment status: " + (String)var35.getKey());
              }

              if (!"AttackPower".equals(var35.getKey()) || var30.panelAttackPower() == null) {
                // Items without a dedicated display override (including the real starter weapon)
                // carry their level-scaled primary value in this map, not in baseStatus.
                var6.merge((String)var35.getKey(), db.solo().equipment((String)var35.getKey(),var30.enhanceLevel(),((Float)var35.getValue()).doubleValue()), Double::sum);
              }
            }
          }

          if(available || db.solo().enabled()) {
            var extra=new java.util.HashMap<String,Double>();
            if (available) {
              extra.putAll(org.jfzr.feature.Phase3Gear.bonuses(db,var3.characterId()));
              org.jfzr.feature.SoloGuildProgress.bonuses(db,var3.characterId()).forEach((k,v)->extra.merge(k,v,Double::sum));
            }
            org.jfzr.feature.TitleSelection.bonuses(db,var3.characterId()).forEach((k,v)->extra.merge(k,v,Double::sum));
            org.jfzr.feature.CollectionPassiveService.bonuses(db,resourceRoot,var3.characterId()).forEach((k,v)->extra.merge(k,v,Double::sum));
            for(var e:extra.entrySet()){
              var meta=(Metadata)var5.get(e.getKey());
              if((meta!=null&&meta.numeric())||var20.containsKey(e.getKey())){
                var23.add(e.getKey());var6.merge(e.getKey(),e.getValue(),Double::sum);
              }
            }
          }
          new QuestAuxiliaryDao(this.db).statuses(var3.characterId()).forEach((var1x, var2x) -> var6.merge(var1x, var2x.doubleValue(), Double::sum));
          var21.activeForCharacter(var3.characterId()).statuses().forEach((var1x, var2x) -> var6.merge(var1x, var2x, Double::sum));
          TreeMap var29 = new TreeMap();

          for (Entry var34 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(var6.entrySet())) {
            PlayerStatusCalculator.Metadata var36 = (PlayerStatusCalculator.Metadata)var5.get(var34.getKey());
            if (var36 == null) {
              String var38 = (String)var20.get(var34.getKey());
              if (var38 == null) {
                throw new IllegalStateException("No actor status type: " + (String)var34.getKey());
              }

              var36 = new PlayerStatusCalculator.Metadata(var38, null, null);
            }

            if (var36.numeric()) {
              var29.put((String)var34.getKey(), var36.convert((Double)var34.getValue()));
            }
          }

          String var32 = var4.version() + "|" + var1 + "|" + var2 + "|" + var3.revision() + "|" + var5 + "|" + var29;
          var answer=new PlayerStatusCalculator.Result(var29,digest(var32.getBytes(StandardCharsets.UTF_8)));
          if(rev!=null && rev.equals(org.jfzr.feature.Phase3Gear.revision(db,var3.characterId()))){
            cached.put(var3.characterId(),new Cached(ck,answer));
            if(cached.size()>256)cached.remove(cached.keySet().iterator().next());
          }
          return answer;
        }
      } catch (Exception var18) {
        throw new IllegalStateException("Calculate player status failed for " + var1 + " level " + var2, var18);
      }
    } else {
      throw new IllegalArgumentException("Invalid player status input");
    }
  }

  private PlayerStatusCalculator.Formula loadFormula() throws Exception {
    Path var1 = this.formulaRoot.resolve("PlayerStatus.lua");
    Path var2 = this.formulaRoot.resolve("UpdateStatus.lua");
    String var3 = Files.getLastModifiedTime(var1).toMillis()
      + ":"
      + Files.size(var1)
      + ":"
      + Files.getLastModifiedTime(var2).toMillis()
      + ":"
      + Files.size(var2);
    if (this.formula != null && var3.equals(this.fileStamp)) {
      return this.formula;
    } else {
      byte[] var4 = Files.readAllBytes(var1);
      byte[] var5 = Files.readAllBytes(var2);
      String var6 = stripComments(readScript(var4));
      String var7 = stripComments(readScript(var5));
      TreeMap<String, TreeMap<String, TreeMap<String, Double>>> var8 = new TreeMap<>();
      Matcher var9 = GROWTH.matcher(var6);
      int var10 = 0;

      while (var9.find()) {
        var10++;
        var8.computeIfAbsent(var9.group(1), var0 -> new TreeMap<>())
          .computeIfAbsent(var9.group(2), var0 -> new TreeMap<>())
          .put(var9.group(3), Double.parseDouble(var9.group(4)));
      }

      Matcher var11 = Pattern.compile("\\.(?:Basis|Increment)\\s*=").matcher(var6);
      int var12 = 0;

      while (var11.find()) {
        var12++;
      }

      if (var10 != var12) {
        throw new IllegalStateException("PlayerStatus.lua contains a non-literal growth formula");
      } else {
        TreeMap var13 = new TreeMap();

        for (Entry var15 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(var8.entrySet())) {
          TreeMap var16 = new TreeMap();

          for (Entry var18 : (java.lang.Iterable<Entry>)(java.lang.Iterable<?>)(((Map)var15.getValue()).entrySet())) {
            if (!((Map)var18.getValue()).keySet().containsAll(Set.of("Basis", "Increment"))) {
              throw new IllegalStateException("Incomplete growth definition: " + (String)var15.getKey() + "/" + (String)var18.getKey());
            }

            var16.put(
              (String)var18.getKey(),
              new PlayerStatusCalculator.Growth((Double)((Map)var18.getValue()).get("Basis"), (Double)((Map)var18.getValue()).get("Increment"))
            );
          }

          var13.put((String)var15.getKey(), Map.copyOf(var16));
        }

        TreeMap var22 = new TreeMap();
        HashSet var23 = new HashSet();
        Matcher var24 = Pattern.compile("local\\s+hasFloatStatusList\\s*=\\s*\\{([^}]+)}").matcher(var7);
        if (!var24.find()) {
          throw new IllegalStateException("Missing hasFloatStatusList formula");
        } else {
          Matcher var25 = Pattern.compile("\"([^\"]+)\"").matcher(var24.group(1));

          while (var25.find()) {
            var23.add(var25.group(1));
          }

          for (Map var19 : (java.lang.Iterable<Map>)(java.lang.Iterable<?>)(var13.values())) {
            for (String var21 : (java.lang.Iterable<String>)(java.lang.Iterable<?>)(var19.keySet())) {
              var22.put(var21, "MaxHp".equals(var21) ? "Int64" : (var23.contains(var21) ? "Float" : "Int"));
            }
          }

          Map var27 = literalSetters(functionBody(var7, "CommonStatusInit"), var22);
          Map var28 = literalSetters(functionBody(var7, "CalculatePlayerStatus"), var22);
          String var29 = digest(var4) + ":" + digest(var5);
          this.formula = new PlayerStatusCalculator.Formula(Map.copyOf(var13), Map.copyOf(var27), Map.copyOf(var28), Map.copyOf(var22), var29);
          this.fileStamp = var3;
          return this.formula;
        }
      }
    }
  }

  private static Map<String, Double> literalSetters(String var0, Map<String, String> var1) {
    TreeMap var2 = new TreeMap();
    Matcher var3 = SETTER.matcher(var0);
    int var4 = 0;

    while (var3.find()) {
      var4++;
      var2.put(var3.group(2), Double.parseDouble(var3.group(3)));
      var1.put(var3.group(2), var3.group(1));
    }

    Matcher var5 = Pattern.compile("actor:Set(?:Int64|Int|Float)\\(\\s*\"[^\"]+\"\\s*,").matcher(var0);
    int var6 = 0;

    while (var5.find()) {
      var6++;
    }

    if (var4 != var6) {
      throw new IllegalStateException("Non-literal numeric actor default in UpdateStatus.lua");
    } else {
      return var2;
    }
  }

  private static String functionBody(String var0, String var1) {
    Matcher var2 = Pattern.compile("(?m)^\\s*function\\s+" + Pattern.quote(var1) + "\\s*\\([^)]*\\)").matcher(var0);
    if (!var2.find()) {
      throw new IllegalStateException("Missing formula function: " + var1);
    } else {
      int var3 = var2.end();
      Matcher var4 = Pattern.compile("(?m)^\\s*function\\s+").matcher(var0);
      return var4.find(var3) ? var0.substring(var3, var4.start()) : var0.substring(var3);
    }
  }

  private Map<String, PlayerStatusCalculator.Metadata> readMetadata() throws Exception {
    TreeMap var1 = new TreeMap();

    try (
      Connection var2 = this.db.open();
      PreparedStatement var3 = var2.prepareStatement("SELECT Key,StatusType,Range FROM DefaultStatusData ORDER BY row_id");
      ResultSet var4 = var3.executeQuery();
    ) {
      while (var4.next()) {
        String var5 = var4.getString(3);
        Double var6 = null;
        Double var7 = null;
        if (var5 != null && !var5.isBlank()) {
          Matcher var8 = RANGE.matcher(var5);
          if (!var8.matches()) {
            throw new IllegalStateException("Invalid actor status range: " + var4.getString(1) + "=" + var5);
          }

          var6 = Double.parseDouble(var8.group(1));
          var7 = Double.parseDouble(var8.group(2));
        }

        var1.put(var4.getString(1), new PlayerStatusCalculator.Metadata(var4.getString(2), var6, var7));
      }
    }

    return var1;
  }

  private static boolean numeric(String var0) {
    return var0 != null && (var0.equalsIgnoreCase("Float") || var0.equalsIgnoreCase("Int") || var0.equalsIgnoreCase("Int64"));
  }

  private static String readScript(byte[] var0) {
    if (var0.length >= 2 && (var0[0] & 255) == 255 && (var0[1] & 255) == 254) {
      return new String(var0, 2, var0.length - 2, StandardCharsets.UTF_16LE);
    } else {
      return var0.length >= 2 && (var0[0] & 255) == 254 && (var0[1] & 255) == 255
        ? new String(var0, 2, var0.length - 2, StandardCharsets.UTF_16BE)
        : new String(var0, StandardCharsets.ISO_8859_1);
    }
  }

  private static String stripComments(String string) {
        StringBuilder stringBuilder = new StringBuilder(string.length());
        int n = 0;
        char c = '\u0000';
        while (n < string.length()) {
            char c2 = string.charAt(n);
            if (c != '\u0000') {
                stringBuilder.append(c2);
                ++n;
                if (c2 == '\\' && n < string.length()) {
                    stringBuilder.append(string.charAt(n++));
                    continue;
                }
                if (c2 != c) continue;
                c = '\u0000';
                continue;
            }
            if (c2 == '\'' || c2 == '\"') {
                c = c2;
                stringBuilder.append(c2);
                ++n;
                continue;
            }
            if (c2 == '-' && n + 1 < string.length() && string.charAt(n + 1) == '-') {
                int n2 = n + 2;
                if (n2 < string.length() && string.charAt(n2) == '[') {
                    int n3;
                    for (n3 = n2 + 1; n3 < string.length() && string.charAt(n3) == '='; ++n3) {
                    }
                    if (n3 < string.length() && string.charAt(n3) == '[') {
                        String string2 = "]" + string.substring(n2 + 1, n3) + "]";
                        int n4 = string.indexOf(string2, n3 + 1);
                        if (n4 < 0) {
                            throw new IllegalStateException("Unterminated Lua block comment");
                        }
                        for (int i = n; i < n4 + string2.length(); ++i) {
                            stringBuilder.append(string.charAt(i) == '\n' ? (char)'\n' : ' ');
                        }
                        n = n4 + string2.length();
                        continue;
                    }
                }
                while (n < string.length() && string.charAt(n) != '\n') {
                    stringBuilder.append(' ');
                    ++n;
                }
                continue;
            }
            stringBuilder.append(c2);
            ++n;
        }
        return stringBuilder.toString();
    }

    private static String digest(byte[] var0) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(var0));
  }

  private static record Formula(
    Map<String, Map<String, PlayerStatusCalculator.Growth>> classes,
    Map<String, Double> commonDefaults,
    Map<String, Double> playerDefaults,
    Map<String, String> types,
    String version
  ) {
  }

  private static record Growth(double basis, double increment) {
  }

  private static record Metadata(String type, Double min, Double max) {
    boolean numeric() {
      return PlayerStatusCalculator.numeric(this.type);
    }

    double convert(double var1) {
      if (!Double.isFinite(var1)) {
        throw new IllegalArgumentException("Non-finite actor status");
      } else {
        if (this.min != null) {
          var1 = Math.max(this.min, var1);
        }

        if (this.max != null) {
          var1 = Math.min(this.max, var1);
        }

        if ("Int64".equalsIgnoreCase(this.type)) {
          return (double)((long)var1);
        } else {
          return "Int".equalsIgnoreCase(this.type) ? (double)((int)var1) : var1;
        }
      }
    }
  }

  public static record Result(Map<String, Double> values, String revision) {
    public Result(Map<String, Double> values, String revision) {
      values = Collections.unmodifiableMap(new LinkedHashMap(values));
      this.values = values;
      this.revision = revision;
    }
  }
}
