/* 【模块职责】验证 StageXml 与 StageNode.Tree 的软链、体积上限、元素嵌套深度上限与 XXE 防护。
 * 【上游入口与下游输出】同包直接调用 StageXml.parse，校验异常后读取器仍可恢复解析合法关卡文档。
 * 【线程模型与不变量】独占临时目录并自动清理；保留原有 BOM/声明校验与 SHA-256 摘要语义。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 StageXml 或 StageNode 解析边界后同步运行本测试。
 */

package org.jfzr.world.stage;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import org.jfzr.util.SecureXml;
import org.xml.sax.SAXException;
import org.xml.sax.SAXParseException;

public final class StageXmlSecurityTest {
  private static final String VALID_STAGE = "<allm><Stage><Id value=\"S01\"/></Stage></allm>";
  private static final String XXE_STAGE =
      "<!DOCTYPE allm [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]>"
          + "<allm><Stage><Id value=\"&xxe;\"/></Stage></allm>";

  private StageXmlSecurityTest() {}

  public static void main(String[] args) throws Exception {
    Path workspace = Files.createTempDirectory("stage-xml-sec-");
    try {
      verifySymlinksAndDirectoryRejected(workspace);
      verifyOversizedFileRejected(workspace);
      verifyDeepNestingAndXxeRejected(workspace);
      System.out.println("PASS StageXmlSecurityTest");
    } finally {
      deleteTree(workspace);
    }
  }

  private static void verifySymlinksAndDirectoryRejected(Path workspace) throws Exception {
    Path dir = Files.createDirectory(workspace.resolve("stage-dir"));
    Path outside = workspace.resolve("outside.xml");
    Path inside = dir.resolve("inside.xml");
    Files.writeString(outside, VALID_STAGE, StandardCharsets.UTF_8);
    Files.writeString(inside, VALID_STAGE, StandardCharsets.UTF_8);

    Path extLink = Files.createSymbolicLink(dir.resolve("ext.xml"), outside);
    Path intLink = Files.createSymbolicLink(dir.resolve("int.xml"), inside);

    var reader = new StageXml();
    require("S01".equals(StageXml.field(reader.parse(inside).root(), "Id")), "valid stage failed");
    expectThrows(IOException.class, () -> reader.parse(extLink));
    expectThrows(IOException.class, () -> reader.parse(intLink));
    expectThrows(IOException.class, () -> reader.parse(dir));
  }

  private static void verifyOversizedFileRejected(Path workspace) throws Exception {
    Path huge = workspace.resolve("huge-stage.xml");
    try (var raf = new RandomAccessFile(huge.toFile(), "rw")) {
      raf.setLength(SecureXml.DEFAULT_MAX_FILE_BYTES + 1L);
    }
    var reader = new StageXml();
    expectThrows(IllegalArgumentException.class, () -> reader.parse(huge));

    Path medium = workspace.resolve("medium-stage.xml");
    Files.writeString(
        medium,
        "<allm><Stage><Id value=\"" + "A".repeat(1024) + "\"/></Stage></allm>",
        StandardCharsets.UTF_8);
    var smallLimitReader = new StageXml(256L, SecureXml.DEFAULT_MAX_ELEMENT_DEPTH);
    expectThrows(IllegalArgumentException.class, () -> smallLimitReader.parse(medium));
  }

  private static void verifyDeepNestingAndXxeRejected(Path workspace) throws Exception {
    var reader = new StageXml();
    Path deepFile = workspace.resolve("deep-500.xml");
    var xml = new StringBuilder(500 * 7 + 64);
    xml.append("<allm><Stage>");
    for (int i = 0; i < 500; i++) {
      xml.append("<n>");
    }
    for (int i = 0; i < 500; i++) {
      xml.append("</n>");
    }
    xml.append("</Stage></allm>");
    Files.writeString(deepFile, xml.toString(), StandardCharsets.UTF_8);
    expectThrows(SAXException.class, () -> reader.parse(deepFile));

    Path xxeFile = workspace.resolve("xxe.xml");
    Files.writeString(xxeFile, XXE_STAGE, StandardCharsets.UTF_8);
    expectThrows(SAXParseException.class, () -> reader.parse(xxeFile));

    // Reader must remain usable after rejections
    Path validFile = workspace.resolve("valid-after.xml");
    Files.writeString(validFile, VALID_STAGE, StandardCharsets.UTF_8);
    require(
        "S01".equals(StageXml.field(reader.parse(validFile).root(), "Id")),
        "StageXml reader failed to recover after security rejection");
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
