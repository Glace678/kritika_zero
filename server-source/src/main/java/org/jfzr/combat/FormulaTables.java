// 【模块职责】提取原生 NPC 曲线、命中相关刻度和副本难度倍率。
// 【上游入口与下游输出】StageCombatState 与 ChaosTower 加载；静态读取 NpcStatus.lua、RequiredValueTable.lua 和 StageDifficultySettings.xml。
// 【线程模型与不变量】规范化资源根后同步建缓存；构造后只读，不执行 Lua。
// 【安全修改指南（供人类与轻量 AI 阅读）】更改关键曲线时保留必备根键；复核 Phase4BalanceAndFeatureChecks 的难度与伤害。

package org.jfzr.combat;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.regex.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;

/** Loads numeric declarations, never executes arbitrary scripts. Shared values are immutable. */
public final class FormulaTables {
  private static final String NUM = "([-+]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][-+]?\\d+)?)";
  private static final Pattern NPC =
      Pattern.compile(
          "^\\s*NpcStatus\\[\"(\\w+)\"\\](?:\\[(?:\"(\\w+)\"|(\\d+))\\])?(?:\\.(\\w+))?\\s*=\\s*"
              + NUM
              + "\\s*;");
  private static final Pattern SCALAR =
      Pattern.compile("^\\s*(\\w+)(?:\\[(\\d+)\\])?\\s*=\\s*" + NUM + "\\s*;");
  private static final Map<Path, FormulaTables> CACHE = new HashMap<>();
  private final Map<String, Double> npc, required;
  private final Map<String, Map<String, Double>> difficulties;
  final NativeNpcModifiers modifiers;

  private FormulaTables(
      Path root,
      Map<String, Double> lookup,
      Map<String, Double> inputLookup,
      Map<String, Map<String, Double>> localLookup) {
    modifiers = new NativeNpcModifiers(root);
    npc = Map.copyOf(lookup);
    required = Map.copyOf(inputLookup);
    difficulties = Map.copyOf(localLookup);
  }

  public static synchronized FormulaTables load(Path root) {
    Path key = root.toAbsolutePath().normalize();
    return CACHE.computeIfAbsent(key, FormulaTables::read);
  }

  private static FormulaTables read(Path root) {
    Path path = root.resolve("Common/Script/Formula");
    try {
      var npcRates = npcRates(path.resolve("NpcStatus.lua"));
      var requiredRates = requiredRates(path.resolve("RequiredValueTable.lua"));
      if (!npcRates.containsKey("MaxHp/1/Basis") || !requiredRates.containsKey("RequiredArmorList/1")) {
        throw new IllegalArgumentException("Incomplete NPC/required value curves");
      }
      return new FormulaTables(root, npcRates, requiredRates, difficultyRates(root));
    } catch (Exception ex) {
      throw new IllegalStateException(
          "Cannot load combat data from configured local resource root", ex);
    }
  }

  private static Map<String, Double> npcRates(Path file) throws IOException {
    var rates = new HashMap<String, Double>();
    for (String line : Files.readAllLines(file, StandardCharsets.ISO_8859_1)) {
      Matcher matcher = NPC.matcher(line);
      if (matcher.find()) {
        rates.put(key(matcher.group(1), matcher.group(2), matcher.group(3), matcher.group(4)),
            Double.parseDouble(matcher.group(5)));
      }
    }
    return rates;
  }

  private static Map<String, Double> requiredRates(Path file) throws IOException {
    var rates = new HashMap<String, Double>();
    for (String line : Files.readAllLines(file, StandardCharsets.ISO_8859_1)) {
      Matcher matcher = SCALAR.matcher(line);
      if (matcher.find()) {
        rates.put(key(matcher.group(1), matcher.group(2)), Double.parseDouble(matcher.group(3)));
      }
    }
    return rates;
  }

  private static Map<String, Map<String, Double>> difficultyRates(Path root) throws Exception {
    var factory = DocumentBuilderFactory.newInstance();
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    var settings = (Element) factory.newDocumentBuilder()
        .parse(root.resolve("Common/Database/Stage/StageDifficultySettings.xml").toFile())
        .getDocumentElement().getElementsByTagName("StageDifficultySettings").item(0);
    var difficulties = new HashMap<String, Map<String, Double>>();
    for (Node node = settings.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (!(node instanceof Element element) || !element.getTagName().equals("item")) {
        continue;
      }
      String id = ((Element) element.getElementsByTagName("Id").item(0)).getAttribute("value");
      difficulties.put(id, difficultyFactors(element, id));
    }
    if (!difficulties.containsKey("NORMAL")) {
      throw new IOException("Missing NORMAL difficulty configuration");
    }
    return difficulties;
  }

