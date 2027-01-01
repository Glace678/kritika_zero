/* 【模块职责】验证 SdbEconomyXml 的路径越界、内外软链、流式体积上限、深度上限与 XXE 防护。
 * 【上游入口与下游输出】同包直接调用 SdbEconomyXml.read(Path, String) 与 read(InputStream)。
 * 【线程模型与不变量】独占临时目录并自动清理；文件与流双入口均须在超限时立即熔断。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 SdbEconomyXml 读取逻辑后运行本测试。
 */

package org.jfzr.economy;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.concurrent.atomic.AtomicLong;
import org.jfzr.util.SecureXml;
import org.xml.sax.SAXParseException;

public final class SdbEconomyXmlSecurityTest {
  private static final String VALID_XML = "<allm><Recipes><Id value=\"R1\"/></Recipes></allm>";
  private static final String XXE_XML =
      "<!DOCTYPE allm [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>"
          + "<allm><Recipes><Id value=\"&xxe;\"/></Recipes></allm>";

  private SdbEconomyXmlSecurityTest() {}

  public static void main(String[] args) throws Exception {
    Path workspace = Files.createTempDirectory("economy-xml-sec-");
    try {
      verifySymlinksAndEscapeRejected(workspace);
      verifyOversizedFileAndUnboundedStreamRejected(workspace);
      verifyDeepNestingAndXxeRejected();
      System.out.println("PASS SdbEconomyXmlSecurityTest");
    } finally {
      deleteTree(workspace);
    }
  }

  private static void verifySymlinksAndEscapeRejected(Path workspace) throws Exception {
    Path db = Files.createDirectory(workspace.resolve("db"));
    Path outside = workspace.resolve("outside.xml");
    Path inside = db.resolve("inside.xml");
    Files.writeString(outside, VALID_XML, StandardCharsets.UTF_8);
    Files.writeString(inside, VALID_XML, StandardCharsets.UTF_8);

    Files.createSymbolicLink(db.resolve("ext.xml"), outside);
    Files.createSymbolicLink(db.resolve("int.xml"), inside);
    Path subDir = Files.createDirectory(db.resolve("sub"));
    Files.writeString(subDir.resolve("nested.xml"), VALID_XML, StandardCharsets.UTF_8);
    Files.createSymbolicLink(db.resolve("sublink"), subDir);

    var root = SdbEconomyXml.read(db, "inside.xml");
    require("allm".equals(root.getTagName()), "valid economy XML should load");

    expectThrows(IOException.class, () -> SdbEconomyXml.read(db, "ext.xml"));
    expectThrows(IOException.class, () -> SdbEconomyXml.read(db, "int.xml"));
    expectThrows(IOException.class, () -> SdbEconomyXml.read(db, "sublink/nested.xml"));
    expectThrows(IOException.class, () -> SdbEconomyXml.read(db, "../outside.xml"));
    expectThrows(IOException.class, () -> SdbEconomyXml.read(db, "sub"));
  }

  private static void verifyOversizedFileAndUnboundedStreamRejected(Path workspace)
      throws Exception {
    Path db = Files.createDirectory(workspace.resolve("db-size"));
    Path huge = db.resolve("huge.xml");
    try (var raf = new RandomAccessFile(huge.toFile(), "rw")) {
      raf.setLength(SecureXml.DEFAULT_MAX_FILE_BYTES + 1L);
    }
    expectThrows(IllegalArgumentException.class, () -> SdbEconomyXml.read(db, "huge.xml"));

    // Unbounded stream must fail during streaming without reading beyond limit + 1
    AtomicLong produced = new AtomicLong();
    byte[] prefix = "<allm>".getBytes(StandardCharsets.UTF_8);
    InputStream infinite =
        new InputStream() {
          private int idx;

          @Override
          public int read() {
            produced.incrementAndGet();
            return idx < prefix.length ? prefix[idx++] : 'a';
          }
        };
    long limit = 2048L;
    expectThrows(IllegalArgumentException.class, () -> SdbEconomyXml.read(infinite, limit));
    require(
        produced.get() <= limit + 1L,
        "economy stream should abort at limit+1, got " + produced.get());
  }

  private static void verifyDeepNestingAndXxeRejected() {
    var deep = new StringBuilder(500 * 7 + 32);
    for (int i = 0; i < 500; i++) {
      deep.append("<n>");
    }
    for (int i = 0; i < 500; i++) {
      deep.append("</n>");
    }
    byte[] deepBytes = deep.toString().getBytes(StandardCharsets.UTF_8);
    expectThrows(
        SAXParseException.class,
        () -> SdbEconomyXml.read(new ByteArrayInputStream(deepBytes)));
    expectThrows(
        SAXParseException.class,
        () -> SdbEconomyXml.read(new ByteArrayInputStream(XXE_XML.getBytes(StandardCharsets.UTF_8))));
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
