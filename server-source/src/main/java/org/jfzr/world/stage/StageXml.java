/* 【模块职责】按物理 BOM 和 XML 直属父子关系读取关卡；不靠文件名猜测 ID，不把嵌套节点误认作同级标量。
 * 【上游入口与下游输出】UniversalStageCatalog 读取 Resource/Common/Database；产出单文件字段树、源哈希及有限标量。
 * 【线程模型与不变量】仅在加载线程使用；禁用外部实体、DTD 和网络；逐文件释放字段树，保留精确的纳秒表示。
 * 【安全修改指南（供人类与轻量 AI 阅读）】改变编码或数值范围时同步覆盖 BOM、损坏文件和重复变换字段回归。
 */

package org.jfzr.world.stage;

import java.io.ByteArrayInputStream;
import java.io.InputStreamReader;
import java.math.BigDecimal;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import javax.xml.stream.XMLStreamException;
import org.jfzr.util.SecureXml;
import org.xml.sax.InputSource;
import org.xml.sax.SAXException;

final class StageXml {
  private final StageNode.Reader reader;
  private final MessageDigest sourceDigest;
  private final long maxFileBytes;

  StageXml() throws Exception {
    this(SecureXml.DEFAULT_MAX_FILE_BYTES, SecureXml.DEFAULT_MAX_ELEMENT_DEPTH);
  }

  StageXml(long maxFileBytes, int maxElementDepth) throws Exception {
    if (maxFileBytes <= 0L) {
      throw new IllegalArgumentException("Stage XML max file bytes must be positive: " + maxFileBytes);
    }
    this.maxFileBytes = maxFileBytes;
    reader = new StageNode.Reader(maxElementDepth);
    sourceDigest = MessageDigest.getInstance("SHA-256");
  }

  static StageXml newReader() {
    try {
      return new StageXml();
    } catch (Exception unavailable) {
      throw new IllegalStateException("Cannot initialize the stage XML parser", unavailable);
    }
  }

  record Parsed(StageNode root, String codec, String digest) {}

  Parsed parse(Path file) throws Exception {
    byte[] data = SecureXml.readRegularFileBytes(file, maxFileBytes);
    Encoding encoding = encodingOf(data);
    int prefix = encoding.prefix();
    try (var bytes = new ByteArrayInputStream(data, prefix, data.length - prefix)) {
      var input = new InputSource(bytes);
      // For an endian-marked declaration without a BOM, let SAX check the declared encoding itself.
      if (encoding != UTF16_LE_XML && encoding != UTF16_BE_XML) {
        input.setEncoding(encoding.charset().name());
      }
      if (encoding.isUtf32()) {
        checkUtf32Declaration(data, encoding);
        input.setCharacterStream(new InputStreamReader(bytes, encoding.charset().newDecoder()));
      }
      var root = reader.read(input);
      if (!"allm".equals(root.tag)) {
        throw new IllegalArgumentException("Not an AllM document: " + file);
      }
      var container = root.first;
      if (container == null || container.next != null) {
        throw new IllegalArgumentException("Expected exactly one top-level definition: " + file);
      }
      var digest = HexFormat.of().formatHex(sourceDigest.digest(data));
      return new Parsed(container, encoding.charset().name(), digest);
    }
  }

  private record Encoding(Charset charset, int prefix) {
    boolean isUtf32() {
      return charset.name().startsWith("UTF-32");
    }
  }

  // A SAX character stream cannot notice a declaration that contradicts its physical UTF-32 order.
  // Read START_DOCUMENT only; the normal stage parser still validates the complete original stream.
  private static void checkUtf32Declaration(byte[] data, Encoding encoding) throws Exception {
    String declared = readUtf32Declaration(data, encoding);
    int prefix = encoding.prefix();
    if (declared == null) {
      if (prefix == 0) {
        throw new SAXException("Unmarked UTF-32 stage XML needs an endian-qualified declaration");
      }
      return;
    }
    boolean genericWithBom = prefix > 0 && declared.equalsIgnoreCase("UTF-32");
    if (!genericWithBom && !declared.equalsIgnoreCase(encoding.charset().name())) {
      throw new SAXException("Stage XML declaration " + declared + " conflicts with " + encoding.charset());
    }
  }

