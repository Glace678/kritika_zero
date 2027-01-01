import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.jfzr.forensics.L116RiskReportExporter;
import org.jfzr.forensics.L116RiskReportExporter.AccountRisk;
import org.jfzr.forensics.L116RiskReportExporter.EvidenceEdge;
import org.jfzr.forensics.L116RiskReportExporter.EvidenceNode;
import org.jfzr.forensics.L116RiskReportExporter.ExportOptions;
import org.jfzr.forensics.L116RiskReportExporter.RiskLevel;
import org.jfzr.forensics.L116RiskReportExporter.RiskReport;

/**
 * Standalone unit & static-isolation verification for L116RiskReportExporter.
 */
public final class L116RiskReportExporterTest {
  private static int assertions;

  public static void main(String[] args) throws Exception {
    Path forensicsDir = resolveForensicsDir(args);
    testSchemaAndOrdering();
    testDeterminismTenRunsAndPermutations();
    testEscapingAndControlCharacters();
    testDecimalPrecisionAndValidation();
    testSubgraphPruningAndBounds();
    testEmptyReport();
    testStaticReadOnlyIsolation(forensicsDir);
    System.out.println("L116RiskReportExporterTest PASSED (" + assertions + " assertions)");
  }

  private static Path resolveForensicsDir(String[] args) {
    if (args.length > 0 && !args[0].isBlank()) {
      return Path.of(args[0]).toAbsolutePath().normalize();
    }
    Path direct = Path.of("src/main/java/org/jfzr/forensics");
    if (Files.isDirectory(direct)) {
      return direct.toAbsolutePath().normalize();
    }
    return Path.of("server-source/src/main/java/org/jfzr/forensics").toAbsolutePath().normalize();
  }

  private static void testSchemaAndOrdering() {
    RiskReport report = sampleReport();
    String json = L116RiskReportExporter.toJson(report);
    Map<String, Object> root = asObject(StrictJsonParser.parse(json));

    check(L116RiskReportExporter.SCHEMA_VERSION.equals(root.get("schemaVersion")), "schemaVersion");
    check(Boolean.TRUE.equals(root.get("readOnlyGuarantee")), "readOnlyGuarantee");
    check("rpt-001".equals(root.get("reportId")), "reportId");
    check(Long.valueOf(1700000005000L).equals(root.get("generatedAtMs")), "generatedAtMs");

    Map<String, Object> summary = asObject(root.get("summary"));
    check(Long.valueOf(18L).equals(summary.get("analysisElapsedMs")), "analysisElapsedMs");
    check(Long.valueOf(3L).equals(summary.get("totalAccounts")), "totalAccounts");
    check(Long.valueOf(3L).equals(summary.get("totalNodes")), "totalNodes");
    check(Long.valueOf(3L).equals(summary.get("totalEdges")), "totalEdges");
    check(Long.valueOf(3L).equals(summary.get("exportedNodes")), "exportedNodes");
    check(Long.valueOf(3L).equals(summary.get("exportedEdges")), "exportedEdges");
    check(Boolean.FALSE.equals(summary.get("truncated")), "not truncated");

    Map<String, Object> riskCounts = asObject(summary.get("riskLevelCounts"));
    check(
        List.of("CRITICAL", "HIGH", "LOW", "MEDIUM").equals(new ArrayList<>(riskCounts.keySet())),
        "riskLevelCounts sorted keys");
    check(Long.valueOf(1L).equals(riskCounts.get("CRITICAL")), "critical count");
    check(Long.valueOf(2L).equals(riskCounts.get("HIGH")), "high count");

    Map<String, Object> opCounts = asObject(summary.get("operatorHitCounts"));
    check(
        List.of("AUCTION_WASH", "FAN_IN_WAREHOUSE", "TAINT_PROPAGATION")
            .equals(new ArrayList<>(opCounts.keySet())),
        "operatorHitCounts sorted keys");
    check(Long.valueOf(2L).equals(opCounts.get("FAN_IN_WAREHOUSE")), "fan-in count");

    List<Object> accounts = asList(root.get("accounts"));
    check(accounts.size() == 3, "3 accounts");
    check("acc-warehouse".equals(asObject(accounts.get(0)).get("accountId")), "top risk first");
    check("acc-alpha".equals(asObject(accounts.get(1)).get("accountId")), "tie break asc 1");
    check("acc-beta".equals(asObject(accounts.get(2)).get("accountId")), "tie break asc 2");
    check(
        List.of("FAN_IN_WAREHOUSE", "TAINT_PROPAGATION")
            .equals(asList(asObject(accounts.get(0)).get("matchedOperators"))),
        "deduped sorted operators");

    Map<String, Object> subgraph = asObject(root.get("evidenceSubgraph"));
    List<Object> nodes = asList(subgraph.get("nodes"));
    check("acc-alpha".equals(asObject(nodes.get(0)).get("accountId")), "nodes sorted by accountId 0");
    check("acc-beta".equals(asObject(nodes.get(1)).get("accountId")), "nodes sorted by accountId 1");
    check("acc-warehouse".equals(asObject(nodes.get(2)).get("accountId")), "nodes sorted by accountId 2");

    List<Object> edges = asList(subgraph.get("edges"));
    check("e-1".equals(asObject(edges.get(0)).get("edgeId")), "edges sorted by timestamp 0");
    check("e-2".equals(asObject(edges.get(1)).get("edgeId")), "edges sorted by timestamp 1");
    check("e-3".equals(asObject(edges.get(2)).get("edgeId")), "edges sorted by timestamp 2");
    check("MAIL".equals(asObject(edges.get(0)).get("channel")), "edge channel preserved");
    check(Long.valueOf(400000L).equals(asObject(edges.get(0)).get("amount")), "edge amount preserved");
  }