  private static Map<String, Double> difficultyFactors(Element element, String id) throws IOException {
    var rates = new HashMap<String, Double>();
    Element factors = (Element) element.getElementsByTagName("StatusIncreaseRate").item(0);
    for (Node child = factors.getFirstChild(); child != null; child = child.getNextSibling()) {
      if (!(child instanceof Element item) || !item.getTagName().equals("item")) {
        continue;
      }
      String name = ((Element) item.getElementsByTagName("key").item(0)).getAttribute("value");
      String literal = ((Element) item.getElementsByTagName("value").item(0)).getAttribute("value");
      double factor = Double.parseDouble(literal);
      if (!Double.isFinite(factor) || factor < 0) {
        throw new IOException("Invalid difficulty factor: " + id + "/" + name);
      }
      rates.put(name, factor);
    }
    return Map.copyOf(rates);
  }

  private static String key(String... parts) {
    StringJoiner stringJoiner = new StringJoiner("/");
    for (String text : parts) {
      if (text != null) {
        stringJoiner.add(text);
      }
    }
    return stringJoiner.toString();
  }

  private static double number(Map<String, Double> lookup, String numberKey) {
    Double v = lookup.get(numberKey);
    if (v == null || !Double.isFinite(v)) {
      throw new IllegalArgumentException("Missing combat data: " + numberKey);
    }
    return v;
  }

  public double npc(String stat, int level, String role, String rank) {
    if (level < 1) {
      throw new IllegalArgumentException("Invalid NPC level: " + level);
    }
    String lev = Integer.toString(level);
    String rate =
        switch (rank) {
          case "ELITE" -> "EliteRate";
          case "NAMED" -> "NamedRate";
          case "CHAMPION" -> "ChampionRate";
          case "BOSS" -> "BossRate";
          default -> null;
        };
    double value;
    if (stat.equals("MaxHp")) {
      value = number(npc, key(stat, lev, "Basis"));
    } else if (npc.containsKey(key(stat, lev))) {
      value = number(npc, key(stat, lev));
    } else {
      value = number(npc, key(stat, "Basis")) + (level - 1) * number(npc, key(stat, "Increment"));
    }

    value *= number(npc, key(stat, role));
    if (rate != null) {
      value *= number(npc, stat.equals("MaxHp") ? key(stat, lev, rate) : key(stat, rate));
    }

    if (!Double.isFinite(value) || value < 0) {
      throw new IllegalArgumentException("Invalid NPC stat value: " + stat);
    }
    return value;
  }

  public double factor(String difficulty, String stat) {
    Map<String, Double> factors = difficulties.get(difficulty);
    if (factors == null) {
      throw new IllegalArgumentException("Unknown difficulty: " + difficulty);
    }

    return factors.getOrDefault(stat, 1d);
  }

  public double armorBasis(int level) {
    double basis = number(required, key("RequiredArmorList", Integer.toString(level)));
    if (!Double.isFinite(basis) || basis <= 0) {
      throw new IllegalArgumentException("Invalid armor basis for level: " + level);
    }
    return basis;
  }

  public double rating(String kind, double rating, int opposingLevel) {
    if (!Double.isFinite(rating)) {
      throw new IllegalArgumentException("Non-finite rating");
    }
    double threshold =
        number(required, key("Required" + kind + "List", Integer.toString(opposingLevel)));
    if (threshold <= 0) {
      throw new IllegalArgumentException("Invalid threshold");
    }

    double min = number(required, kind + "_Min");
    double max = number(required, kind + "_Max");
    if (min > max) {
      throw new IllegalArgumentException("Invalid rating bounds for kind: " + kind);
    }

    double v =
        number(required, kind + "_BaseProbability")
            + (rating / threshold - 1) * number(required, kind + "_DeltaPerValueDiff");
    if (!Double.isFinite(v)) {
      throw new IllegalArgumentException("Non-finite rating result");
    }
    return Math.clamp(v, min, max);
  }
}