  private static String readUtf32Declaration(byte[] data, Encoding encoding) throws Exception {
    var factory = SecureXml.newXmlInputFactory(SecureXml.DEFAULT_MAX_ELEMENT_DEPTH);
    int prefix = encoding.prefix();
    var bytes = new ByteArrayInputStream(data, prefix, data.length - prefix);
    try (var text = new InputStreamReader(bytes, encoding.charset().newDecoder())) {
      var header = factory.createXMLStreamReader(text);
      try {
        return header.getCharacterEncodingScheme();
      } finally {
        header.close();
      }
    } catch (XMLStreamException malformed) {
      throw new SAXException("Malformed UTF-32 stage XML declaration", malformed);
    }
  }

  private static final Encoding UTF8 = new Encoding(StandardCharsets.UTF_8, 0);
  private static final Encoding UTF8_BOM = new Encoding(StandardCharsets.UTF_8, 3);
  private static final Encoding UTF16_LE = new Encoding(StandardCharsets.UTF_16LE, 2);
  private static final Encoding UTF16_BE = new Encoding(StandardCharsets.UTF_16BE, 2);
  private static final Encoding UTF16_LE_XML = new Encoding(StandardCharsets.UTF_16LE, 0);
  private static final Encoding UTF16_BE_XML = new Encoding(StandardCharsets.UTF_16BE, 0);
  private static final byte[] LE_DECL = "<?xml".getBytes(StandardCharsets.UTF_16LE);
  private static final byte[] BE_DECL = "<?xml".getBytes(StandardCharsets.UTF_16BE);
  private static final Encoding UTF32_LE = new Encoding(Charset.forName("UTF-32LE"), 4);
  private static final Encoding UTF32_BE = new Encoding(Charset.forName("UTF-32BE"), 4);

  private static final Encoding UTF32_LE_XML = new Encoding(UTF32_LE.charset(), 0);
  private static final Encoding UTF32_BE_XML = new Encoding(UTF32_BE.charset(), 0);

  private static boolean hasXmlDeclaration(byte[] data, byte[] tag, int characterByte) {
    if (data.length < tag.length + 2 || !java.util.Arrays.equals(data, 0, tag.length, tag, 0, tag.length)) {
      return false;
    }
    int whitespace = data[tag.length + characterByte];
    return data[tag.length + 1 - characterByte] == 0
        && (whitespace == ' ' || whitespace == '\t' || whitespace == '\n' || whitespace == '\r');
  }

  private static Encoding encodingOf(byte[] data) {
    if (data.length >= 4) {
      int signature = (data[0] & 255) << 24 | (data[1] & 255) << 16
          | (data[2] & 255) << 8 | data[3] & 255;
      if (signature == 0x3c003f00 && hasXmlDeclaration(data, LE_DECL, 0)) {
        return UTF16_LE_XML;
      }
      if (signature == 0x003c003f && hasXmlDeclaration(data, BE_DECL, 1)) {
        return UTF16_BE_XML;
      }
      if (signature == 0x3c000000) {
        return UTF32_LE_XML;
      }
      if (signature == 0x0000003c) {
        return UTF32_BE_XML;
      }
      if (signature == 0xfffe0000) {
        return UTF32_LE;
      }
      if (signature == 0x0000feff) {
        return UTF32_BE;
      }
    }
    if (data.length >= 2 && data[0] == (byte) 0xff && data[1] == (byte) 0xfe) {
      return UTF16_LE;
    }
    if (data.length >= 2 && data[0] == (byte) 0xfe && data[1] == (byte) 0xff) {
      return UTF16_BE;
    }
    if (data.length >= 3 && data[0] == (byte) 0xef && data[1] == (byte) 0xbb && data[2] == (byte) 0xbf) {
      return UTF8_BOM;
    }
    return UTF8;
  }