  private static void testDeterminismTenRunsAndPermutations() {
    RiskReport base = sampleReport();
    byte[] baseline = L116RiskReportExporter.toJson(base).getBytes(StandardCharsets.UTF_8);

    for (int i = 0; i < 10; i++) {
      byte[] run = L116RiskReportExporter.toJson(base).getBytes(StandardCharsets.UTF_8);
      check(Arrays.equals(baseline, run), "byte-identical run " + i);
    }

    Random rng = new Random(20261230L);
    for (int i = 0; i < 5; i++) {
      List<AccountRisk> shuffledAccounts = new ArrayList<>(base.accounts());
      List<EvidenceNode> shuffledNodes = new ArrayList<>(base.nodes());
      List<EvidenceEdge> shuffledEdges = new ArrayList<>(base.edges());
      Collections.shuffle(shuffledAccounts, rng);
      Collections.shuffle(shuffledNodes, rng);
      Collections.shuffle(shuffledEdges, rng);
      RiskReport permuted =
          new RiskReport(
              base.reportId(),
              base.generatedAtMs(),
              base.analysisElapsedMs(),
              shuffledAccounts,
              shuffledNodes,
              shuffledEdges);
      byte[] permutedBytes = L116RiskReportExporter.toJson(permuted).getBytes(StandardCharsets.UTF_8);
      check(Arrays.equals(baseline, permutedBytes), "permutation invariance " + i);
    }
  }

