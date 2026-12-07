package org.jfzr.protocol;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

public final class WaveSpawner {
  private static final Logger log = LoggerFactory.getLogger(WaveSpawner.class);
  private static volatile String RES_ROOT = org.jfzr.config.ServerConfig.load().effectiveResourceRoot();
  private static final Map<String, List<WaveSpawner.WaveGroup>> CACHE = new LinkedHashMap<>();
  private static volatile String NPC_XML;
  private static final Object NPC_LOCK = new Object();

  public static synchronized void bindResourceRoot(String root) {
    String normalized = Path.of(root).toAbsolutePath().normalize().toString();
    if (!normalized.equals(RES_ROOT)) {
      RES_ROOT = normalized;
      CACHE.clear(); synchronized (NPC_LOCK) { NPC_XML = null; }
    }
  }

  private WaveSpawner() {
  }

  public static synchronized List<WaveSpawner.WaveGroup> groups(String var0, String var1) {
    String var2 = var0 + "/" + var1;
    if (CACHE.containsKey(var2)) {
      return CACHE.get(var2);
    } else {
      List var3 = parse(var0, var1);
      CACHE.put(var2, var3);
      return var3;
    }
  }

  private static List<WaveSpawner.WaveGroup> parse(String var0, String var1) {
    ArrayList var2 = new ArrayList();

    try {
      Matcher var3 = Pattern.compile("^(Ep[0-9]{2})(Stage[0-9][0-9A-Z])$").matcher(var0);
      if (!var3.matches()) {
        log.warn("[wave] \u65e0\u6cd5\u4ece {} \u63a8\u51fa\u5730\u56fe\u8def\u5f84", var0);
        return var2;
      }

      Path var4 = Path.of(RES_ROOT, "Common", "Database", "Stage", var3.group(1), var3.group(2) + ".xml");
      if (!Files.isRegularFile(var4)) {
        log.warn("[wave] \u5730\u56fe XML \u4e0d\u5b58\u5728: {}", var4);
        return var2;
      }

      byte[] var5 = Files.readAllBytes(var4);
      String var6 = var5.length >= 2 && (var5[0] & 255) == 255 && (var5[1] & 255) == 254
        ? new String(var5, StandardCharsets.UTF_16LE)
        : new String(var5, StandardCharsets.UTF_8);
      int var7 = var6.indexOf("<Id type=\"wstring\" value=\"" + var1 + "\"");
      if (var7 < 0) {
        log.warn("[wave] XML \u4e2d\u627e\u4e0d\u5230\u6247\u533a {}", var1);
        return var2;
      }

      int var8 = var6.indexOf("<Id type=\"wstring\" value=\"Sector", var7 + 10);
      String var9 = var6.substring(var7, var8 > var7 ? var8 : var6.length());
      int var10 = var9.indexOf("<AdditionalNpcPopInfos");
      if (var10 < 0) {
        log.info("[wave] {} / {} \u65e0\u9644\u52a0\u7ec4", var0, var1);
        return var2;
      }

      int var11 = var9.indexOf("</AdditionalNpcPopInfos>", var10);
      String var12 = var9.substring(var10, var11 > var10 ? var11 + 25 : var9.length());
      ArrayList var13 = new ArrayList();
      int var14 = 0;

      while ((var14 = var12.indexOf("<item type=\"Apple::Sdb::SectorInfo::AdditionalNpcPopInfo\">", var14)) >= 0) {
        var13.add(var14);
        var14 += "<item type=\"Apple::Sdb::SectorInfo::AdditionalNpcPopInfo\">".length();
      }

      var13.add(var12.length());

      for (int var15 = 0; var15 + 1 < var13.size(); var15++) {
        String var16 = var12.substring((Integer)var13.get(var15), (Integer)var13.get(var15 + 1));
        int var17 = intOf(var16, "<Count type=\"int\" value=\"(-?\\d+)\"");
        double var18 = dblOf(var16, "<Interval type=\"float\" value=\"([-0-9.]+)\"");
        String var20 = strOf(var16, "<DestroyedNpcId type=\"wstring\" value=\"([^\"]*)\"");
        WaveSpawner.WaveGroup var21 = new WaveSpawner.WaveGroup(var15, var17, var18, var20);
        ArrayList var22 = new ArrayList();
        int var23 = 0;

        while ((var23 = var16.indexOf("<item type=\"Apple::Sdb::SectorInfo::AdditionalNpcPopInfo::PopGroupInfo\">", var23)) >= 0) {
          var22.add(var23);
          var23 += "<item type=\"Apple::Sdb::SectorInfo::AdditionalNpcPopInfo::PopGroupInfo\">".length();
        }

        var22.add(var16.length());

        for (int var24 = 0; var24 + 1 < var22.size(); var24++) {
          String var25 = var16.substring((Integer)var22.get(var24), (Integer)var22.get(var24 + 1));
          double var26 = dblOf(var25, "<RateValue type=\"float\" value=\"([-0-9.]+)\"");
          List var28 = entries(var25, var26);
          if (!var28.isEmpty()) {
            var21.pools.add(var28);
          }
        }

        if (!var21.pools.isEmpty()) {
          var2.add(var21);
        }

        log.info(
          "[wave] {} / {} \u7ec4{}: Count={} Interval={}s \u89e6\u53d1'{}' \u6c60\u6570={} \u603b\u6570={}",
          new Object[]{var0, var1, var15, var17, var18, var20, var21.pools.size(), var21.pools.stream().mapToInt(List::size).sum()}
        );
      }
    } catch (Exception var29) {
      log.warn("[wave] \u89e3\u6790 {} / {} \u5931\u8d25: {}", new Object[]{var0, var1, var29.toString()});
    }

    return var2;
  }

