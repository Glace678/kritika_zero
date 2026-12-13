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
  private static volatile String RES_ROOT =
      org.jfzr.config.ServerConfig.load().effectiveResourceRoot();
  private static final Map<String, List<WaveSpawner.WaveGroup>> CACHE = new LinkedHashMap<>();

  public static synchronized void bindResourceRoot(String root) {
    String normalized = Path.of(root).toAbsolutePath().normalize().toString();
    if (!normalized.equals(RES_ROOT)) {
      RES_ROOT = normalized;
      CACHE.clear();
    }
  }

  private WaveSpawner() {}

  public static synchronized List<WaveSpawner.WaveGroup> groups(
      String groupsKey, String inputTriggeredIndex) {
    String text = groupsKey + "/" + inputTriggeredIndex;
    if (CACHE.containsKey(text)) {
      return CACHE.get(text);
    } else {
      List currentEntries = parse(groupsKey, inputTriggeredIndex);
      CACHE.put(text, currentEntries);
      return currentEntries;
    }
  }

  private static List<WaveSpawner.WaveGroup> parse(String parseKey, String inputTriggeredIndex) {
    ArrayList currentEntries = new ArrayList();

    try {
      Matcher matcher = Pattern.compile("^(Ep[0-9]{2})(Stage[0-9][0-9A-Z])$").matcher(parseKey);
      if (!matcher.matches()) {
        log.warn("[wave] \u65e0\u6cd5\u4ece {} \u63a8\u51fa\u5730\u56fe\u8def\u5f84", parseKey);
        return currentEntries;
      }

      Path path =
          Path.of(
              RES_ROOT, "Common", "Database", "Stage", matcher.group(1), matcher.group(2) + ".xml");
      if (!Files.isRegularFile(path)) {
        log.warn("[wave] \u5730\u56fe XML \u4e0d\u5b58\u5728: {}", path);
        return currentEntries;
      }

      byte[] allBytes = Files.readAllBytes(path);
      String text =
          allBytes.length >= 2 && (allBytes[0] & 255) == 255 && (allBytes[1] & 255) == 254
              ? new String(allBytes, StandardCharsets.UTF_16LE)
              : new String(allBytes, StandardCharsets.UTF_8);
      int indexOf = text.indexOf("<Id type=\"wstring\" value=\"" + inputTriggeredIndex + "\"");
      if (indexOf < 0) {
        log.warn("[wave] XML \u4e2d\u627e\u4e0d\u5230\u6247\u533a {}", inputTriggeredIndex);
        return currentEntries;
      }

      int currentIndexOf = text.indexOf("<Id type=\"wstring\" value=\"Sector", indexOf + 10);
      String currentText =
          text.substring(indexOf, currentIndexOf > indexOf ? currentIndexOf : text.length());
      int localIndexOf = currentText.indexOf("<AdditionalNpcPopInfos");
      if (localIndexOf < 0) {
        log.info("[wave] {} / {} \u65e0\u9644\u52a0\u7ec4", parseKey, inputTriggeredIndex);
        return currentEntries;
      }

      int indexOf2 = currentText.indexOf("</AdditionalNpcPopInfos>", localIndexOf);
      String localText =
          currentText.substring(
              localIndexOf, indexOf2 > localIndexOf ? indexOf2 + 25 : currentText.length());
      parseAdditionalGroups(parseKey, inputTriggeredIndex, localText, currentEntries);
    } catch (Exception failure) {
      log.warn(
          "[wave] \u89e3\u6790 {} / {} \u5931\u8d25: {}",
          new Object[] {parseKey, inputTriggeredIndex, failure.toString()});
    }

    return currentEntries;
  }

  private static void parseAdditionalGroups(
      String parseKey,
      String inputTriggeredIndex,
      String localText,
      List<WaveGroup> currentEntries) {
    ArrayList localEntries = new ArrayList();
    int number = 0;

    while ((number =
            localText.indexOf(
                "<item type=\"Apple::Sdb::SectorInfo::AdditionalNpcPopInfo\">", number))
        >= 0) {
      localEntries.add(number);
      number += "<item type=\"Apple::Sdb::SectorInfo::AdditionalNpcPopInfo\">".length();
    }

    localEntries.add(localText.length());

    for (int index = 0; index + 1 < localEntries.size(); index++) {
      String text2 =
          localText.substring(
              (Integer) localEntries.get(index), (Integer) localEntries.get(index + 1));
      WaveGroup waveGroup = parseWaveGroup(index, text2);
      if (!waveGroup.pools.isEmpty()) {
        currentEntries.add(waveGroup);
      }

      log.info(
          "[wave] {} / {} \u7ec4{}: Count={} Interval={}s \u89e6\u53d1'{}' \u6c60\u6570={}"
              + " \u603b\u6570={}",
          new Object[] {
            parseKey,
            inputTriggeredIndex,
            index,
            waveGroup.repeatCount,
            waveGroup.interval,
            waveGroup.destroyedNpcId,
            waveGroup.pools.size(),
            waveGroup.pools.stream().mapToInt(List::size).sum()
          });
    }
  }

  private static WaveGroup parseWaveGroup(int index, String text2) {
    int currentIntOf = intOf(text2, "<Count type=\"int\" value=\"(-?\\d+)\"");
    double currentDblOf = dblOf(text2, "<Interval type=\"float\" value=\"([-0-9.]+)\"");
    String currentStrOf = strOf(text2, "<DestroyedNpcId type=\"wstring\" value=\"([^\"]*)\"");
    WaveSpawner.WaveGroup waveGroup =
        new WaveSpawner.WaveGroup(index, currentIntOf, currentDblOf, currentStrOf);
    ArrayList entries2 = new ArrayList();
    int currentNumber = 0;

    while ((currentNumber =
            text2.indexOf(
                "<item type=\"Apple::Sdb::SectorInfo::AdditionalNpcPopInfo::PopGroupInfo\">",
                currentNumber))
        >= 0) {
      entries2.add(currentNumber);
      currentNumber +=
          "<item type=\"Apple::Sdb::SectorInfo::AdditionalNpcPopInfo::PopGroupInfo\">".length();
    }

    entries2.add(text2.length());

    for (int currentIndex = 0; currentIndex + 1 < entries2.size(); currentIndex++) {
      String text3 =
          text2.substring(
              (Integer) entries2.get(currentIndex), (Integer) entries2.get(currentIndex + 1));
      double localDblOf = dblOf(text3, "<RateValue type=\"float\" value=\"([-0-9.]+)\"");
      List entries3 = entries(text3, localDblOf);
      if (!entries3.isEmpty()) {
        waveGroup.pools.add(entries3);
      }
    }

    return waveGroup;
  }

  private static List<WaveSpawner.WaveNpc> entries(String entriesKey, double inputTriggeredIndex) {
    ArrayList currentEntries = new ArrayList();
    Matcher matcher =
        Pattern.compile(
                "<Position type=\"float2\""
                    + " value=\"\\(([-0-9.]+),([-0-9.]+)\\)\"\\s*/>\\s*<Direction type=\"float3\""
                    + " value=\"\\(([-0-9.]+),([-0-9.]+),([-0-9.]+)\\)\"\\s*/>\\s*<NpcId"
                    + " type=\"wstring\" value=\"([^\"]+)\"\\s*/>\\s*(?:<DefaultActionId"
                    + " type=\"wstring\" value=\"([^\"]*)\"\\s*/>)?")
            .matcher(entriesKey);

    while (matcher.find()) {
      String group = matcher.group(6);
      String currentGroup = matcher.group(7) == null ? "" : matcher.group(7);
      float[] floatArray = scaleOf(group);
      long currentHpOf = hpOf(group);
      currentEntries.add(
          new WaveSpawner.WaveNpc(
              group,
              Float.parseFloat(matcher.group(1)),
              Float.parseFloat(matcher.group(2)),
              Float.parseFloat(matcher.group(3)),
              Float.parseFloat(matcher.group(4)),
              Float.parseFloat(matcher.group(5)),
              inputTriggeredIndex,
              currentGroup,
              floatArray[0],
              floatArray[1],
              floatArray[2],
              currentHpOf));
    }

    return currentEntries;
  }

  private static int intOf(String intOfKey, String inputTriggeredIndex) {
    Matcher matcher = Pattern.compile(inputTriggeredIndex).matcher(intOfKey);
    return matcher.find() ? Integer.parseInt(matcher.group(1)) : -1;
  }

  private static double dblOf(String dblOfKey, String inputTriggeredIndex) {
    Matcher matcher = Pattern.compile(inputTriggeredIndex).matcher(dblOfKey);
    return matcher.find() ? Double.parseDouble(matcher.group(1)) : 0.0;
  }

  private static String strOf(String strOfKey, String inputTriggeredIndex) {
    Matcher matcher = Pattern.compile(inputTriggeredIndex).matcher(strOfKey);
    return matcher.find() ? matcher.group(1) : "";
  }

  /** Direct scalar XML fields of the identified definition, shared with the clear classifier. */
  public static String npcSeg(String id) {
    return NpcXmlCatalog.segment(RES_ROOT, id);
  }

  public static float[] scaleOf(String scaleOfKey) {
    String currentNpcSeg = npcSeg(scaleOfKey);
    if (currentNpcSeg == null) {
      return new float[] {1.0F, 1.0F, 1.0F};
    } else {
      Matcher matcher =
          Pattern.compile(
                  "<Scale type=\"float3\" value=\"\\(\\s*([-0-9.]+)\\s*,\\s*"
                      + "([-0-9.]+)\\s*,\\s*([-0-9.]+)\\s*\\)\"")
              .matcher(currentNpcSeg);
      return matcher.find()
          ? new float[] {
            Float.parseFloat(matcher.group(1)),
            Float.parseFloat(matcher.group(2)),
            Float.parseFloat(matcher.group(3))
          }
          : new float[] {1.0F, 1.0F, 1.0F};
    }
  }

  public static long hpOf(String hpOfKey) {
    String currentNpcSeg = npcSeg(hpOfKey);
    if (currentNpcSeg != null) {
      for (String text : new String[] {"MaxHp", "MaxHP", "Hp"}) {
        Matcher matcher =
            Pattern.compile("<" + text + " type=\"(?:float|int|uint32|int64)\" value=\"([0-9.]+)\"")
                .matcher(currentNpcSeg);
        if (matcher.find()) {
          return (long) Double.parseDouble(matcher.group(1));
        }
      }
    }

    return hpOfKey == null || !hpOfKey.startsWith("Goblin") && !hpOfKey.startsWith("BigHugeTroll")
        ? 270L
        : Long.getLong("jfzr.waveBossHp", 11076L);
  }

  public static byte[] buildCreateNpc(
      String createNpcKey,
      String inputTriggeredIndex,
      int inputRepeatCount,
      int inputInterval,
      float inputDx,
      float inputDestroyedNpcId,
      float inputDz,
      float inputRate,
      float amount,
      long createNpcId,
      float inputSy,
      float inputSz,
      float inputHp) {
    return NpcSpawnCodec.encode(
        NpcSpawnCodec.wave(
            createNpcKey,
            inputTriggeredIndex,
            inputRepeatCount,
            inputInterval,
            inputDx,
            inputDestroyedNpcId,
            inputDz,
            inputRate,
            amount,
            createNpcId,
            inputSy,
            inputSz,
            inputHp));
  }

  public static byte[] buildCreateNpc(
      WaveSpawner.WaveNpc waveNpc, int inputTriggeredIndex, int inputRepeatCount) {
    return buildCreateNpc(
        waveNpc.npcId,
        waveNpc.action,
        inputTriggeredIndex,
        inputRepeatCount,
        waveNpc.x,
        waveNpc.z,
        waveNpc.dx,
        waveNpc.dy,
        waveNpc.dz,
        waveNpc.hp,
        waveNpc.sx,
        waveNpc.sy,
        waveNpc.sz);
  }

  public static final class WaveGroup {
    public final int triggeredIndex;
    public final int repeatCount;
    public final double interval;
    public final String destroyedNpcId;
    public final List<List<WaveSpawner.WaveNpc>> pools = new ArrayList<>();

    public WaveGroup(
        int inputTriggeredIndex,
        int inputRepeatCount,
        double inputInterval,
        String inputDestroyedNpcId) {
      this.triggeredIndex = inputTriggeredIndex;
      this.repeatCount = inputRepeatCount;
      this.interval = inputInterval;
      this.destroyedNpcId = inputDestroyedNpcId;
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
        String inputNpcId,
        float entryValue,
        float inputEntryValue,
        float inputDx,
        float inputDy,
        float inputDz,
        double inputRate,
        String text,
        float inputSx,
        float inputSy,
        float inputSz,
        long inputHp) {
      this.npcId = inputNpcId;
      this.x = entryValue;
      this.z = inputEntryValue;
      this.dx = inputDx;
      this.dy = inputDy;
      this.dz = inputDz;
      this.rate = inputRate;
      this.action = text == null ? "" : text;
      this.sx = inputSx;
      this.sy = inputSy;
      this.sz = inputSz;
      this.hp = inputHp;
    }

    @Override
    public String toString() {
      return this.npcId
          + "@("
          + this.x
          + ","
          + this.z
          + ")dir("
          + this.dx
          + ","
          + this.dy
          + ","
          + this.dz
          + ")r="
          + this.rate;
    }
  }
}