  private static void testEscapingAndControlCharacters() {
    String tricky =
        "quote:\" slash:\\ nl:\n cr:\r tab:\t bs:\b ff:\f nul:\u0000 ctrl:\u001f cjk:黑金仓 emoji:\uD83D\uDE80";
    String loneSurrogates = "hi:\uD800 lo:\uDC00";
    RiskReport report =
        new RiskReport(
            tricky,
            100L,
            5L,
            List.of(
                new AccountRisk(
                    loneSurrogates, 12.5, 0.25, RiskLevel.MEDIUM, List.of("OP\"1\\A\n"), 10, 40)),
            List.of(
                new EvidenceNode(
                    loneSurrogates, "ROLE\t\"X\"", 12.5, 0.25, RiskLevel.MEDIUM, 40, 10, List.of())),
            List.of(
                new EvidenceEdge("e\"1", loneSurrogates, loneSurrogates, "MAIL\n", 10, 5, 99L, "TAG\\1")));

    String json = L116RiskReportExporter.toJson(report);
    check(json.contains("\\u0000"), "null char escaped");
    check(json.contains("\\u001f"), "0x1f char escaped");
    check(json.contains("\\uD800".toLowerCase()), "lone high surrogate escaped");
    check(json.contains("\\uDC00".toLowerCase()), "lone low surrogate escaped");
    check(json.contains("\uD83D\uDE80"), "valid emoji surrogate pair preserved");

    Map<String, Object> parsed = asObject(StrictJsonParser.parse(json));
    check(tricky.equals(parsed.get("reportId")), "round-trip escaped reportId");
    List<Object> accounts = asList(parsed.get("accounts"));
    check(loneSurrogates.equals(asObject(accounts.get(0)).get("accountId")), "round-trip surrogates");
  }

  private static void testDecimalPrecisionAndValidation() {
    RiskReport report =
        new RiskReport(
            "dec-1",
            1L,
            0L,
            List.of(new AccountRisk("a1", -0.0d, 0.000001d, RiskLevel.LOW, List.of(), 1, 1000000)),
            List.of(),
            List.of());
    String json = L116RiskReportExporter.toJson(report, new ExportOptions(10, 10, 6));
    check(json.contains("\"riskScore\":0.000000"), "negative zero normalized");
    check(json.contains("\"taintRatio\":0.000001"), "no scientific notation");

    expectThrows(
        IllegalArgumentException.class,
        () -> new AccountRisk("bad", Double.NaN, 0.1, RiskLevel.LOW, List.of(), 0, 0),
        "reject NaN");
    expectThrows(
        IllegalArgumentException.class,
        () -> new AccountRisk("bad", 1.0, Double.POSITIVE_INFINITY, RiskLevel.LOW, List.of(), 0, 0),
        "reject Infinity");
    expectThrows(
        IllegalArgumentException.class,
        () -> new ExportOptions(-1, 10, 6),
        "reject negative maxNodes");
    expectThrows(
        IllegalArgumentException.class,
        () -> new ExportOptions(10, 10, 12),
        "reject invalid decimalPlaces");
  }

  private static void testSubgraphPruningAndBounds() {
    List<EvidenceNode> nodes =
        List.of(
            new EvidenceNode("n-low", "MULE", 10.0, 0.1, RiskLevel.LOW, 100, 100, List.of()),
            new EvidenceNode("n-top1", "WAREHOUSE", 99.0, 0.95, RiskLevel.CRITICAL, 900, 10, List.of()),
            new EvidenceNode("n-top2", "SOURCE", 80.0, 0.85, RiskLevel.HIGH, 0, 800, List.of()),
            new EvidenceNode("n-mid", "MULE", 50.0, 0.5, RiskLevel.MEDIUM, 200, 200, List.of()));
    List<EvidenceEdge> edges =
        List.of(
            new EvidenceEdge("e-pruned", "n-low", "n-top1", "MAIL", 999999, 999999, 100L, "OP"),
            new EvidenceEdge("e-small", "n-top2", "n-top1", "MAIL", 100, 100, 200L, "OP"),
            new EvidenceEdge("e-big", "n-top2", "n-top1", "TRADE", 5000, 5000, 300L, "OP"));
    RiskReport report = new RiskReport("prune-1", 1000L, 4L, List.of(), nodes, edges);

    String json = L116RiskReportExporter.toJson(report, new ExportOptions(2, 1, 4));
    Map<String, Object> root = asObject(StrictJsonParser.parse(json));
    Map<String, Object> summary = asObject(root.get("summary"));
    check(Boolean.TRUE.equals(summary.get("truncated")), "summary truncated");
    check(Long.valueOf(4L).equals(summary.get("totalNodes")), "totalNodes=4");
    check(Long.valueOf(2L).equals(summary.get("exportedNodes")), "exportedNodes=2");
    check(Long.valueOf(3L).equals(summary.get("totalEdges")), "totalEdges=3");
    check(Long.valueOf(1L).equals(summary.get("exportedEdges")), "exportedEdges=1");

    Map<String, Object> subgraph = asObject(root.get("evidenceSubgraph"));
    check(Boolean.TRUE.equals(subgraph.get("nodesTruncated")), "nodesTruncated");
    check(Boolean.TRUE.equals(subgraph.get("edgesTruncated")), "edgesTruncated");

    List<Object> keptNodes = asList(subgraph.get("nodes"));
    check(keptNodes.size() == 2, "2 kept nodes");
    check("n-top1".equals(asObject(keptNodes.get(0)).get("accountId")), "kept n-top1");
    check("n-top2".equals(asObject(keptNodes.get(1)).get("accountId")), "kept n-top2");

    List<Object> keptEdges = asList(subgraph.get("edges"));
    check(keptEdges.size() == 1, "1 kept edge");
    check("e-big".equals(asObject(keptEdges.get(0)).get("edgeId")), "highest-amount valid edge kept");
  }

