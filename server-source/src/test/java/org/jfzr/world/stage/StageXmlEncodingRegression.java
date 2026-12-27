/* 【模块职责】核对关卡 XML 的真实编码、BOM、声明、原字节摘要与损坏输入的拒收。
 * 【上下游】由现役 StageSpawnFieldsRegression 使用，直接调用生产 StageXml 入口。
 * 【不变量】不猜测无声明的无 BOM UTF-32，验证失败不污染同一读取器的下一项。 */
package org.jfzr.world.stage;

import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

final class StageXmlEncodingRegression {
  private StageXmlEncodingRegression() {}

  public static void main(String[] args) throws Exception {
    checkUtf32(Charset.forName(args[0]), args[1]);
  }

  static void run() throws Exception {
    formatBoundaries();
    checkDeclaredEndian(StandardCharsets.UTF_16LE);
    checkDeclaredEndian(StandardCharsets.UTF_16BE);
    for (String name : new String[]{"UTF-32LE", "UTF-32BE"}) {
      for (String mode : new String[]{"explicit", "bom", "generic", "opposite", "other", "unmarked"}) {
        checkUtf32(Charset.forName(name), mode);
      }
    }
  }

  private static void checkUtf32(Charset physical, String mode) throws Exception {
    boolean bom = !mode.equals("explicit") && !mode.equals("unmarked");
    String declared = switch (mode) {
      case "explicit", "bom" -> physical.name();
      case "generic" -> "UTF-32";
      case "opposite" -> physical.name().endsWith("LE") ? "UTF-32BE" : "UTF-32LE";
      case "other" -> "UTF-8";
      case "unmarked" -> "";
      default -> throw new IllegalArgumentException("unknown regression mode");
    };
    String header = declared.isEmpty() ? "" : "<?xml version='1.0' encoding='" + declared + "'?>";
    String body = "<allm><Stage><Id value='雪&amp;河🐉'/></Stage></allm>";
    byte[] bytes = ((bom ? "\uFEFF" : "") + header + body).getBytes(physical);
    Path file = Files.createTempFile("stage-utf32-", ".xml");
    boolean valid = mode.equals("explicit") || mode.equals("generic") || mode.equals("bom");
    try {
      Files.write(file, bytes);
      var reader = new StageXml();
      try {
        var result = reader.parse(file);
        require(valid, "contradiction or unmarked source accepted: " + mode);
        var digest = java.security.MessageDigest.getInstance("SHA-256").digest(bytes);
        require(result.codec().equals(physical.name()) && StageXml.field(result.root(), "Id").equals("雪&河🐉")
            && java.util.HexFormat.of().formatHex(digest).equals(result.digest()), "wrong UTF-32 data");
      } catch (java.io.IOException | org.xml.sax.SAXException refused) {
        if (valid) {
          throw new AssertionError("valid declared UTF-32 source rejected", refused);
        }
      }
      Files.writeString(file, body);
      require(StageXml.field(reader.parse(file).root(), "Id").equals("雪&河🐉"), "reader did not recover");
      System.out.println("UTF32 " + physical + " " + mode + " observed expected valid=" + valid);
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static void formatBoundaries() throws Exception {
    Path file = Files.createTempFile("stage-value-formats-", ".xml");
    try {
      var reader = new StageXml();
      String sample = "<allm><item type='T' unused='skip'><!--ignored--><v value=' 雪&amp;光🐉 '/>"
          + "<v value='second'/><nested><v value='hidden'/></nested><empty/></item></allm>";
      Charset[] encodings = {StandardCharsets.UTF_8, StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE,
          Charset.forName("UTF-32LE"), Charset.forName("UTF-32BE")};
      for (var charset : encodings) {
        byte[] data = ("\uFEFF" + sample).getBytes(charset);
        Files.write(file, data);
        var parsed = reader.parse(file);
        require(parsed.codec().equals(charset.name()), "physical BOM was not retained");
        var digest = java.security.MessageDigest.getInstance("SHA-256").digest(data);
        require(java.util.HexFormat.of().formatHex(digest).equals(parsed.digest()), "original digest changed");
        require(parsed.root().type.equals("T") && StageXml.child(parsed.root(), "v").value.equals(" 雪&光🐉 "),
            "lost direct value, duplicate order or decoded entities");
        boolean direct = StageXml.children(parsed.root(), "v").size() == 2;
        require(direct && StageXml.field(parsed.root(), "empty").isEmpty(),
            "nested value leaked or absent attribute changed");
      }
      rejectTruncatedUtf32(reader, file, sample);
      Files.writeString(file, "<allm><a/><b/></allm>");
      try {
        reader.parse(file);
        throw new AssertionError("multiple definitions accepted");
      } catch (IllegalArgumentException expected) {
        require(expected.getMessage().contains("exactly one"), "wrong multi-definition rejection");
      }
      Files.writeString(file, sample);
      require(reader.parse(file).root().tag.equals("item"), "previous rejection contaminated the next document");
    } finally {
      Files.delete(file);
    }
  }

  static void checkDeclaredEndian(Charset encoding) throws Exception {
    var reader = new StageXml();
    var file = Files.createTempFile("stage-endian-declaration-", ".xml");
    try {
      String head = "<?xml version='1.0' encoding='" + encoding.name() + "'?>";
      String body = "<allm><Definition><Id value='雪&amp;河🐉'/></Definition></allm>";
      byte[] raw = (head + body).getBytes(encoding);
      Files.write(file, raw);
      var independent = javax.xml.parsers.DocumentBuilderFactory.newDefaultInstance().newDocumentBuilder();
      var dom = independent.parse(new java.io.ByteArrayInputStream(raw));
      var id = (org.w3c.dom.Element) dom.getElementsByTagName("Id").item(0);
      String expected = id.getAttribute("value");
      StageXml.Parsed parsed;
      try {
        parsed = reader.parse(file);
      } catch (java.io.IOException | org.xml.sax.SAXException failure) {
        throw new AssertionError("valid explicit " + encoding.name() + " without a BOM was refused", failure);
      }
      var expectedDigest = java.security.MessageDigest.getInstance("SHA-256").digest(raw);
      require(parsed.codec().equals(encoding.name()) && StageXml.field(parsed.root(), "Id").equals(expected)
          && parsed.digest().equals(java.util.HexFormat.of().formatHex(expectedDigest)), "declared-endian data");
      Files.write(file, (head.replace(encoding.name(), "UTF-8") + body).getBytes(encoding));
      try {
        reader.parse(file);
        throw new AssertionError("a contradictory physical encoding was accepted");
      } catch (java.io.IOException | org.xml.sax.SAXException expectedFailure) {
        require(expectedFailure.getMessage() != null, "missing encoding mismatch error");
      }
      Files.write(file, raw);
      require(reader.parse(file).digest().equals(parsed.digest()), "failed reads cannot pollute the next digest");
      System.out.println("DECLARED_ENDIAN " + encoding.name() + " same fields and exact source SHA");
    } finally {
      Files.deleteIfExists(file);
    }
  }

  private static void rejectTruncatedUtf32(StageXml reader, Path file, String sample) throws Exception {
    for (String name : new String[]{"UTF-32LE", "UTF-32BE"}) {
      byte[] physical = ("\uFEFF" + sample).getBytes(Charset.forName(name));
      Files.write(file, java.util.Arrays.copyOf(physical, physical.length - 1));
      try {
        reader.parse(file);
        throw new AssertionError("accepted truncated " + name);
      } catch (java.io.IOException | org.xml.sax.SAXException expected) {
        require(expected.getMessage() != null, "missing truncation reason");
      }
    }
  }

  private static void require(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError(label);
    }
  }
}
