/* 【模块职责】验证 SecureXml 的常规文件校验、FIFO 非阻塞拒收、流式字节上限与安全 XML 工厂属性。
 * 【上游入口与下游输出】独立 main 入口直接调用 org.jfzr.util.SecureXml，使用临时目录完成全边界校验。
 * 【线程模型与不变量】独占临时目录并自动清理；超大文件与无界流必须在流式阶段立即熔断。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 SecureXml 默认上限或工厂属性后同步运行本测试。
 */

package org.jfzr.util;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.xml.sax.InputSource;
import org.xml.sax.SAXParseException;
import org.xml.sax.helpers.DefaultHandler;

public final class SecureXmlTest {
  private static final String XXE_PAYLOAD =
      "<!DOCTYPE root [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><root>&xxe;</root>";

  private SecureXmlTest() {}

  public static void main(String[] args) throws Exception {
    Path workspace = Files.createTempDirectory("secure-xml-test-");
    try {
      verifyValidFileAndNesting(workspace);
      verifySymlinksAndDirectoryRejected(workspace);
      verifyFifoRejectedWithoutBlocking(workspace);
      verifyOversizedSparseFileRejected(workspace);
      verifyUnboundedStreamAbortsWithoutFullRead();
      verifyDeepNestingAndXxeRejected();
      System.out.println("PASS SecureXmlTest");
    } finally {
      deleteTree(workspace);
    }
  }

  private static void verifyValidFileAndNesting(Path workspace) throws Exception {
    Path root = Files.createDirectory(workspace.resolve("root"));
    Path xml = root.resolve("valid.xml");
    String nested64 = buildNestedXml(64);
    Files.writeString(xml, nested64, StandardCharsets.UTF_8);

    Path resolved = SecureXml.resolveRegularFileUnderRoot(root, "valid.xml");
    require(resolved.equals(xml.toRealPath()), "valid file should resolve");
    byte[] bytes = SecureXml.readRegularFileBytes(resolved);
    require(bytes.length == nested64.length(), "read bytes length mismatch");

    var doc = SecureXml.newDocumentBuilderFactory()
        .newDocumentBuilder()
        .parse(new InputSource(new StringReader(nested64)));
    require("n".equals(doc.getDocumentElement().getTagName()), "depth-64 DOM should parse");
    SecureXml.newSaxParser().parse(new InputSource(new StringReader(nested64)), new DefaultHandler());
  }

  private static void verifySymlinksAndDirectoryRejected(Path workspace) throws Exception {
    Path root = Files.createDirectory(workspace.resolve("sym-root"));
    Path outside = workspace.resolve("outside.xml");
    Path inside = root.resolve("inside.xml");
    Files.writeString(outside, "<root/>", StandardCharsets.UTF_8);
    Files.writeString(inside, "<root/>", StandardCharsets.UTF_8);

    Path externalLink = Files.createSymbolicLink(root.resolve("ext.xml"), outside);
    Path internalLink = Files.createSymbolicLink(root.resolve("int.xml"), inside);
    Path subDir = Files.createDirectory(root.resolve("sub"));

    expectThrows(IOException.class, () -> SecureXml.readRegularFileBytes(externalLink));
    expectThrows(IOException.class, () -> SecureXml.readRegularFileBytes(internalLink));
    expectThrows(IOException.class, () -> SecureXml.readRegularFileBytes(subDir));
    expectThrows(IOException.class, () -> SecureXml.resolveRegularFileUnderRoot(root, "ext.xml"));
    expectThrows(IOException.class, () -> SecureXml.resolveRegularFileUnderRoot(root, "int.xml"));
    expectThrows(IOException.class, () -> SecureXml.resolveRegularFileUnderRoot(root, "../outside.xml"));
    expectThrows(IOException.class, () -> SecureXml.resolveRegularFileUnderRoot(root, "sub"));
  }

