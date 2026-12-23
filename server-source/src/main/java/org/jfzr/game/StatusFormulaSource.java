// 【职责】解析服务器配置的两份玩家属性公式并缓存不可变结果。
// 【输入】更新脚本与成长脚本各读一次，保留原版字段、数值和注释处理。
// 【边界】没有有效官方字段、默认项或可读文件即上报，不虚构伤害或数值。
// 【复核】面板与战斗继续从同一快照读取；文件版本包含两个独立来源摘要。
package org.jfzr.game;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.HashSet;
import java.util.Set;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

final class StatusFormulaSource {
  private static final Pattern GROWTH = Pattern.compile(
      "PlayerStatus\\[\"([A-Za-z0-9_]+)\"\\]\\[\"([A-Za-z0-9_]+)\"\\]\\.(Basis|Increment)"
      + "\\s*=\\s*([-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)(?:[eE][-+]?[0-9]+)?)\\s*;");
  private static final Pattern SETTER = Pattern.compile(
      "actor:Set(Int64|Int|Float)\\(\\s*\"([^\"]+)\"\\s*,\\s*([-+]?(?:[0-9]+(?:\\.[0-9]*)?|\\.[0-9]+)"
      + "(?:[eE][-+]?[0-9]+)?)\\s*\\)\\s*;?");
  private static final Pattern GROWTH_FIELDS = Pattern.compile("\\.(?:Basis|Increment)\\s*=");
  private static final Pattern SETTER_CALLS =
      Pattern.compile("actor:Set(?:Int64|Int|Float)\\(\\s*\"[^\"]+\"\\s*,");
  private static final Pattern FLOAT_LIST =
      Pattern.compile("local\\s+hasFloatStatusList\\s*=\\s*\\{([^}]+)}");
  private static final Pattern QUOTED = Pattern.compile("\"([^\"]+)\"");
  private final Path root;
  private Formula cached;
  private String lastStamp;

  StatusFormulaSource(Path root) {
    this.root = root;
  }

  Formula load() throws Exception {
    Path growthFile = root.resolve("PlayerStatus.lua");
    Path updateFile = root.resolve("UpdateStatus.lua");
    String stamp = stamp(growthFile) + ":" + stamp(updateFile);
    if (cached != null && stamp.equals(lastStamp)) {
      return cached;
    }
    byte[] growthBytes = Files.readAllBytes(growthFile);
    byte[] updateBytes = Files.readAllBytes(updateFile);
    var growth = defineGrowthClasses(readGrowthLiterals(stripComments(readScript(growthBytes))));
    String updates = stripComments(readScript(updateBytes));
    var types = deriveStatusTypes(growth, updates);
    var common = literalSetters(functionBody(updates, "CommonStatusInit"), types);
    var player = literalSetters(functionBody(updates, "CalculatePlayerStatus"), types);
    cached = new Formula(Map.copyOf(growth), Map.copyOf(common), Map.copyOf(player),
        Map.copyOf(types), digest(growthBytes) + ":" + digest(updateBytes));
    lastStamp = stamp;
    return cached;
  }