  private static List<WaveSpawner.WaveNpc> entries(String var0, double var1) {
    ArrayList var3 = new ArrayList();
    Matcher var4 = Pattern.compile(
        "<Position type=\"float2\" value=\"\\(([-0-9.]+),([-0-9.]+)\\)\"\\s*/>\\s*<Direction type=\"float3\" value=\"\\(([-0-9.]+),([-0-9.]+),([-0-9.]+)\\)\"\\s*/>\\s*<NpcId type=\"wstring\" value=\"([^\"]+)\"\\s*/>\\s*(?:<DefaultActionId type=\"wstring\" value=\"([^\"]*)\"\\s*/>)?"
      )
      .matcher(var0);

    while (var4.find()) {
      String var5 = var4.group(6);
      String var6 = var4.group(7) == null ? "" : var4.group(7);
      float[] var7 = scaleOf(var5);
      long var8 = hpOf(var5);
      var3.add(
        new WaveSpawner.WaveNpc(
          var5,
          Float.parseFloat(var4.group(1)),
          Float.parseFloat(var4.group(2)),
          Float.parseFloat(var4.group(3)),
          Float.parseFloat(var4.group(4)),
          Float.parseFloat(var4.group(5)),
          var1,
          var6,
          var7[0],
          var7[1],
          var7[2],
          var8
        )
      );
    }

    return var3;
  }

  private static int intOf(String var0, String var1) {
    Matcher var2 = Pattern.compile(var1).matcher(var0);
    return var2.find() ? Integer.parseInt(var2.group(1)) : -1;
  }

  private static double dblOf(String var0, String var1) {
    Matcher var2 = Pattern.compile(var1).matcher(var0);
    return var2.find() ? Double.parseDouble(var2.group(1)) : 0.0;
  }

  private static String strOf(String var0, String var1) {
    Matcher var2 = Pattern.compile(var1).matcher(var0);
    return var2.find() ? var2.group(1) : "";
  }

  private static String npcXml() {
    String var0 = NPC_XML;
    if (var0 != null) {
      return var0;
    } else {
      synchronized (NPC_LOCK) {
        if (NPC_XML == null) {
          StringBuilder var2 = new StringBuilder();
          String var3 = RES_ROOT;
          Path var4 = Path.of(var3, "Common", "Database", "NpcList");
          if (Files.isDirectory(var4)) {
            try (Stream<Path> var5 = Files.walk(var4)) {
              for (Path var7 : (java.lang.Iterable<Path>)(java.lang.Iterable<?>)(var5.filter(var0x -> Files.isRegularFile(var0x)).toList())) {
                if (var7.toString().toLowerCase().endsWith(".xml")) {
                  byte[] var8 = Files.readAllBytes(var7);
                  var2.append(
                    var8.length >= 2 && (var8[0] & 255) == 255 && (var8[1] & 255) == 254
                      ? new String(var8, StandardCharsets.UTF_16LE)
                      : new String(var8, StandardCharsets.UTF_8)
                  );
                }
              }
            } catch (Exception var12) {
              log.warn("[wave] \u88c5\u8f7d Npc SDB \u5931\u8d25: {}", var12.toString());
            }
          }

          NPC_XML = var2.toString();
          log.info("[wave] Npc SDB \u5df2\u88c5\u8f7d\uff08{} \u5b57\u7b26\uff09", NPC_XML.length());
        }

        return NPC_XML;
      }
    }
  }