  private static void testEmptyReport() {
    RiskReport empty = new RiskReport("empty", 0L, 0L, List.of(), List.of(), List.of());
    String json = L116RiskReportExporter.toJson(empty);
    Map<String, Object> root = asObject(StrictJsonParser.parse(json));
    check(asList(root.get("accounts")).isEmpty(), "empty accounts");
    Map<String, Object> subgraph = asObject(root.get("evidenceSubgraph"));
    check(asList(subgraph.get("nodes")).isEmpty(), "empty nodes");
    check(asList(subgraph.get("edges")).isEmpty(), "empty edges");
    check(Boolean.FALSE.equals(asObject(root.get("summary")).get("truncated")), "empty not truncated");
  }

  private static void testStaticReadOnlyIsolation(Path forensicsDir) throws IOException {
    check(Files.isDirectory(forensicsDir), "forensics directory exists: " + forensicsDir);
    List<Path> javaFiles;
    try (Stream<Path> stream = Files.walk(forensicsDir)) {
      javaFiles =
          stream
              .filter(Files::isRegularFile)
              .filter(
                  p -> {
                    String name = p.getFileName().toString();
                    return name.startsWith("L116") && name.endsWith(".java");
                  })
              .sorted()
              .toList();
    }
    check(!javaFiles.isEmpty(), "at least one L116 forensics source file exists");

    Set<String> readOnlyJdbcAdapters =
        Set.of("L116LedgerReadOnlyAdapter.java", "L116AuctionMadScorer.java");
    Pattern javaSqlPattern = Pattern.compile("\\bjava\\.sql\\b");
    List<Pattern> forbiddenPatterns =
        List.of(
            Pattern.compile("\\bFairPlayBanStore\\b"),
            Pattern.compile("\\benforceDecision\\b"),
            Pattern.compile("\\bWriteTxn\\b"),
            Pattern.compile("\\bexecuteUpdate\\b"),
            Pattern.compile("\\bexecuteBatch\\b"),
            Pattern.compile("\\bINSERT\\s+INTO\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bUPDATE\\s+[\\w\"`]+\\s+SET\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bDELETE\\s+FROM\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bREPLACE\\s+INTO\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bCREATE\\s+TABLE\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bALTER\\s+TABLE\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bDROP\\s+TABLE\\b", Pattern.CASE_INSENSITIVE),
            Pattern.compile("\\bcom\\.fasterxml\\.jackson\\b"),
            Pattern.compile("\\bcom\\.google\\.gson\\b"),
            Pattern.compile("\\borg\\.json\\b"),
            Pattern.compile("\\bcom\\.alibaba\\.fastjson\\b"));

    for (Path file : javaFiles) {
      String fileName = file.getFileName().toString();
      String content = Files.readString(file, StandardCharsets.UTF_8);
      for (Pattern forbidden : forbiddenPatterns) {
        check(
            !forbidden.matcher(content).find(),
            "forbidden pattern " + forbidden.pattern() + " found in " + fileName);
      }
      if (!readOnlyJdbcAdapters.contains(fileName)) {
        check(
            !javaSqlPattern.matcher(content).find(),
            "forbidden pattern " + javaSqlPattern.pattern() + " found in " + fileName);
      }
    }
  }