  private static void verifyFifoRejectedWithoutBlocking(Path workspace) throws Exception {
    Path fifo = workspace.resolve("pipe.xml");
    Process mkfifo = new ProcessBuilder("mkfifo", fifo.toString()).start();
    require(mkfifo.waitFor(5, TimeUnit.SECONDS) && mkfifo.exitValue() == 0, "mkfifo failed");
    expectThrows(IOException.class, () -> SecureXml.readRegularFileBytes(fifo));
    expectThrows(IOException.class, () -> SecureXml.openBoundedRegularFileStream(fifo, 1024));
  }

  private static void verifyOversizedSparseFileRejected(Path workspace) throws Exception {
    Path huge = workspace.resolve("huge.xml");
    try (var raf = new RandomAccessFile(huge.toFile(), "rw")) {
      raf.setLength(SecureXml.DEFAULT_MAX_FILE_BYTES + 1L);
    }
    expectThrows(IllegalArgumentException.class, () -> SecureXml.readRegularFileBytes(huge));
    expectThrows(
        IllegalArgumentException.class,
        () -> SecureXml.openBoundedRegularFileStream(huge, SecureXml.DEFAULT_MAX_FILE_BYTES));
  }

  private static void verifyUnboundedStreamAbortsWithoutFullRead() throws Exception {
    AtomicLong bytesProduced = new AtomicLong();
    InputStream infinite =
        new InputStream() {
          @Override
          public int read() {
            bytesProduced.incrementAndGet();
            return 'a';
          }

          @Override
          public int read(byte[] b, int off, int len) {
            for (int i = 0; i < len; i++) {
              b[off + i] = 'a';
            }
            bytesProduced.addAndGet(len);
            return len;
          }
        };

    long limit = 4096L;
    try (InputStream bounded = SecureXml.boundedInputStream(infinite, limit)) {
      expectThrows(
          IllegalArgumentException.class,
          () -> {
            byte[] buf = new byte[1024];
            while (bounded.read(buf) != -1) {
              // consume until limit trips
            }
          });
    }
    require(
        bytesProduced.get() == limit + 1L,
        "bounded stream should stop immediately at limit+1, got " + bytesProduced.get());
  }

  private static void verifyDeepNestingAndXxeRejected() throws Exception {
    String deep500 = buildNestedXml(500);
    expectThrows(
        SAXParseException.class,
        () ->
            SecureXml.newDocumentBuilderFactory()
                .newDocumentBuilder()
                .parse(new InputSource(new StringReader(deep500))));
    expectThrows(
        SAXParseException.class,
        () ->
            SecureXml.newSaxParser()
                .parse(new InputSource(new StringReader(deep500)), new DefaultHandler()));

    expectThrows(
        SAXParseException.class,
        () ->
            SecureXml.newDocumentBuilderFactory()
                .newDocumentBuilder()
                .parse(new ByteArrayInputStream(XXE_PAYLOAD.getBytes(StandardCharsets.UTF_8))));
    expectThrows(
        SAXParseException.class,
        () ->
            SecureXml.newSaxParser()
                .parse(
                    new ByteArrayInputStream(XXE_PAYLOAD.getBytes(StandardCharsets.UTF_8)),
                    new DefaultHandler()));
  }

  private static String buildNestedXml(int depth) {
    var sb = new StringBuilder(depth * 7);
    for (int i = 0; i < depth; i++) {
      sb.append("<n>");
    }
    for (int i = 0; i < depth; i++) {
      sb.append("</n>");
    }
    return sb.toString();
  }

  @FunctionalInterface
  private interface Action {
    void run() throws Exception;
  }

  private static <T extends Throwable> void expectThrows(Class<T> expected, Action action) {
    try {
      action.run();
    } catch (Throwable actual) {
      if (expected.isInstance(actual)) {
        return;
      }
      throw new AssertionError("Expected " + expected.getName() + " but got " + actual, actual);
    }
    throw new AssertionError("Expected " + expected.getName() + " but succeeded");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }

  private static void deleteTree(Path root) throws IOException {
    try (var walk = Files.walk(root)) {
      for (Path p : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(p);
      }
    }
  }
}
