// 【模块职责】按 DBList 原位登记加载五区远征时长、魅力阈值、奖励权重与领取凭证配置。
// 【上下游】默认自动发现合法资源目录并校验原版结构，也支持显式 SHA-256 摘要锁定或 off 回退占位。
// 【不变量】分钟换秒只做一次；保留原版微小权重舍入与缺省布尔，不推断 RNG 或角色魅力。
// 【修改指南】不可把占位金币或代币写入本目录；改计时只影响新建和续派，不追改已存截止时间。
package org.jfzr.feature;

import static org.jfzr.feature.StockLifeXml.*;

import java.math.BigDecimal;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.w3c.dom.Element;

public final class StockPetExpeditions {
  public static final String CLOCK = "kritika.phase18.petClockDigests";
  private static final long MAX_AUTO_SOURCE_BYTES = 512_000L;

  public record Area(
      int id, int durationMinutes, int needCharm, String rewardTable, String nameKey) {
    public long seconds() {
      return Math.multiplyExact(60L, durationMinutes);
    }
  }

  public record Reward(
      String item, int quantity, BigDecimal weight, Boolean special, Boolean shown) {}

  public record Catalog(
      Map<Integer, Area> areas,
      Map<String, List<Reward>> rewards,
      String specialClaimItem,
      Map<String, Integer> claimCosts,
      int repeatFactor) {
    public Area area(int id) {
      Area area = areas.get(id);
      if (area == null) {
        throw new IllegalArgumentException("unknown registered expedition area");
      }
      return area;
    }

    public boolean hasArea(int id) {
      return areas.containsKey(id);
    }

    public boolean meetsCharm(int areaId, int petCharm) {
      return petCharm >= area(areaId).needCharm();
    }

    public void requireCharm(int areaId, int petCharm) {
      if (!meetsCharm(areaId, petCharm)) {
        throw new IllegalArgumentException("pet charm below area requirement");
      }
    }

    public List<Reward> rewardsForArea(int areaId) {
      List<Reward> table = rewards.get(area(areaId).rewardTable());
      if (table == null) {
        throw new IllegalArgumentException("unknown expedition reward table");
      }
      return table;
    }

    public int specialClaimCost(String grade) {
      Integer cost = claimCosts.get(grade);
      if (cost == null) {
        throw new IllegalArgumentException("unknown special claim grade");
      }
      return cost;
    }

    public boolean canRepeat(int completedRepeats) {
      return completedRepeats >= 0 && completedRepeats < repeatFactor;
    }
  }

  private record Cache(Path root, String key, Catalog value) {}

  private static Cache current;

  private StockPetExpeditions() {}

  private static boolean isDisabledToken(String value) {
    return "off".equalsIgnoreCase(value) || "legacy".equalsIgnoreCase(value);
  }