  static List<StageNode> children(StageNode parent, String tag) {
    if (parent == null || parent.first == null) {
      return List.of();
    }
    var items = new ArrayList<StageNode>();
    for (var child = parent.first; child != null; child = child.next) {
      if (tag == null || tag.equals(child.tag)) {
        items.add(child);
      }
    }
    return items;
  }

  static StageNode child(StageNode parent, String tag) {
    if (parent == null) {
      return null;
    }
    for (var child = parent.first; child != null; child = child.next) {
      if (tag.equals(child.tag)) {
        return child;
      }
    }
    return null;
  }

  static List<StageNode> rows(StageNode parent, String tag) {
    return children(child(parent, tag), "item");
  }

  static String field(StageNode parent, String tag) {
    StageNode item = child(parent, tag);
    return item == null ? "" : item.value.strip();
  }

  static String required(StageNode parent, String tag) {
    String value = field(parent, tag);
    if (value.isEmpty()) {
      throw new IllegalArgumentException("Missing or blank " + tag);
    }
    return value;
  }

  static Set<String> strings(StageNode parent, String tag) {
    Set<String> result = new LinkedHashSet<>();
    for (var entry : rows(parent, tag)) {
      var value = entry.value.strip();
      if (!value.isEmpty()) {
        result.add(value);
      }
    }
    return result;
  }

  static boolean flag(StageNode parent, String tag) {
    return switch (field(parent, tag).toLowerCase(java.util.Locale.ROOT)) {
      case "true", "1" -> true;
      case "", "false", "0" -> false;
      default -> throw new IllegalArgumentException("Not a boolean: " + tag);
    };
  }

  static int number(StageNode parent, String tag, int absent) {
    String raw = field(parent, tag);
    return raw.isEmpty() ? absent : Integer.parseInt(raw);
  }

  static double decimal(String text) {
    double value = Double.parseDouble(text);
    if (!Double.isFinite(value) || !Float.isFinite((float) value)) {
      throw new IllegalArgumentException("Non-finite stage scalar");
    }
    return value;
  }

  static long nanos(StageNode parent, String tag, boolean disabledAllowed) {
    String value = field(parent, tag);
    if (value.isEmpty()) {
      return 0;
    }
    BigDecimal seconds = new BigDecimal(value);
    if (disabledAllowed && seconds.compareTo(BigDecimal.ONE.negate()) == 0) {
      return 0;
    }
    if (seconds.signum() < 0) {
      throw new IllegalArgumentException("Negative duration: " + tag);
    }
    return seconds.movePointRight(9).longValueExact();
  }

  static double[] components(String text) {
    if (!text.startsWith("(") || !text.endsWith(")")) {
      throw new IllegalArgumentException("Malformed stage vector: " + text);
    }
    int end = text.length() - 1;
    int count = 1;
    for (int offset = 1; offset < end; offset++) {
      if (text.charAt(offset) == ',') {
        count++;
      }
    }
    // Parse the original slices, including empty components, without a copy of the whole tuple.
    double[] values = new double[count];
    int start = 1;
    for (int index = 0; index < count - 1; index++) {
      int comma = text.indexOf(',', start);
      values[index] = decimal(text.substring(start, comma).strip());
      start = comma + 1;
    }
    values[count - 1] = decimal(text.substring(start, end).strip());
    return values;
  }

  static StageGraph.Point point(String text) {
    var values = components(text);
    if (values.length != 2) {
      throw new IllegalArgumentException("Not a float2: " + text);
    }
    return new StageGraph.Point(values[0], values[1]);
  }

  static StageGraph.Vector vector(String text) {
    var values = components(text);
    if (values.length != 3) {
      throw new IllegalArgumentException("Not a float3: " + text);
    }
    return new StageGraph.Vector(values[0], values[1], values[2]);
  }

  static int[] intPair(StageNode element, String name, String errorMessage) {
    var parts = components(required(element, name));
    if (parts.length != 2 || parts[0] != (int) parts[0] || parts[1] != (int) parts[1]) {
      throw new IllegalArgumentException(errorMessage);
    }
    return new int[] {(int) parts[0], (int) parts[1]};
  }
}
