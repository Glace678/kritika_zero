import java.io.StringReader;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.protocol.EventConfigurationCodec;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

/**
 * 回归验证 EventConfigXmlReader.readXmlVector 与登录协议编码器的 32 位整数向量契约一致性：
 * 在 configurationFromXml 入口即拦截越界 int2 分量，并保留合法边界、缺省回退与格式异常语义。
 */
public final class EventConfigXmlVectorValidationRegression {
  private static int assertions;

  private EventConfigXmlVectorValidationRegression() {}

  public static void main(String[] args) throws Exception {
    verifyValidBoundaryVectorsParseAndEncode();
    verifyOutOfRangeVectorsRejected();
    verifyMissingDefaultsAndMalformedVectors();
    System.out.println(
        "PASS EventConfigXmlVectorValidationRegression (" + assertions + " assertions)");
  }

  private static void verifyValidBoundaryVectorsParseAndEncode() throws Exception {
    String[][] validPairs =
        new String[][] {
          {"-2147483648", "0"},
          {"0", "4294967295"},
          {"-2147483648", "4294967295"},
          {"4294967295", "-2147483648"},
          {" 0 ", " 0 "}
        };
    for (String[] pair : validPairs) {
      String literal = "(" + pair[0] + "," + pair[1] + ")";
      Element xml = parseXml(eventXmlWithLevelRange(literal));
      Map<String, Object> parsed =
          EventConfigurationCodec.configurationFromXml(4, xml, defaultValues(null));
      Object levelRange = parsed.get("LevelRange");
      check(levelRange instanceof List, "LevelRange 应返回 List: " + literal);
      @SuppressWarnings("unchecked")
      List<Object> components = (List<Object>) levelRange;
      check(components.size() == 2, "LevelRange 应包含 2 个分量: " + literal);
      check(components.get(0) instanceof Long, "第 1 分量应保持 Long 装箱类型: " + literal);
      check(components.get(1) instanceof Long, "第 2 分量应保持 Long 装箱类型: " + literal);
      check(
          ((Long) components.get(0)).longValue() == Long.parseLong(pair[0].trim()),
          "第 1 分量数值应与输入一致: " + literal);
      check(
          ((Long) components.get(1)).longValue() == Long.parseLong(pair[1].trim()),
          "第 2 分量数值应与输入一致: " + literal);
      byte[] encoded = EventConfigurationCodec.eventInfos(List.of(parsed));
      check(encoded.length > 0, "合法 int2 边界应成功编码: " + literal);
    }
  }

  private static void verifyOutOfRangeVectorsRejected() throws Exception {
    List<String> outOfRangeValues =
        List.of(
            "-2147483649",
            "4294967296",
            String.valueOf(Long.MAX_VALUE),
            String.valueOf(Long.MIN_VALUE));
    for (String badValue : outOfRangeValues) {
      Element firstBad = parseXml(eventXmlWithLevelRange("(" + badValue + ",0)"));
      expectIllegalArgument(
          () -> EventConfigurationCodec.configurationFromXml(4, firstBad, defaultValues(null)),
          "Native configuration requires 32-bit integer",
          "越界 int2 首分量=" + badValue);

      Element secondBad = parseXml(eventXmlWithLevelRange("(0," + badValue + ")"));
      expectIllegalArgument(
          () -> EventConfigurationCodec.configurationFromXml(4, secondBad, defaultValues(null)),
          "Native configuration requires 32-bit integer",
          "越界 int2 次分量=" + badValue);
    }
  }

  private static void verifyMissingDefaultsAndMalformedVectors() throws Exception {
    Map<String, String> missingCalls = new LinkedHashMap<>();
    Element missingAttr = parseXml("<Event><Id value=\"ev-vec-missing\"/><LevelRange/></Event>");
    Map<String, Object> parsedMissing =
        EventConfigurationCodec.configurationFromXml(4, missingAttr, defaultValues(missingCalls));
    check(
        "int2".equals(missingCalls.get("LevelRange")),
        "缺失 value 属性的 int2 应回退到 XmlDefaults.missing");
    check(
        EventConfigurationCodec.eventInfos(List.of(parsedMissing)).length > 0,
        "缺失 int2 回退默认值应能正常编码");

    for (String badBrackets : List.of("1,2", "(1,2", "1,2)", "")) {
      Element xml = parseXml(eventXmlWithLevelRange(badBrackets));
      expectIllegalArgument(
          () -> EventConfigurationCodec.configurationFromXml(4, xml, defaultValues(null)),
          "Native configuration requires XML int2",
          "非法括号 int2=" + badBrackets);
    }

    for (String badDims : List.of("()", "(1)", "(1,2,3)", "(1,2,)")) {
      Element xml = parseXml(eventXmlWithLevelRange(badDims));
      expectIllegalArgument(
          () -> EventConfigurationCodec.configurationFromXml(4, xml, defaultValues(null)),
          "Invalid event configuration vector dimension",
          "非法维度 int2=" + badDims);
    }

    expectNumberFormat(
        () ->
            EventConfigurationCodec.configurationFromXml(
                4, parseXml(eventXmlWithLevelRange("(abc,1)")), defaultValues(null)),
        "非数字 int2 文本 (abc,1)");
  }

  private static String eventXmlWithLevelRange(String levelRange) {
    return "<Event>"
        + "<Order value=\"0\"/>"
        + "<Id value=\"ev-vector\"/>"
        + "<LevelRange value=\""
        + levelRange
        + "\"/>"
        + "</Event>";
  }

  private static Element parseXml(String xml) throws Exception {
    DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
    return factory.newDocumentBuilder()
        .parse(new InputSource(new StringReader(xml)))
        .getDocumentElement();
  }

  private static EventConfigurationCodec.XmlDefaults defaultValues(Map<String, String> recorder) {
    return (key, kind) -> {
      if (recorder != null) {
        recorder.put(key, kind);
      }
      return switch (kind) {
        case "int" -> 0L;
        case "float", "double" -> 0.0d;
        case "bool" -> Boolean.FALSE;
        case "int2" -> List.of(0L, 0L);
        case "string" -> key.endsWith("DateTime") ? "2026-01-01 00:00:00" : "";
        default -> throw new IllegalArgumentException("未知默认类型: " + kind);
      };
    };
  }

  private static void expectIllegalArgument(
      ThrowingRunnable action, String expectedMessage, String label) throws Exception {
    try {
      action.run();
      throw new AssertionError(
          "预期抛出 IllegalArgumentException(" + expectedMessage + ") 但成功返回: " + label);
    } catch (IllegalArgumentException expected) {
      String message = expected.getMessage();
      check(
          message != null && message.contains(expectedMessage),
          label + " 异常文案不匹配，实际=" + message + ", 预期包含=" + expectedMessage);
    }
  }

  private static void expectNumberFormat(ThrowingRunnable action, String label) throws Exception {
    try {
      action.run();
      throw new AssertionError("预期抛出 NumberFormatException 但成功返回: " + label);
    } catch (NumberFormatException expected) {
      assertions++;
    }
  }

  private static void check(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
    assertions++;
  }

  @FunctionalInterface
  private interface ThrowingRunnable {
    void run() throws Exception;
  }
}
