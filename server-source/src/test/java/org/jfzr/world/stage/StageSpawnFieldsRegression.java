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
import java.util.stream.IntStream;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.CountDownLatch;
import org.xml.sax.InputSource;

/** The stage parser must keep the first direct field even if later duplicates are nonempty. */
public final class StageSpawnFieldsRegression {
  private StageSpawnFieldsRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && args[0].equals("--cancel-after-failure")) {
      cancelSiblings(args[1]);
      return;
    }
    if (args.length == 2 && args[0].equals("--declared-endian")) {
      checkDeclaredEndian(Charset.forName(args[1]));
      return;
    }
    run();
  }

  static void run() throws Exception {
    formatBoundaries();
    checkDeclaredEndian(StandardCharsets.UTF_16LE);
    checkDeclaredEndian(StandardCharsets.UTF_16BE);
    orderedConsumption();
    if (Runtime.getRuntime().availableProcessors() >= 6) {
      cancelSiblings("reader");
      cancelSiblings("consumer");
    }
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

  private static void checkDeclaredEndian(Charset encoding) throws Exception {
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

  private static void cancelSiblings(String source) {
    if (!source.equals("reader") && !source.equals("consumer")) {
      throw new IllegalArgumentException("Use reader or consumer");
    }
    require(Runtime.getRuntime().availableProcessors() >= 6, "parallel fixture requires at least two readers");
    var siblingStarted = new CountDownLatch(1);
    var observed = new AtomicInteger();
    var active = new AtomicInteger();
    var expected = new IllegalStateException(source + " did not accept the catalog");
    var files = IntStream.range(0, 8).mapToObj(i -> Path.of(Integer.toString(i))).toList();
    try {
      org.jfzr.data.OrderedXmlBatch.visit(files,
          () -> file -> cancelledRead(file, source, expected, siblingStarted, observed, active),
          value -> {
            throw expected;
          });
      throw new AssertionError("failed builder returned success");
    } catch (IllegalStateException failure) {
      require(failure == expected, "primary failure was replaced");
    }
    require(active.get() == 0, "worker still active after return");
    require(observed.get() > 0, "ordinary siblings drained instead of being interrupted");
    System.out.printf("CANCELLED %s interrupted=%d active=%d%n", source, observed.get(), active.get());
  }

  private static Path cancelledRead(Path file, String source, IllegalStateException expected,
      CountDownLatch started, AtomicInteger observed,
      AtomicInteger active) {
    active.incrementAndGet();
    try {
      if (!file.toString().equals("0")) {
        started.countDown();
        // Bound the old implementation as well; correctness is the observed interrupt, not elapsed time.
        new CountDownLatch(1).await(420, TimeUnit.MILLISECONDS);
        return file;
      }
      require(started.await(4, TimeUnit.SECONDS), "sibling did not enter its read");
      if (source.equals("reader")) {
        throw expected;
      }
      return file;
    } catch (InterruptedException interrupted) {
      observed.incrementAndGet();
      Thread.currentThread().interrupt();
      throw new IllegalStateException("catalog read interrupted", interrupted);
    } finally {
      active.decrementAndGet();
    }
  }

  private static void orderedConsumption() {
    var files = IntStream.range(0, 257)
        .mapToObj(index -> Path.of(Integer.toString(index))).toList();
    var live = new AtomicInteger();
    var high = new AtomicInteger();
    var projected = new java.util.ArrayList<Integer>();
    org.jfzr.data.OrderedXmlBatch.<Integer>visit(files, () -> path -> {
      high.accumulateAndGet(live.incrementAndGet(), Math::max);
      return Integer.valueOf(path.toString());
    }, value -> {
      require(value == projected.size(), "projection out of source order");
      projected.add(value);
      live.decrementAndGet();
    });
    require(live.get() == 0 && projected.size() == files.size(), "lost or retained a completed projection");
    require(high.get() <= 48, "unbounded project-ahead: " + high.get());
    System.out.println("ORDERED_SOURCE files=" + files.size() + " peak_unconsumed=" + high.get());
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