  private static String sha256File(Path file) throws Exception {
    if (Files.isSymbolicLink(file)
        || !Files.isRegularFile(file)
        || Files.size(file) > MAX_AUTO_SOURCE_BYTES) {
      throw new IllegalArgumentException("expected small authorized life/DBList source");
    }
    byte[] raw = Files.readAllBytes(file);
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(raw));
  }

  private static Catalog selectExplicit(Path base, String hashes) {
    String key = "explicit:" + hashes;
    if (current != null && current.root.equals(base) && current.key.equals(key)) {
      return current.value;
    }
    String[] pair = hashes.split(":", -1);
    if (pair.length != 2) {
      throw new IllegalArgumentException("provide registry:expedition SHA-256 pair");
    }
    try {
      Catalog value = load(base, pair[0], pair[1]);
      current = new Cache(base, key, value);
      return value;
    } catch (Exception failure) {
      throw new IllegalArgumentException(
          "Could not activate explicit original expedition clock", failure);
    }
  }

  private static Catalog selectAuto(Path base) {
    Path database = base.resolve("Common/Database");
    Path regFile = database.resolve(REG);
    Path petFile = database.resolve(PET);
    if (!Files.exists(regFile, LinkOption.NOFOLLOW_LINKS)
        || !Files.exists(petFile, LinkOption.NOFOLLOW_LINKS)) {
      return null;
    }
    try {
      String key =
          "auto:"
              + Files.getLastModifiedTime(regFile, LinkOption.NOFOLLOW_LINKS).toMillis()
              + ":"
              + Files.size(regFile)
              + ":"
              + Files.getLastModifiedTime(petFile, LinkOption.NOFOLLOW_LINKS).toMillis()
              + ":"
              + Files.size(petFile);
      if (current != null && current.root.equals(base) && current.key.equals(key)) {
        return current.value;
      }
      Catalog value = loadAuto(base);
      current = new Cache(base, key, value);
      return value;
    } catch (Exception failure) {
      throw new IllegalArgumentException(
          "Could not auto-activate original expedition catalog", failure);
    }
  }

  static synchronized Catalog selected(String root) {
    String hashes = System.getProperty(CLOCK, "").strip();
    if (!hashes.isEmpty()) {
      if (isDisabledToken(hashes)) {
        return null;
      }
      return selectExplicit(Path.of(root).toAbsolutePath().normalize(), hashes);
    }
    if (root == null || root.isBlank()) {
      return null;
    }
    return selectAuto(Path.of(root).toAbsolutePath().normalize());
  }

  public static Catalog loadAuto(Path resources) throws Exception {
    Path database = resources.resolve("Common/Database");
    String regHash = sha256File(database.resolve(REG));
    String petHash = sha256File(database.resolve(PET));
    return load(resources, regHash, petHash);
  }

  public static Catalog load(Path resources, String registryHash, String petHash) throws Exception {
    Path database = resources.resolve("Common/Database");
    Element registry = read(database, REG, registryHash);
    Element link = child(child(registry, "DatabaseList"), "PetExplorationInfoPath");
    if (!"resource".equals(link.getAttribute("type"))
        || !"/Database/PetExplorationInfo.xml".equals(link.getAttribute("value"))) {
      throw new IllegalArgumentException("canonical DBList registration missing");
    }
    Element rules = child(read(database, PET, petHash), "PetExplorationInfo");
    if (!"Apple::Sdb::PetExplorationInfo".equals(rules.getAttribute("type"))) {
      throw new IllegalArgumentException("unexpected native expedition type");
    }
    Map<String, List<Reward>> rewards = rewardTables(child(rules, "RewardTable"));
    Map<Integer, Area> areas = areas(child(rules, "Areas"), rewards);
    if (areas.isEmpty()) {
      throw new IllegalArgumentException("expedition catalog has no areas");
    }
    int repeatFactor = integer(rules, "RepeatFactor");
    if (repeatFactor < 0) {
      throw new IllegalArgumentException("invalid repeat factor");
    }
    String specialClaimItem = field(rules, "ReceiveSpecialRewardNeedItem");
    if (specialClaimItem.isBlank()) {
      throw new IllegalArgumentException("missing special claim item");
    }
    return new Catalog(
        Map.copyOf(areas),
        Map.copyOf(rewards),
        specialClaimItem,
        costs(child(rules, "ReceiveSpecialRewardNeedItemCount")),
        repeatFactor);
  }

  private static int integer(Element e, String name) {
    return Integer.parseInt(field(e, name));
  }

  private static Map<String, Integer> costs(Element rows) {
    Map<String, Integer> result = new LinkedHashMap<>();
    for (Element r : children(rows, "item")) {
      String grade = field(r, "key");
      int cost = integer(r, "value");
      if (grade.isBlank() || cost < 0) {
        throw new IllegalArgumentException("invalid special claim cost");
      }
      if (result.put(grade, cost) != null) {
        throw new IllegalArgumentException("duplicate grade cost");
      }
    }
    return Map.copyOf(result);
  }

  private static Map<Integer, Area> areas(Element rows, Map<String, List<Reward>> rewards) {
    Map<Integer, Area> result = new LinkedHashMap<>();
    for (Element pair : children(rows, "item")) {
      int id = integer(pair, "key");
      Element r = child(pair, "value");
      if (!minuteUnit(child(r, "Duration"))) {
        throw new IllegalArgumentException("native duration unit not established");
      }
      Area area =
          new Area(
              id,
              integer(r, "Duration"),
              integer(r, "NeedCharm"),
              field(r, "RewardTableId"),
              field(r, "Name"));
      if (area.durationMinutes <= 0 || area.needCharm < 0) {
        throw new IllegalArgumentException("invalid area parameters for area " + id);
      }
      List<Reward> areaRewards = rewards.get(area.rewardTable);
      if (areaRewards == null || result.put(id, area) != null) {
        throw new IllegalArgumentException("invalid native area/reward linkage");
      }
      if (areaRewards.isEmpty()) {
        throw new IllegalArgumentException("empty reward table for area " + id);
      }
    }
    return result;
  }

  private static Boolean flag(Element r, String key) {
    List<Element> entries = children(r, key);
    if (entries.isEmpty()) {
      return null;
    }
    String value = field(r, key);
    if (!"true".equals(value) && !"false".equals(value)) {
      throw new IllegalArgumentException("invalid " + key);
    }
    return Boolean.valueOf(value);
  }

  private static Reward reward(Element r) {
    BigDecimal weight = new BigDecimal(field(r, "Probability").strip());
    int count = integer(r, "Count");
    if (count <= 0 || weight.signum() < 0 || weight.compareTo(BigDecimal.ONE) > 0) {
      throw new IllegalArgumentException("invalid exact reward row");
    }
    return new Reward(
        field(r, "ItemId"), count, weight, flag(r, "IsSpecial"), flag(r, "IsShowing"));
  }

  private static Map<String, List<Reward>> rewardTables(Element tables) {
    Map<String, List<Reward>> result = new LinkedHashMap<>();
    for (Element pair : children(tables, "item")) {
      var values = new ArrayList<Reward>();
      for (Element r : children(child(pair, "value"), "item")) {
        values.add(reward(r));
      }
      if (result.put(field(pair, "key"), List.copyOf(values)) != null) {
        throw new IllegalArgumentException("duplicate reward table");
      }
    }
    return result;
  }
}
