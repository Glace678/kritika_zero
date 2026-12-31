// 【模块职责】展示原版跨等级修正表中的静态两人对照，不修改伤害、角色或入场规则。
// 【上游入口与下游输出】只接独立 ServerEntry 预览命令，读固定 DBList、修正表与关卡，输出原系数。
// 【线程模型与不变量】同步离线，无数据库、监听、队伍会话或持久化访问。
// 【安全修改指南】只有证明真实双人房与完整公式后才能讨论在线应用；不能用比例冒充贡献率。

package org.jfzr.world.stage;

import static org.jfzr.world.stage.StageXml.child;
import static org.jfzr.world.stage.StageXml.children;
import static org.jfzr.world.stage.StageXml.required;
import static org.jfzr.world.stage.StageXml.rows;

import java.io.PrintStream;
import java.math.BigDecimal;
import java.math.MathContext;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class CoopCorrectionPreview {
  private static final String TABLE = "StageCorrectSettingInfo.xml";
  private static final int FIRST_LEVEL = 15;
  private static final int LAST_LEVEL = 75;
  private static final long MAX_XML = 2L << 20;
  private static final int MAX_ARG_LENGTH = 256;
  private static final List<String> ATTRIBUTES = List.of(
      "AttackPower", "Armor", "MaxHp", "MaxMp", "CriticalRating", "CriticalDamageRatePlusToMonster",
      "CriticalDamageRate", "DamagePlus", "DamagePlusRate", "HitRating", "EvadeRating",
      "AttackSpeed", "MoveSpeed");
  private static final Set<String> COMPARABLE = Set.of("AttackPower", "Armor", "MaxHp");

  private CoopCorrectionPreview() {}

  private record Request(Path database, String dbListSha, String tableSha, String stageFile,
      String stageSha, String stage, String difficulty, int first, int second) {}

  public static void run(String[] args, PrintStream output) throws Exception {
    require(output != null, "Output stream must not be null");
    require(args != null && args.length == 10 && "--preview-coop-correction".equals(args[0]),
        "Expected --preview-coop-correction <Resource> <DBList SHA> <table SHA> <Stage-relative XML> "
            + "<Stage SHA> <stage-id> <difficulty> <first-level> <second-level>");
    for (String arg : args) {
      requireSafeArg(arg);
    }
    Path root = parsePath(args[1], "Invalid Resource directory path").toAbsolutePath().normalize();
    require(Files.isDirectory(root) && root.equals(root.toRealPath()), "Use a physical Resource directory");
    var request = new Request(root.resolve("Common/Database"), args[2], args[3], args[4], args[5], args[6],
        args[7], parseLevel(args[8]), parseLevel(args[9]));
    preview(request, output);
  }

  private static void preview(Request request, PrintStream output) throws Exception {
    var xml = new StageXml();
    verifyManifest(xml, request);
    StageGraph stage = selectStage(xml, request);
    Map<Integer, Map<String, BigDecimal>> table = levels(xml, request);
    var first = table.get(request.first());
    var second = table.get(request.second());
    output.printf("previewOnly=true joined=false writeDatabase=false stage=%s category=%s difficulty=%s "
            + "stageLevel=%d levelRows=%d fields=%d%n",
        stage.id(), stage.category(), request.difficulty(), stage.level(), table.size(), ATTRIBUTES.size());
    output.printf("firstLevel=%d secondLevel=%d tableSha256=%s%n", request.first(), request.second(),
        request.tableSha());
    for (String attribute : ATTRIBUTES) {
      printRow(output, attribute, first.get(attribute), second.get(attribute));
    }
  }

  private static void printRow(PrintStream output, String attribute, BigDecimal first, BigDecimal second) {
    output.printf("%s first=%s second=%s", attribute, first.toPlainString(), second.toPlainString());
    if (COMPARABLE.contains(attribute)) {
      output.printf(" sourceRatio=%s", first.divide(second, MathContext.DECIMAL128).toPlainString());
    }
    output.println();
  }

  private static void verifyManifest(StageXml xml, Request request) throws Exception {
    var manifest = pinned(xml, request.database(), "DBList.xml", request.dbListSha());
    require(manifest.tag.equals("DatabaseList"), "Wrong original database manifest");
    var refs = children(manifest, "StageCorrectSettingInfoPath");
    require(refs.size() == 1 && refs.getFirst().type.equals("resource")
        && refs.getFirst().value.equals("/Database/" + TABLE), "Missing exact correction table");
  }

  private static StageGraph selectStage(StageXml xml, Request request) throws Exception {
    require(request.stageFile().endsWith(".xml"), "Expected an original Stage XML file");
    var container = pinned(xml, request.database().resolve("Stage"), request.stageFile(), request.stageSha());
    require(container.tag.equals("Stage"), "Expected a stage document");
    var stages = children(container, "item").stream()
        .filter(node -> required(node, "Id").equals(request.stage())).toList();
    require(stages.size() == 1, "Unknown or duplicate original stage ID");
    var graph = StageGraphReader.read(request.stageFile(), stages.getFirst());
    require(graph.type().equals("STAGE") && graph.category().equals("ABYSS")
        && graph.difficulties().contains(request.difficulty()), "Choose an authored non-PvP Abyss difficulty");
    return graph;
  }

  private static Map<Integer, Map<String, BigDecimal>> levels(StageXml xml, Request request) throws Exception {
    var node = pinned(xml, request.database(), TABLE, request.tableSha());
    require(node.tag.equals("StageCorrectSettingInfo")
        && node.type.equals("Apple::Sdb::StageCorrectSettingInfo"), "Wrong correction table");
    var levels = new LinkedHashMap<Integer, Map<String, BigDecimal>>();
    for (var row : rows(node, "StageCorrectSettingList")) {
      int level = parseLevel(required(row, "key"));
      require(levels.putIfAbsent(level, coefficients(child(row, "value"))) == null, "Repeated original level");
    }
    require(levels.size() == LAST_LEVEL - FIRST_LEVEL + 1, "Missing authored correction level");
    return Map.copyOf(levels);
  }

  private static Map<String, BigDecimal> coefficients(StageNode entry) {
    var values = new LinkedHashMap<String, BigDecimal>();
    require(entry != null && entry.type.equals("associative_array"), "Missing attribute array");
    for (var pair : children(entry, "item")) {
      String field = required(pair, "key");
      String raw = required(pair, "value");
      require(ATTRIBUTES.contains(field) && raw.matches("[0-9]{1,5}(\\.[0-9]{1,18})?"), "Unknown scalar");
      var value = new BigDecimal(raw);
      require(value.signum() > 0 && values.putIfAbsent(field, value) == null, "Invalid or repeated scalar");
    }
    require(values.size() == ATTRIBUTES.size(), "Missing correction attributes");
    return Map.copyOf(values);
  }

  private static int parseLevel(String raw) {
    int level = Integer.parseInt(raw);
    require(Integer.toString(level).equals(raw) && level >= FIRST_LEVEL && level <= LAST_LEVEL,
        "Level must appear in the original 15–75 correction table");
    return level;
  }

  private static StageNode pinned(StageXml xml, Path root, String relative, String expected) throws Exception {
    require(expected != null && expected.matches("[0-9a-f]{64}"),
        "Provide the reviewed SHA-256 for each original input");
    Path relPath = requireSafeRelativePath(relative);
    Path file = root.resolve(relPath).normalize();
    require(file.startsWith(root) && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
        && file.equals(file.toRealPath()), "Input outside original catalog");
    require(Files.size(file) <= MAX_XML, "Original XML exceeds preview size bound");
    var parsed = xml.parse(file);
    require(parsed.digest().equals(expected), "Original XML digest mismatch");
    return parsed.root();
  }

  private static void requireSafeArg(String value) {
    require(value != null && !value.isEmpty() && value.length() <= MAX_ARG_LENGTH && !hasControlChars(value),
        "Invalid CLI argument");
  }

  private static Path requireSafeRelativePath(String relative) {
    require(relative != null && !relative.isEmpty() && relative.length() <= MAX_ARG_LENGTH
        && !hasControlChars(relative) && relative.indexOf('\\') < 0,
        "Invalid relative catalog path");
    Path relPath = parsePath(relative, "Invalid relative catalog path");
    require(!relPath.isAbsolute(), "Relative catalog path must not be absolute");
    for (Path segment : relPath) {
      require(!"..".equals(segment.toString()), "Relative catalog path must not contain parent traversal");
    }
    return relPath;
  }

  private static Path parsePath(String raw, String reason) {
    try {
      return Path.of(raw);
    } catch (InvalidPathException ex) {
      throw new IllegalArgumentException(reason, ex);
    }
  }

  private static boolean hasControlChars(String value) {
    for (int i = 0; i < value.length(); i++) {
      if (Character.isISOControl(value.charAt(i))) {
        return true;
      }
    }
    return false;
  }

  private static void require(boolean condition, String reason) {
    if (!condition) {
      throw new IllegalArgumentException(reason);
    }
  }
}
