import java.io.StringReader;
import java.nio.file.Files;
import org.jfzr.data.LoginConfigurationSource;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.jfzr.protocol.EventConfigurationCodec;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

/**
 * 回归验证 EventConfigXmlReader.readXmlScalar 与登录协议编码器的标量契约一致性：
 * 拦截非有限 float/double 与越界 32 位整数，并保留合法边界、缺省回退与非数字格式异常语义。
 */
public final class EventConfigXmlScalarValidationRegression {
  private static int assertions;

  private EventConfigXmlScalarValidationRegression() {}

  public static void main(String[] args) throws Exception {
    verifySourceTextIsNotAnAttribute();
    verifyInvalidFloatsRejected();
    verifyInvalidDoublesRejected();
    verifyOutOfRangeIntsRejected();
    verifyValidBoundariesParseAndEncode();
    verifyBlankMissingDefaultsAndMalformedText();
    System.out.println(
        "PASS EventConfigXmlScalarValidationRegression (" + assertions + " assertions)");
  }

  private static void verifySourceTextIsNotAnAttribute() throws Exception {
    String literal = "<caption x=\"a&b\"> & 'unpaired";
    String instruction = "a=\"do not rewrite & literal < glyph";
    var root = Files.createTempDirectory("event-source-text-");
    var common = Files.createDirectory(root.resolve("Common"));
    var directory = Files.createDirectory(common.resolve("Database"));
    var file = directory.resolve("EventInfo.xml");
    try {
      String xml = "<allm><Event><item desc=\"A & B < C &amp; D\"><?label " + instruction
          + "?><![CDATA[" + literal + "]]></item></Event></allm>";
      Files.writeString(file, xml);
      var source = LoginConfigurationSource.read(root.toString(), 4);
      Element row = source.records().get(0);
      check(source.repairedAttributes() == 1, "count the one repaired attribute only");
      check(row.getAttribute("desc").equals("A & B < C & D"), "preserve real attribute repairs");
      check(row.getFirstChild().getNodeValue().equals(instruction), "keep processing-instruction data");
      check(row.getTextContent().equals(literal), "keep literal CDATA");
    } finally {
      Files.deleteIfExists(file);
      Files.delete(directory);
      Files.delete(common);
      Files.delete(root);
    }
  }

  private static void verifyInvalidFloatsRejected() throws Exception {
    for (String badFloat : List.of("NaN", "Infinity", "-Infinity", "1e40", "-1e40")) {
      Element xml = parseXml(eventXml("0", badFloat, "0.5"));
      expectIllegalArgument(
          () -> EventConfigurationCodec.configurationFromXml(4, xml, defaultValues(null)),
          "Native configuration requires finite float",
          "畸形 float=" + badFloat);
    }
  }

  private static void verifyInvalidDoublesRejected() throws Exception {
    for (String badDouble : List.of("NaN", "Infinity", "-Infinity", "1e400")) {
      Element xml = parseXml(eventXml("0", "1.5", badDouble));
      expectIllegalArgument(
          () -> EventConfigurationCodec.configurationFromXml(4, xml, defaultValues(null)),
          "Native configuration requires finite double",
          "畸形 double=" + badDouble);
    }
  }

  private static void verifyOutOfRangeIntsRejected() throws Exception {
    for (String badInt : List.of("5000000000", "-2147483649", "4294967296")) {
      Element xml = parseXml(noticeXml(badInt));
      expectIllegalArgument(
          () -> EventConfigurationCodec.configurationFromXml(8, xml, defaultValues(null)),
          "Native configuration requires 32-bit integer",
          "越界 int=" + badInt);
    }
  }

