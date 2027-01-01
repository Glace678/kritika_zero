/* 【模块职责】验证 CombatXml 与 RegisteredProjectileCatalog 的软链、体积、深度与 XXE 防护边界。
 * 【上游入口与下游输出】同包直接调用 CombatXml.load/parseBytes 与 RegisteredProjectileCatalog.rates。
 * 【线程模型与不变量】独占临时目录并自动清理；合法 BOM 解码语义保持不变，恶意样本必须熔断。
 * 【安全修改指南（供人类与轻量 AI 阅读）】变更 CombatXml 或投射物目录路径校验后运行本测试。
 */

package org.jfzr.combat;

import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import org.jfzr.util.SecureXml;
import org.xml.sax.SAXParseException;

public final class CombatXmlSecurityTest {
  private static final String XXE =
      "<!DOCTYPE root [<!ENTITY xxe SYSTEM \"file:///etc/passwd\">]><allm><Name value=\"&xxe;\"/></allm>";

  private CombatXmlSecurityTest() {}

  public static void main(String[] args) throws Exception {
    Path workspace = Files.createTempDirectory("combat-xml-sec-");
    try {
      verifyCombatXmlSymlinksRejected(workspace);
      verifyCombatXmlOversizedRejected(workspace);
      verifyCombatXmlDeepNestingAndXxeRejected();
      verifyProjectileCatalogRejectsSymlinkAndAcceptsRegular(workspace);
      System.out.println("PASS CombatXmlSecurityTest");
    } finally {
      deleteTree(workspace);
    }
  }

  private static void verifyCombatXmlSymlinksRejected(Path workspace) throws Exception {
    Path dir = Files.createDirectory(workspace.resolve("combat-dir"));
    Path outside = workspace.resolve("outside.xml");
    Path inside = dir.resolve("inside.xml");
    Files.writeString(outside, "<allm><Name value=\"secret\"/></allm>", StandardCharsets.UTF_8);
    Files.writeString(inside, "<allm><Name value=\"ok\"/></allm>", StandardCharsets.UTF_8);

    Path extLink = Files.createSymbolicLink(dir.resolve("ext.xml"), outside);
    Path intLink = Files.createSymbolicLink(dir.resolve("int.xml"), inside);

    require("ok".equals(CombatXml.val(CombatXml.load(inside), "Name")), "valid file should load");
    expectThrows(IOException.class, () -> CombatXml.load(extLink));
    expectThrows(IOException.class, () -> CombatXml.load(intLink));
    expectThrows(IOException.class, () -> CombatXml.load(dir));
  }

  private static void verifyCombatXmlOversizedRejected(Path workspace) throws Exception {
    Path huge = workspace.resolve("huge-combat.xml");
    try (var raf = new RandomAccessFile(huge.toFile(), "rw")) {
      raf.setLength(SecureXml.DEFAULT_MAX_FILE_BYTES + 1L);
    }
    expectThrows(IllegalArgumentException.class, () -> CombatXml.load(huge));

    Path medium = workspace.resolve("medium-combat.xml");
    Files.writeString(medium, "<allm>" + "x".repeat(2048) + "</allm>", StandardCharsets.UTF_8);
    expectThrows(IllegalArgumentException.class, () -> CombatXml.load(medium, 512L));
  }

  private static void verifyCombatXmlDeepNestingAndXxeRejected() {
    var deep = new StringBuilder(500 * 7 + 16);
    for (int i = 0; i < 500; i++) {
      deep.append("<n>");
    }
    for (int i = 0; i < 500; i++) {
      deep.append("</n>");
    }
    byte[] deepBytes = deep.toString().getBytes(StandardCharsets.UTF_8);
    expectThrows(SAXParseException.class, () -> CombatXml.parseBytes(deepBytes));
    expectThrows(
        SAXParseException.class,
        () -> CombatXml.parseBytes(XXE.getBytes(StandardCharsets.UTF_8)));
  }

  private static void verifyProjectileCatalogRejectsSymlinkAndAcceptsRegular(Path workspace)
      throws Exception {
    String projectileXml =
        "<allm><Projectiles><item type=\"Apple::Projectile\">"
            + "<Id value=\"P1\"/><Type value=\"ATTACK\"/>"
            + "<SkillIds value=\"S1\"/><AttackPowerRate value=\"1.5\"/>"
            + "</item></Projectiles></allm>";
    String manifestXml =
        "<allm><ProjectileList type=\"array\">"
            + "<item type=\"resource\" value=\"/Database/Projectile/P.xml\"/>"
            + "</ProjectileList></allm>";

    // 1. Valid regular file succeeds
    Path goodRoot = Files.createDirectory(workspace.resolve("good-proj"));
    Path goodDb = Files.createDirectories(goodRoot.resolve("Common/Database/Projectile"));
    Files.writeString(goodRoot.resolve("Common/Database/ProjectileList.xml"), manifestXml, StandardCharsets.UTF_8);
    Files.writeString(goodDb.resolve("P.xml"), projectileXml, StandardCharsets.UTF_8);
    var rates = RegisteredProjectileCatalog.rates(goodRoot);
    require(List.of(1.5).equals(rates.get("S1")), "valid projectile catalog should load");

    // 2. External symlink rejected at catalog resolution AND CombatXml.load
    Path outside = workspace.resolve("evil-proj.xml");
    Files.writeString(outside, projectileXml, StandardCharsets.UTF_8);
    Path badRoot = Files.createDirectory(workspace.resolve("bad-proj"));
    Path badProjDir = Files.createDirectories(badRoot.resolve("Common/Database/Projectile"));
    Files.writeString(badRoot.resolve("Common/Database/ProjectileList.xml"), manifestXml, StandardCharsets.UTF_8);
    Path symlink = Files.createSymbolicLink(badProjDir.resolve("P.xml"), outside);

    expectThrows(IOException.class, () -> CombatXml.load(symlink));
    expectThrows(IllegalStateException.class, () -> RegisteredProjectileCatalog.rates(badRoot));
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
