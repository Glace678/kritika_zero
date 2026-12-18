/*
 * 【模块职责】读取已审核的原版回归表和物品目录，报告政策与缺失的奖励引用，不推断账号资格。
 * 【上游入口与下游输出】ServerEntry 独立离线命令调用；使用静态物品 SDB，只打印汇总和证据哈希。
 * 【线程模型与不变量】不打开存档；XML、哈希、SQLite 均只读，未知等级、交叉引用或格式直接拒绝。
 * 【安全修改指南（供人类与轻量 AI 阅读）】原版休眠天数不是一期规则的 7 天；禁止据此发奖或写登录标记。
 */
package org.jfzr.data;

import java.io.PrintStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.DriverManager;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jfzr.data.dao.QuestRulesDao;
import org.jfzr.data.dao.QuestRulesDao.Value;
import org.jfzr.protocol.ItemHash;

public final class ReturneePolicyAudit {
  private static final String ROOT_TYPE = "Apple::Sdb::ReturneeInfo";
  private static final String GRADE_TYPE = ROOT_TYPE + "::ReturneeGradeInfo";
  private static final String SEED_TYPE = ROOT_TYPE + "::ReturneeFatigueSeedInfo";
  private static final int MAX_XML = 1 << 20;
  private static final int MAX_STATIC_ITEMS = 128 << 20;

  public record Gift(String item, int quantity) {}

  public record Band(int low, int high, int seed) {}

  public record Step(int threshold, Gift gift) {}

  public record Grade(int absenceDays, int durationDays, Gift welcome, List<Band> bands, List<Step> attendance) {
    public Grade {
      bands = List.copyOf(bands);
      attendance = List.copyOf(attendance);
    }
  }

  public record Policy(boolean enabled, double experienceRate, int extraItems, LocalDateTime migrationCutoff,
      int migrationGrade, Map<Integer, Grade> grades, Map<Integer, List<Step>> fatigueSeeds) {
    public Policy {
      grades = Map.copyOf(grades);
      fatigueSeeds = Map.copyOf(fatigueSeeds);
      require(grades.containsKey(migrationGrade), "unknown migration grade");
      for (Grade grade : grades.values()) {
        for (Band band : grade.bands()) {
          require(fatigueSeeds.containsKey(band.seed()), "unknown fatigue seed");
        }
      }
    }

    Set<String> giftIds() {
      Set<String> ids = new LinkedHashSet<>();
      for (Grade grade : grades.values()) {
        ids.add(grade.welcome().item());
        grade.attendance().forEach(step -> ids.add(step.gift().item()));
      }
      fatigueSeeds.values().forEach(seed -> seed.forEach(step -> ids.add(step.gift().item())));
      return Set.copyOf(ids);
    }
  }

  private ReturneePolicyAudit() {}

  public static Policy read(Path xml) throws Exception {
    Path input = checked(xml, "ReturneeInfo.xml", MAX_XML);
    var document = QuestRulesDao.document(input).getDocumentElement();
    require("allm".equals(document.getTagName()), "returnee container");
    Value root = field(QuestRulesDao.read(document), "ReturneeInfo", ROOT_TYPE);
    tags(root, Set.of("IsEnableReturneeSystem", "ExpBonusRateForReturnee", "RewardItemCountForReturnee",
        "BeforeReturneeCheckTime", "RewardReturneeGrade", "ReturneeGradeInfos", "ReturneeFatigueSeedInfos"));
    String enabled = scalar(root, "IsEnableReturneeSystem", "bool");
    require("true".equals(enabled) || "false".equals(enabled), "returnee flag");
    double experience = Double.parseDouble(scalar(root, "ExpBonusRateForReturnee", "float"));
    require(Double.isFinite(experience) && experience >= 0 && experience <= 10, "returnee experience");
    int rewards = bounded(root, "RewardItemCountForReturnee", 0, 99);
    var cutoff = LocalDateTime.parse(scalar(root, "BeforeReturneeCheckTime", "wstring").replace(' ', 'T'));
    int migrationGrade = bounded(root, "RewardReturneeGrade", 1, 64);
    var grades = new HashMap<Integer, Grade>();
    for (Value pair : entries(root, "ReturneeGradeInfos", "associative_array", "pair", 64)) {
      Value grade = keyed(pair, GRADE_TYPE);
      require(grades.putIfAbsent(bounded(grade, "Id", 1, 64), readGrade(grade)) == null, "duplicate grade");
    }
    var seeds = new HashMap<Integer, List<Step>>();
    for (Value pair : entries(root, "ReturneeFatigueSeedInfos", "associative_array", "pair", 256)) {
      Value seed = keyed(pair, SEED_TYPE);
      tags(seed, Set.of("Id", "FatigueSeedGiftInfos"));
      var rewardsAt = steps(seed, "FatigueSeedGiftInfos",
          ROOT_TYPE + "::ReturneeFatigueSeedInfos::FatigueSeedGiftInfo", "MinFatigueUsed", 999999);
      require(seeds.putIfAbsent(bounded(seed, "Id", 1, 256), rewardsAt) == null, "duplicate seed");
    }
    return new Policy("true".equals(enabled), experience, rewards, cutoff, migrationGrade, grades, seeds);
  }

