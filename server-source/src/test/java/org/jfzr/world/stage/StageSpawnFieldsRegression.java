/* 【模块职责】核查关卡 XML 的编码、直属字段、重复优先级与损坏文档的正常拒收。
 * 【上游入口与输出】关卡图回归先跑本例，使用隔离小样本，不读取人物或存档。
 * 【不变量】物理 BOM、空值、原顺序与明确错误都须保留。
 * 【修改指南】字段树改动后同时比对原始 568 份关卡、181 个注册图与实际波次。 */
package org.jfzr.world.stage;

import java.io.StringReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.xml.sax.InputSource;

/** The stage parser must keep the first direct field even if later duplicates are nonempty. */
public final class StageSpawnFieldsRegression {
  private StageSpawnFieldsRegression() {}

  public static void main(String[] ignored) throws Exception { run(); }

  static void run() throws Exception {
    formatBoundaries();
    nestedSiblings();
    coordinateBoundaries();
    String fields = "<Position value='  (1,2)  '/><Direction value='(0,0,1)'/><NpcId value='One'/>";
    var simple = StageSpawnFields.read(xml(fields));
    require(!simple.duplicateGeometry() && simple.position().equals("(1,2)")
        && simple.direction().equals("(0,0,1)") && simple.requiredNpc().equals("One"), "direct fields");
    require(simple.action().isEmpty() && simple.location().isEmpty() && simple.team().isEmpty(), "defaults");
    var dup = StageSpawnFields.read(xml(fields + "<Position value='(9,8)'/><Direction value='(0,1,0)'/>"
        + "<NpcId value='Two'/><TeamId value=''/><TeamId value='Late'/><DefaultActionId value='Idle'/>"
        + "<nested><LocationId value='not-direct'/></nested>"));
    require(dup.duplicateGeometry() && dup.position().equals(simple.position())
        && dup.direction().equals(simple.direction()) && dup.requiredNpc().equals("One"), "first wins");
    require(dup.team().isEmpty() && dup.action().equals("Idle") && dup.location().isEmpty(), "first blank/nested");
    try {
      StageSpawnFields.read(xml("<Position value=''/>" + fields));
      throw new AssertionError("the first blank position was replaced by a later position");
    } catch (IllegalArgumentException expected) {
      require(expected.getMessage().equals("Missing or blank Position"), "specific rejection");
    }
  }
  private static void coordinateBoundaries() {
    double[] values = StageXml.components("(-0.0, 1e-2 ,+7.5,0x1.0p1)");
    require(values.length == 4 && Double.doubleToRawLongBits(values[0]) == Long.MIN_VALUE,
        "lost negative zero or tuple length");
    require(values[1] == 0.01 && values[2] == 7.5 && values[3] == 2, "changed a valid number");
    for (String invalid : new String[]{"()", "(1,)", "(,2)", "(1,,2)", "(NaN,0)", "(1e99,0)", "1,2"}) {
      try {
        StageXml.components(invalid);
        throw new AssertionError("accepted an invalid coordinate: " + invalid);
      } catch (IllegalArgumentException expected) {
        require(expected.getMessage() != null, "missing rejection reason");
      }
    }
  }

  private static void nestedSiblings() throws Exception {
    var root = xml("<area><a/><b><n/><m/></b><c/></area><empty/><next><leaf/></next>");
    var area = root.first;
    var empty = area.next;
    var next = empty.next;
    require(area.tag.equals("area") && empty.tag.equals("empty") && next.tag.equals("next")
        && next.next == null && empty.first == null, "outer sibling links");
    var middle = area.first.next;
    require(area.first.tag.equals("a") && middle.tag.equals("b") && middle.next.tag.equals("c")
        && middle.next.next == null, "children following a closed branch");
    require(middle.first.tag.equals("n") && middle.first.next.tag.equals("m")
        && middle.first.next.next == null && next.first.tag.equals("leaf")
        && next.first.next == null, "a cousin must never appear in its neighbour's child list");
  }

  private static void formatBoundaries() throws Exception {
    Path file = Files.createTempFile("stage-value-formats-", ".xml");
    try {
      var reader = new StageXml();
      String sample = "<allm><item type='T' unused='skip'><!--ignored--><v value=' 雪&amp;光 '/>"
          + "<v value='second'/><nested><v value='hidden'/></nested><empty/></item></allm>";
      Charset[] encodings = {StandardCharsets.UTF_8, StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE};
      for (var charset : encodings) {
        byte[] data = ("\uFEFF" + sample).getBytes(charset);
        Files.write(file, data);
        var parsed = reader.parse(file);
        require(parsed.codec().equals(charset.name()), "physical BOM was not retained");
        require(parsed.root().type.equals("T") && StageXml.child(parsed.root(), "v").value.equals(" 雪&光 "),
            "lost direct value, duplicate order or decoded entities");
        boolean direct = StageXml.children(parsed.root(), "v").size() == 2;
        require(direct && StageXml.field(parsed.root(), "empty").isEmpty(),
            "nested value leaked or absent attribute changed");
      }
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

  private static StageNode xml(String fields) throws Exception {
    return new StageNode.Reader().read(new InputSource(new StringReader("<item>" + fields + "</item>")));
  }
  private static void require(boolean ok, String label) {
    if (!ok) {
      throw new AssertionError(label);
    }
  }
}
