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
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.IntStream;
import org.xml.sax.InputSource;

/** The stage parser must keep the first direct field even if later duplicates are nonempty. */
public final class StageSpawnFieldsRegression {
  private StageSpawnFieldsRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length == 2 && args[0].equals("--publish-exit")) {
      interruptPublication(Integer.parseInt(args[1]));
      return;
    }
    if (args.length == 2 && args[0].equals("--serial-exit")) {
      serialExit(args[1]);
      return;
    }
    if (args.length == 2 && args[0].equals("--batch-exit")) {
      batchExit(args[1]);
      return;
    }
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
    interruptPublication(1);
    interruptPublication(240);
    for (var point : List.of("before", "first", "last")) {
      serialExit(point);
    }
    if (Runtime.getRuntime().availableProcessors() >= 6) {
      cancelSiblings("reader");
      cancelSiblings("consumer");
      for (var route : List.of("reader-wrapper", "consumer-wrapper", "reader-fatal", "between-files", "owner")) {
        batchExit(route);
      }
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

  private static void interruptPublication(int stopAt) {
    var files = IntStream.range(0, 240).mapToObj(i -> Path.of(Integer.toString(i))).toList();
    var received = new AtomicInteger();
    try {
      org.jfzr.data.OrderedXmlBatch.visit(files, () -> file -> file, file -> {
        if (received.incrementAndGet() == stopAt) {
          Thread.currentThread().interrupt();
        }
      });
      throw new AssertionError("cancelled final consumer reported success");
    } catch (CancellationException stopped) {
      require(Thread.currentThread().isInterrupted(), "caller lost interrupt at publication");
      require(received.get() == stopAt, "published additional values after cancellation: " + received.get());
    } finally {
      Thread.interrupted(); // Do not leak this isolated test flag into the next registered case.
    }
    System.out.println("PUBLISH_EXIT consumed=" + received.get() + "/" + files.size());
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

  private static void batchExit(String route) {
    require(Runtime.getRuntime().availableProcessors() >= 6, "parallel fixture requires sibling readers");
    if (route.equals("between-files")) {
      cancelBetweenFiles();
    } else if (route.equals("owner")) {
      interruptOwner();
    } else {
      originalFailure(route);
    }
    System.out.println("BATCH_EXIT " + route + " exact");
  }

  private static void originalFailure(String route) {
    var files = List.of(Path.of("first"), Path.of("second"), Path.of("third"), Path.of("fourth"));
    var wrapped = new CompletionException("authored failure", new IllegalStateException("inner detail"));
    var fatal = new AssertionError("authored invariant failed");
    Throwable expected = wrapped;
    if (route.equals("reader-fatal")) {
      expected = fatal;
    }
    try {
      org.jfzr.data.OrderedXmlBatch.visit(files, () -> p -> {
        if (route.equals("reader-fatal")) {
          throw fatal;
        }
        if (route.equals("reader-wrapper")) {
          throw wrapped;
        }
        return p;
      }, p -> {
        throw wrapped;
      });
      throw new IllegalStateException("collector accepted a deliberate failure");
    } catch (RuntimeException | AssertionError raised) {
      require(raised == expected, "catalog replaced the original " + route);
    }
  }

  private static void cancelBetweenFiles() {
    var entered = new CountDownLatch(1);
    var interrupted = new AtomicInteger();
    var reopened = new AtomicInteger();
    var expected = new IllegalStateException("first file was refused");
    var files = IntStream.range(0, 240).mapToObj(i -> Path.of(Integer.toString(i))).toList();
    try {
      org.jfzr.data.OrderedXmlBatch.read(files, () -> path -> {
        if (path.toString().equals("0")) {
          awaitSibling(entered);
          throw expected;
        }
        if (Thread.currentThread().isInterrupted()) {
          reopened.incrementAndGet();
          return path;
        }
        entered.countDown();
        try {
          new CountDownLatch(1).await(450, TimeUnit.MILLISECONDS);
        } catch (InterruptedException closed) {
          interrupted.incrementAndGet();
          Thread.currentThread().interrupt();
        }
        return path;
      });
      throw new AssertionError("first file was not refused");
    } catch (IllegalStateException failure) {
      require(failure == expected, "group replaced the first failure");
    }
    require(interrupted.get() > 0, "sibling did not close its current file after interruption");
    require(reopened.get() == 0, "an interrupted group opened another file");
  }

  private static void awaitSibling(CountDownLatch entered) {
    try {
      require(entered.await(3, TimeUnit.SECONDS), "reader did not start");
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("test caller cancelled", failure);
    }
  }

  private static void interruptOwner() {
    var started = new CountDownLatch(1);
    var stopped = new AtomicInteger();
    var outcome = new AtomicReference<Throwable>();
    var files = List.of(Path.of("one"), Path.of("two"), Path.of("three"), Path.of("four"));
    var owner = Thread.ofPlatform().start(() -> {
      try {
        org.jfzr.data.OrderedXmlBatch.read(files, () -> path -> {
          started.countDown();
          try {
            new CountDownLatch(1).await(500, TimeUnit.MILLISECONDS);
          } catch (InterruptedException closed) {
            stopped.incrementAndGet();
            Thread.currentThread().interrupt();
          }
          return path;
        });
      } catch (IllegalStateException failure) {
        if (Thread.currentThread().isInterrupted()) {
          outcome.set(failure.getCause());
        }
      }
    });
    awaitSibling(started);
    owner.interrupt();
    try {
      owner.join(4000);
    } catch (InterruptedException failure) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("test was interrupted", failure);
    }
    require(!owner.isAlive() && outcome.get() instanceof InterruptedException && stopped.get() > 0,
        "interrupted owner silently waited for and published the remaining files");
  }

  private static void serialExit(String point) {
    var paths = List.of(Path.of("first"), Path.of("second"), Path.of("last"));
    var opened = new AtomicInteger();
    var consumed = new AtomicInteger();
    if (point.equals("before")) {
      Thread.currentThread().interrupt();
    }
    try {
      org.jfzr.data.OrderedXmlBatch.visit(paths, () -> path -> {
        opened.incrementAndGet();
        if (path.toString().equals(point)) {
          Thread.currentThread().interrupt();
        }
        return path;
      }, path -> consumed.incrementAndGet());
      throw new AssertionError("cancelled serial owner published a complete batch: " + point);
    } catch (CancellationException expected) {
      require(Thread.currentThread().isInterrupted(), "serial owner interrupt was cleared");
    } finally {
      Thread.interrupted();
    }
    int expectedOpen = point.equals("before") ? 0 : paths.indexOf(Path.of(point)) + 1;
    int expectedConsumed = Math.max(0, expectedOpen - 1);
    require(opened.get() == expectedOpen && consumed.get() == expectedConsumed,
        "interrupted serial reader opened or published another document: " + point);
    System.out.printf("SERIAL EXIT %s opened=%d consumed=%d%n", point, opened.get(), consumed.get());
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