  private static Grade readGrade(Value row) {
    tags(row, Set.of("Id", "ReturneePeriod", "ReturneePreferentialDate", "ReturneeGift",
        "ReturneeGiftValue", "FatigueSeedInfos", "AttendanceInfos"));
    int absence = bounded(row, "ReturneePeriod", 1, 3650);
    int duration = bounded(row, "ReturneePreferentialDate", 1, 365);
    Gift welcome = gift(row, "ReturneeGift", "ReturneeGiftValue");
    var bands = new ArrayList<Band>();
    int next = 0;
    for (Value band : entries(row, "FatigueSeedInfos", "array", GRADE_TYPE + "::FatigueSeedInfo", 64)) {
      tags(band, Set.of("FatigueRange", "FatigueSeedId"));
      String range = scalar(band, "FatigueRange", "int2");
      require(range.matches("[(][0-9]{1,6},[0-9]{1,6}[)]"), "fatigue range shape");
      String[] dimensions = range.substring(1, range.length() - 1).split(",", -1);
      int first = Integer.parseInt(dimensions[0]);
      int last = Integer.parseInt(dimensions[1]);
      require(first == next && last >= first, "fatigue range order");
      bands.add(new Band(first, last, bounded(band, "FatigueSeedId", 1, 256)));
      next = last + 1;
    }
    var attendance = steps(row, "AttendanceInfos", GRADE_TYPE + "::AttendanceInfo", "Day", duration);
    return new Grade(absence, duration, welcome, bands, attendance);
  }

  private static List<Step> steps(Value row, String key, String type, String threshold, int maximum) {
    var steps = new ArrayList<Step>();
    int previous = 0;
    for (Value item : entries(row, key, "array", type, 365)) {
      tags(item, Set.of(threshold, "ItemId", "Count"));
      int need = bounded(item, threshold, 1, maximum);
      require(need > previous, "unordered gift threshold");
      steps.add(new Step(need, gift(item, "ItemId", "Count")));
      previous = need;
    }
    return List.copyOf(steps);
  }

  private static Gift gift(Value row, String name, String quantity) {
    String id = scalar(row, name, "wstring");
    require(id.matches("[A-Za-z0-9_]{1,160}"), "invalid gift id");
    return new Gift(id, bounded(row, quantity, 1, 10000));
  }

  private static Value keyed(Value pair, String type) {
    tags(pair, Set.of("key", "value"));
    var row = field(pair, "value", type);
    require(bounded(pair, "key", 1, 256) == bounded(row, "Id", 1, 256), "mismatched keyed row");
    return row;
  }

  private static List<Value> entries(Value row, String key, String type, String item, int max) {
    List<Value> members = field(row, key, type).children();
    require(!members.isEmpty() && members.size() <= max, "invalid array count");
    require(members.stream().allMatch(v -> "item".equals(v.name()) && item.equals(v.type())),
        "invalid array item");
    return members;
  }

  private static int bounded(Value source, String key, int min, int max) {
    String text = scalar(source, key, "int");
    require(text.matches("[0-9]{1,6}"), "noncanonical integer");
    int value = Integer.parseInt(text);
    require(value >= min && value <= max, "integer out of bounds");
    return value;
  }

  private static void tags(Value value, Set<String> expected) {
    Set<String> seen = new LinkedHashSet<>();
    for (Value item : value.children()) {
      require(expected.contains(item.name()) && seen.add(item.name()), "unknown or duplicated returnee field");
    }
    require(seen.equals(expected), "missing returnee field");
  }