  public static String npcSeg(String var0) {
    String var1 = npcXml();
    int var2 = var1.indexOf("value=\"" + var0 + "\"");
    if (var2 < 0) {
      return null;
    } else {
      int var3 = var1.indexOf("</item>", var2);
      return var1.substring(var2, var3 > var2 ? var3 : Math.min(var1.length(), var2 + 4000));
    }
  }

  public static float[] scaleOf(String var0) {
    String var1 = npcSeg(var0);
    if (var1 == null) {
      return new float[]{1.0F, 1.0F, 1.0F};
    } else {
      Matcher var2 = Pattern.compile("<Scale type=\"float3\" value=\"\\(\\s*([-0-9.]+)\\s*,\\s*([-0-9.]+)\\s*,\\s*([-0-9.]+)\\s*\\)\"").matcher(var1);
      return var2.find()
        ? new float[]{Float.parseFloat(var2.group(1)), Float.parseFloat(var2.group(2)), Float.parseFloat(var2.group(3))}
        : new float[]{1.0F, 1.0F, 1.0F};
    }
  }

  public static long hpOf(String var0) {
    String var1 = npcSeg(var0);
    if (var1 != null) {
      for (String var5 : new String[]{"MaxHp", "MaxHP", "Hp"}) {
        Matcher var6 = Pattern.compile("<" + var5 + " type=\"(?:float|int|uint32|int64)\" value=\"([0-9.]+)\"").matcher(var1);
        if (var6.find()) {
          return (long)Double.parseDouble(var6.group(1));
        }
      }
    }

    return var0 == null || !var0.startsWith("Goblin") && !var0.startsWith("BigHugeTroll") ? 270L : Long.getLong("jfzr.waveBossHp", 11076L);
  }

  public static byte[] buildCreateNpc(
    String var0, String var1, int var2, int var3, float var4, float var5, float var6, float var7, float var8, long var9, float var11, float var12, float var13
  ) {
    return NpcSpawnCodec.encode(NpcSpawnCodec.wave(var0, var1, var2, var3, var4, var5, var6, var7, var8, var9, var11, var12, var13));
  }

  public static byte[] buildCreateNpc(WaveSpawner.WaveNpc var0, int var1, int var2) {
    return buildCreateNpc(var0.npcId, var0.action, var1, var2, var0.x, var0.z, var0.dx, var0.dy, var0.dz, var0.hp, var0.sx, var0.sy, var0.sz);
  }

  public static final class WaveGroup {
    public final int triggeredIndex;
    public final int repeatCount;
    public final double interval;
    public final String destroyedNpcId;
    public final List<List<WaveSpawner.WaveNpc>> pools = new ArrayList<>();

    public WaveGroup(int var1, int var2, double var3, String var5) {
      this.triggeredIndex = var1;
      this.repeatCount = var2;
      this.interval = var3;
      this.destroyedNpcId = var5;
    }

    public boolean hasWeights() {
      return this.pools.size() > 1;
    }
  }

  public static final class WaveNpc {
    public final String npcId;
    public final float x;
    public final float z;
    public final float dx;
    public final float dy;
    public final float dz;
    public final double rate;
    public final String action;
    public final float sx;
    public final float sy;
    public final float sz;
    public final long hp;

    public WaveNpc(
      String var1, float var2, float var3, float var4, float var5, float var6, double var7, String var9, float var10, float var11, float var12, long var13
    ) {
      this.npcId = var1;
      this.x = var2;
      this.z = var3;
      this.dx = var4;
      this.dy = var5;
      this.dz = var6;
      this.rate = var7;
      this.action = var9 == null ? "" : var9;
      this.sx = var10;
      this.sy = var11;
      this.sz = var12;
      this.hp = var13;
    }

    @Override
    public String toString() {
      return this.npcId + "@(" + this.x + "," + this.z + ")dir(" + this.dx + "," + this.dy + "," + this.dz + ")r=" + this.rate;
    }
  }
}