  private static void verifyValidBoundariesParseAndEncode() throws Exception {
    for (String validInt : List.of("-2147483648", "0", "4294967295")) {
      Element notice = parseXml(noticeXml(validInt));
      Map<String, Object> parsedNotice =
          EventConfigurationCodec.configurationFromXml(8, notice, defaultValues(null));
      Object duration = parsedNotice.get("DurationSecond");
      check(duration instanceof Long, "DurationSecond 应保持 Long 装箱类型: " + validInt);
      check(
          ((Long) duration).longValue() == Long.parseLong(validInt),
          "DurationSecond 数值应与输入一致: " + validInt);
      byte[] encodedNotice = EventConfigurationCodec.eventNoticeInfos(List.of(parsedNotice));
      check(encodedNotice.length > 0, "合法公告边界应成功编码: " + validInt);
    }

    String[][] validFloatDoubles =
        new String[][] {
          {"-2147483648", "3.4028235E38", "1.7976931348623157E308"},
          {"4294967295", "0.0", "0.0"},
          {"1", "-3.4028235E38", "-1.7976931348623157E308"}
        };
    for (String[] row : validFloatDoubles) {
      Element event = parseXml(eventXml(row[0], row[1], row[2]));
      Map<String, Object> parsedEvent =
          EventConfigurationCodec.configurationFromXml(4, event, defaultValues(null));
      check(parsedEvent.get("Order") instanceof Long, "Order 应保持 Long 装箱类型");
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> effects = (List<Map<String, Object>>) parsedEvent.get("Effects");
      Map<String, Object> effect = effects.get(0);
      check(effect.get("MonsterExp") instanceof Double, "MonsterExp 应保持 Double 装箱类型");
      @SuppressWarnings("unchecked")
      List<Map<String, Object>> dropInfos =
          (List<Map<String, Object>>) effect.get("ItemDropInfos");
      check(
          dropInfos.get(0).get("DropNothingProbablity") instanceof Double,
          "DropNothingProbablity 应保持 Double 装箱类型");
      byte[] encodedEvent = EventConfigurationCodec.eventInfos(List.of(parsedEvent));
      check(encodedEvent.length > 0, "合法活动浮点与双精度边界应成功编码");
    }
  }

  private static void verifyBlankMissingDefaultsAndMalformedText() throws Exception {
    Map<String, String> missingCalls = new LinkedHashMap<>();
    Element blankEvent = parseXml(eventXml("   ", "  ", ""));
    Map<String, Object> parsedBlank =
        EventConfigurationCodec.configurationFromXml(4, blankEvent, defaultValues(missingCalls));
    check(
        "int".equals(missingCalls.get("Order")),
        "空白 int 应回退到 XmlDefaults.missing");
    check(
        "float".equals(missingCalls.get("Effects[].MonsterExp")),
        "空白 float 应回退到 XmlDefaults.missing");
    check(
        "double".equals(missingCalls.get("Effects[].ItemDropInfos[].DropNothingProbablity")),
        "空白 double 应回退到 XmlDefaults.missing");
    check(
        EventConfigurationCodec.eventInfos(List.of(parsedBlank)).length > 0,
        "空白回退默认值应能正常编码");

    Element missingNotice =
        parseXml(
            "<Notice>"
                + "<Id value=\"n-missing\"/>"
                + "<StartDateTime value=\"2026-01-01 00:00:00\"/>"
                + "<EndDateTime value=\"2026-01-02 00:00:00\"/>"
                + "</Notice>");
    Map<String, String> missingNoticeCalls = new LinkedHashMap<>();
    EventConfigurationCodec.configurationFromXml(
        8, missingNotice, defaultValues(missingNoticeCalls));
    check(
        "int".equals(missingNoticeCalls.get("DurationSecond")),
        "缺失 int 应回退到 XmlDefaults.missing");

    expectNumberFormat(
        () ->
            EventConfigurationCodec.configurationFromXml(
                8, parseXml(noticeXml("abc")), defaultValues(null)),
        "非数字 int 文本 abc");
    expectNumberFormat(
        () ->
            EventConfigurationCodec.configurationFromXml(
                4, parseXml(eventXml("0", "abc", "0.5")), defaultValues(null)),
        "非数字 float 文本 abc");
    expectNumberFormat(
        () ->
            EventConfigurationCodec.configurationFromXml(
                4, parseXml(eventXml("0", "1.0", "abc")), defaultValues(null)),
        "非数字 double 文本 abc");
  }

  private static String eventXml(String order, String monsterExp, String dropNothingProb) {
    return "<Event>"
        + "<Order value=\""
        + order
        + "\"/>"
        + "<Id value=\"ev-scalar\"/>"
        + "<Effects>"
        + "<Effect>"
        + "<MonsterExp value=\""
        + monsterExp
        + "\"/>"
        + "<ItemDropInfos>"
        + "<ItemDropInfo>"
        + "<DropNothingProbablity value=\""
        + dropNothingProb
        + "\"/>"
        + "</ItemDropInfo>"
        + "</ItemDropInfos>"
        + "</Effect>"
        + "</Effects>"
        + "</Event>";
  }

  private static String noticeXml(String durationSecond) {
    return "<Notice>"
        + "<Id value=\"notice-scalar\"/>"
        + "<DurationSecond value=\""
        + durationSecond
        + "\"/>"
        + "<StartDateTime value=\"2026-01-01 00:00:00\"/>"
        + "<EndDateTime value=\"2026-01-02 00:00:00\"/>"
        + "</Notice>";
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
      throw new AssertionError("预期抛出 IllegalArgumentException(" + expectedMessage + ") 但成功返回: " + label);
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