  private static String scalar(Value value, String key, String type) {
    var leaf = field(value, key, type);
    require(leaf.children().isEmpty() && !leaf.text().isBlank(), "not a scalar");
    return leaf.text();
  }

  private static Value field(Value value, String key, String type) {
    var matches = value.children().stream().filter(v -> key.equals(v.name())).toList();
    require(matches.size() == 1 && type.equals(matches.getFirst().type()), "missing or invalid " + key);
    return matches.getFirst();
  }

  private static Path checked(Path value, String name, int limit) throws Exception {
    Path path = value.toAbsolutePath().normalize();
    require(path.getFileName().toString().equals(name) && path.toRealPath().equals(path)
        && Files.isRegularFile(path) && Files.size(path) > 0 && Files.size(path) <= limit, "static source path");
    return path;
  }

  private static void require(boolean ok, String reason) {
    if (!ok) {
      throw new IllegalArgumentException(reason);
    }
  }

  public static void inspect(Path xml, Path itemArchive, PrintStream output) throws Exception {
    var policy = read(xml);
    Path items = checked(itemArchive, "ItemList.db", MAX_STATIC_ITEMS);
    int verified = verifyItems(items, policy.giftIds());
    var sha = MessageDigest.getInstance("SHA-256");
    output.println("xml_sha256=" + HexFormat.of().formatHex(sha.digest(Files.readAllBytes(xml))));
    output.println("original_enabled=" + policy.enabled());
    output.println("original_stage_clear_experience_rate=" + policy.experienceRate());
    output.println("original_extra_stage_rewards=" + policy.extraItems());
    output.println("original_grades=" + policy.grades().size());
    for (var id : policy.grades().keySet().stream().sorted().toList()) {
      var grade = policy.grades().get(id);
      output.println("grade=" + id + " original_absence_days=" + grade.absenceDays()
          + " original_window_days=" + grade.durationDays() + " attendance_rewards=" + grade.attendance().size()
          + " fatigue_bands=" + grade.bands().size());
    }
    output.println("original_fatigue_seeds=" + policy.fatigueSeeds().size());
    output.println("verified_static_gifts=" + verified + "/" + policy.giftIds().size());
    output.println("phase14_requested_absence_days=7");
    output.println("verified_offline_clock=false");
    output.println("eligibility_or_rewards_changed=false");
  }

  private static int verifyItems(Path path, Set<String> ids) throws Exception {
    for (String suffix : List.of("-wal", "-journal", "-shm")) {
      require(!Files.exists(Path.of(path + suffix), LinkOption.NOFOLLOW_LINKS), "open static item archive");
    }
    String url = "jdbc:sqlite:" + path.toUri().toASCIIString() + "?mode=ro&immutable=1";
    try (var connection = DriverManager.getConnection(url);
        var sql = connection.createStatement()) {
      sql.execute("PRAGMA query_only=ON");
      sql.execute("PRAGMA trusted_schema=OFF");
      sql.execute("PRAGMA temp_store=MEMORY");
      return countItems(connection, ids);
    }
  }

  private static int countItems(java.sql.Connection connection, Set<String> ids) throws Exception {
    int count = 0;
    try (var find = connection.prepareStatement(
        "SELECT typeof(SerializedBinary),substr(SerializedBinary,1,328) FROM ItemList WHERE Hash=?")) {
      for (String id : ids) {
        find.setInt(1, ItemHash.of(id));
        try (var row = find.executeQuery()) {
          if (row.next() && "blob".equals(row.getString(1)) && matchingId(row.getBytes(2), id)) {
            count++;
          }
        }
      }
    }
    return count;
  }

  private static boolean matchingId(byte[] data, String exact) {
    if (data == null || data.length < 6) {
      return false;
    }
    var input = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    int version = Short.toUnsignedInt(input.getShort());
    int units = input.getInt();
    if (version == 0 || version > 255) {
      return false;
    }
    if (units != exact.length() + 1 || input.remaining() < units * 2) {
      return false;
    }
    var text = new byte[(units - 1) * 2];
    input.get(text);
    return exact.equals(new String(text, StandardCharsets.UTF_16LE)) && input.getShort() == 0;
  }
}