  private static RiskReport sampleReport() {
    List<AccountRisk> accounts =
        List.of(
            new AccountRisk(
                "acc-beta",
                80.0,
                0.75,
                RiskLevel.HIGH,
                List.of("AUCTION_WASH", "TAINT_PROPAGATION"),
                300000L,
                400000L),
            new AccountRisk(
                "acc-warehouse",
                95.5,
                0.875,
                RiskLevel.CRITICAL,
                List.of("TAINT_PROPAGATION", "FAN_IN_WAREHOUSE", "TAINT_PROPAGATION"),
                875000L,
                1000000L),
            new AccountRisk(
                "acc-alpha",
                80.0,
                0.625,
                RiskLevel.HIGH,
                List.of("FAN_IN_WAREHOUSE"),
                250000L,
                400000L));

    List<EvidenceNode> nodes =
        List.of(
            new EvidenceNode(
                "acc-warehouse",
                "WAREHOUSE",
                95.5,
                0.875,
                RiskLevel.CRITICAL,
                1000000L,
                120000L,
                List.of("FAN_IN_WAREHOUSE", "TAINT_PROPAGATION")),
            new EvidenceNode(
                "acc-beta",
                "MULE",
                80.0,
                0.75,
                RiskLevel.HIGH,
                400000L,
                350000L,
                List.of("AUCTION_WASH")),
            new EvidenceNode(
                "acc-alpha",
                "SOURCE",
                80.0,
                0.625,
                RiskLevel.HIGH,
                0L,
                400000L,
                List.of("FAN_IN_WAREHOUSE")));

    List<EvidenceEdge> edges =
        List.of(
            new EvidenceEdge("e-3", "acc-beta", "acc-warehouse", "AUCTION", 350000L, 300000L, 1700000003000L, "AUCTION_WASH"),
            new EvidenceEdge("e-1", "acc-alpha", "acc-warehouse", "MAIL", 400000L, 250000L, 1700000001000L, "FAN_IN_WAREHOUSE"),
            new EvidenceEdge("e-2", "acc-alpha", "acc-beta", "TRADE", 200000L, 150000L, 1700000002000L, "TAINT_PROPAGATION"));

    return new RiskReport("rpt-001", 1700000005000L, 18L, accounts, nodes, edges);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asObject(Object value) {
    check(value instanceof Map<?, ?>, "expected JSON object");
    return (Map<String, Object>) value;
  }

  @SuppressWarnings("unchecked")
  private static List<Object> asList(Object value) {
    check(value instanceof List<?>, "expected JSON array");
    return (List<Object>) value;
  }

  private static void expectThrows(Class<? extends Throwable> type, Runnable action, String label) {
    try {
      action.run();
    } catch (Throwable ex) {
      check(type.isInstance(ex), label + " threw " + ex.getClass().getName());
      return;
    }
    throw new AssertionError("Expected " + type.getSimpleName() + " for: " + label);
  }

  private static void check(boolean pass, String label) {
    if (!pass) {
      throw new AssertionError("Assertion failed: " + label);
    }
    assertions++;
  }

  /**
   * Minimal strict RFC 8259 JSON parser used solely for test verification.
   */
  private static final class StrictJsonParser {
    private final String text;
    private int pos;

    private StrictJsonParser(String text) {
      this.text = text;
    }

    static Object parse(String text) {
      StrictJsonParser parser = new StrictJsonParser(text);
      Object value = parser.parseValue();
      parser.skipWhitespace();
      if (parser.pos != text.length()) {
        throw new AssertionError("Trailing JSON content at index " + parser.pos);
      }
      return value;
    }

    private Object parseValue() {
      skipWhitespace();
      if (pos >= text.length()) {
        throw new AssertionError("Unexpected end of JSON");
      }
      char ch = text.charAt(pos);
      return switch (ch) {
        case '{' -> parseObject();
        case '[' -> parseArray();
        case '"' -> parseString();
        case 't' -> parseLiteral("true", Boolean.TRUE);
        case 'f' -> parseLiteral("false", Boolean.FALSE);
        case 'n' -> parseLiteral("null", null);
        default -> parseNumber();
      };
    }

    private Map<String, Object> parseObject() {
      expect('{');
      Map<String, Object> map = new LinkedHashMap<>();
      skipWhitespace();
      if (peek('}')) {
        pos++;
        return map;
      }
      while (true) {
        skipWhitespace();
        String key = parseString();
        skipWhitespace();
        expect(':');
        map.put(key, parseValue());
        skipWhitespace();
        if (peek('}')) {
          pos++;
          return map;
        }
        expect(',');
      }
    }

    private List<Object> parseArray() {
      expect('[');
      List<Object> list = new ArrayList<>();
      skipWhitespace();
      if (peek(']')) {
        pos++;
        return list;
      }
      while (true) {
        list.add(parseValue());
        skipWhitespace();
        if (peek(']')) {
          pos++;
          return list;
        }
        expect(',');
      }
    }

    private String parseString() {
      expect('"');
      StringBuilder sb = new StringBuilder();
      while (pos < text.length()) {
        char ch = text.charAt(pos++);
        if (ch == '"') {
          return sb.toString();
        }
        if (ch < 0x20) {
          throw new AssertionError("Unescaped control character in JSON string: " + (int) ch);
        }
        if (ch == '\\') {
          sb.append(parseEscape());
        } else {
          sb.append(ch);
        }
      }
      throw new AssertionError("Unterminated JSON string");
    }

    private char parseEscape() {
      if (pos >= text.length()) {
        throw new AssertionError("Unterminated JSON escape");
      }
      char esc = text.charAt(pos++);
      return switch (esc) {
        case '"', '\\', '/' -> esc;
        case 'b' -> '\b';
        case 'f' -> '\f';
        case 'n' -> '\n';
        case 'r' -> '\r';
        case 't' -> '\t';
        case 'u' -> parseUnicodeEscape();
        default -> throw new AssertionError("Invalid JSON escape: \\" + esc);
      };
    }

    private char parseUnicodeEscape() {
      if (pos + 4 > text.length()) {
        throw new AssertionError("Truncated \\u escape");
      }
      String hex = text.substring(pos, pos + 4);
      pos += 4;
      return (char) Integer.parseInt(hex, 16);
    }

    private Object parseLiteral(String literal, Object value) {
      if (!text.startsWith(literal, pos)) {
        throw new AssertionError("Expected " + literal + " at " + pos);
      }
      pos += literal.length();
      return value;
    }

    private Number parseNumber() {
      int start = pos;
      if (peek('-')) {
        pos++;
      }
      if (peek('0')) {
        pos++;
      } else {
        requireDigits();
      }
      boolean floating = false;
      if (peek('.')) {
        floating = true;
        pos++;
        requireDigits();
      }
      if (peek('e') || peek('E')) {
        floating = true;
        pos++;
        if (peek('+') || peek('-')) {
          pos++;
        }
        requireDigits();
      }
      String raw = text.substring(start, pos);
      if (floating) {
        return Double.valueOf(raw);
      }
      return Long.valueOf(raw);
    }

    private void requireDigits() {
      int start = pos;
      while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
        pos++;
      }
      if (pos == start) {
        throw new AssertionError("Expected digit at " + pos);
      }
    }

    private void skipWhitespace() {
      while (pos < text.length()) {
        char ch = text.charAt(pos);
        if (ch == ' ' || ch == '\t' || ch == '\n' || ch == '\r') {
          pos++;
        } else {
          return;
        }
      }
    }

    private boolean peek(char expected) {
      return pos < text.length() && text.charAt(pos) == expected;
    }

    private void expect(char expected) {
      if (!peek(expected)) {
        throw new AssertionError("Expected '" + expected + "' at " + pos);
      }
      pos++;
    }
  }
}