  private static String stamp(Path path) throws java.io.IOException {
    var info = Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes.class);
    return info.lastModifiedTime() + ":" + info.size();
  }

  private static TreeMap<String, TreeMap<String, TreeMap<String, Double>>> readGrowthLiterals(
      String script) {
    var classes = new TreeMap<String, TreeMap<String, TreeMap<String, Double>>>();
    var literal = GROWTH.matcher(script);
    int parsed = 0;
    while (literal.find()) {
      parsed++;
      var fields = classes.computeIfAbsent(literal.group(1), ignored -> new TreeMap<>());
      var components = fields.computeIfAbsent(literal.group(2), ignored -> new TreeMap<>());
      components.put(literal.group(3), Double.parseDouble(literal.group(4)));
    }
    if (parsed != GROWTH_FIELDS.matcher(script).results().count()) {
      throw new IllegalStateException("PlayerStatus.lua contains a non-literal growth formula");
    }
    return classes;
  }

  private static Map<String, Map<String, Growth>> defineGrowthClasses(
      Map<String, TreeMap<String, TreeMap<String, Double>>> source) {
    var classes = new TreeMap<String, Map<String, Growth>>();
    for (var role : source.entrySet()) {
      var stats = new TreeMap<String, Growth>();
      for (var field : role.getValue().entrySet()) {
        var values = field.getValue();
        if (!values.keySet().containsAll(Set.of("Basis", "Increment"))) {
          throw new IllegalStateException(
              "Incomplete growth definition: " + role.getKey() + "/" + field.getKey());
        }
        stats.put(field.getKey(), new Growth(values.get("Basis"), values.get("Increment")));
      }
      classes.put(role.getKey(), Map.copyOf(stats));
    }
    return classes;
  }

  private static Map<String, String> deriveStatusTypes(
      Map<String, Map<String, Growth>> classes, String script) {
    var floats = new HashSet<String>();
    var list = FLOAT_LIST.matcher(script);
    if (!list.find()) {
      throw new IllegalStateException("Missing hasFloatStatusList formula");
    }
    var entries = QUOTED.matcher(list.group(1));
    while (entries.find()) {
      floats.add(entries.group(1));
    }
    var types = new TreeMap<String, String>();
    for (var stats : classes.values()) {
      for (String name : stats.keySet()) {
        String type = floats.contains(name) ? "Float" : "Int";
        types.put(name, "MaxHp".equals(name) ? "Int64" : type);
      }
    }
    return types;
  }

  private static Map<String, Double> literalSetters(String script, Map<String, String> types) {
    var values = new TreeMap<String, Double>();
    var literal = SETTER.matcher(script);
    int parsed = 0;
    while (literal.find()) {
      parsed++;
      values.put(literal.group(2), Double.parseDouble(literal.group(3)));
      types.put(literal.group(2), literal.group(1));
    }
    if (parsed != SETTER_CALLS.matcher(script).results().count()) {
      throw new IllegalStateException("Non-literal numeric actor default in UpdateStatus.lua");
    }
    return values;
  }

  private static String functionBody(String functionBodyKey, String inputFunctionBodyKey) {
    Matcher matcher = Pattern
                          .compile("(?m)^\\s*function\\s+" + Pattern.quote(inputFunctionBodyKey)
                              + "\\s*\\([^)]*\\)")
                          .matcher(functionBodyKey);
    if (!matcher.find()) {
      throw new IllegalStateException("Missing formula function: " + inputFunctionBodyKey);
    } else {
      int end = matcher.end();
      Matcher currentMatcher = Pattern.compile("(?m)^\\s*function\\s+").matcher(functionBodyKey);
      return currentMatcher.find(end) ? functionBodyKey.substring(end, currentMatcher.start())
                                      : functionBodyKey.substring(end);
    }
  }

  private static String readScript(byte[] payload) {
    if (payload.length >= 2 && (payload[0] & 255) == 255 && (payload[1] & 255) == 254) {
      return new String(payload, 2, payload.length - 2, StandardCharsets.UTF_16LE);
    } else {
      return payload.length >= 2 && (payload[0] & 255) == 254 && (payload[1] & 255) == 255
          ? new String(payload, 2, payload.length - 2, StandardCharsets.UTF_16BE)
          : new String(payload, StandardCharsets.ISO_8859_1);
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
        if (c2 != c) {
          continue;
        }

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
        n = blankLuaComment(string, stringBuilder, n);
        continue;
      }
      stringBuilder.append(c2);
      ++n;
    }
    return stringBuilder.toString();
  }

  private static int blankLuaComment(String script, StringBuilder result, int start) {
    int opening = start + 2;
    if (opening < script.length() && script.charAt(opening) == '[') {
      int marks = opening + 1;
      while (marks < script.length() && script.charAt(marks) == '=') {
        marks++;
      }
      if (marks < script.length() && script.charAt(marks) == '[') {
        String terminator = "]" + script.substring(opening + 1, marks) + "]";
        int finish = script.indexOf(terminator, marks + 1);
        if (finish < 0) {
          throw new IllegalStateException("Unterminated Lua block comment");
        }
        int end = finish + terminator.length();
        for (int index = start; index < end; index++) {
          result.append(script.charAt(index) == '\n' ? '\n' : ' ');
        }
        return end;
      }
    }
    int index = start;
    while (index < script.length() && script.charAt(index) != '\n') {
      result.append(' ');
      index++;
    }
    return index;
  }

  static String digest(byte[] payload) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
  }

  static record Formula(Map<String, Map<String, Growth>> classes, Map<String, Double> commonDefaults,
      Map<String, Double> playerDefaults, Map<String, String> types, String version) {}

  static record Growth(double basis, double increment) {}
}
