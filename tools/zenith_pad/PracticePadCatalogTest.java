/*
 * 【模块职责】在隔离生成的 XML 片段上验证职业表、重复归属字段、精确匹配和 32 位标识。
 * 【上游入口与下游输出】单独和 PracticePadCatalog 编译；运行结束只打印通过摘要。
 * 【线程模型与不变量】单线程、无存档；临时目录只包含本进程新建的合成测试片段。
 * 【安全修改指南（供人类与轻量 AI 阅读）】拒绝冲突归属，不能以第一个节点兜底；保留真实表独立复算门槛。
 */
package org.jfzr.combat;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import org.w3c.dom.Element;

public final class PracticePadCatalogTest {
  private static final String OWNER = "<OwnerClassType value='Role'/>";
  private static final String LIST =
      "<UsableClassTypeList><item value='RoleA'/><item value='RoleB '/></UsableClassTypeList>";

  private PracticePadCatalogTest() {}

  @FunctionalInterface
  interface Operation {
    void run() throws Exception;
  }

  private static void check(boolean ok, String reason) {
    if (!ok) {
      throw new AssertionError(reason);
    }
  }

  private static void reject(Operation operation, String phrase) throws Exception {
    try {
      operation.run();
    } catch (IllegalArgumentException rejected) {
      check(rejected.getMessage().contains(phrase), "unexpected diagnostic: " + phrase);
      return;
    }
    throw new AssertionError("accepted: " + phrase);
  }

  private static Element row(String body) throws Exception {
    String xml = "<item>" + body + "</item>";
    return CombatXml.parseBytes(xml.getBytes(StandardCharsets.UTF_8));
  }

  private static void owners() throws Exception {
    var same = row(OWNER + OWNER + LIST + LIST);
    var accepted = PracticePadCatalog.owners(same);
    check(accepted.equals(Set.of("Role", "RoleA", "RoleB ")), "owner tokens changed");
    check(PracticePadCatalog.owners(row("")).isEmpty(), "invented owner");
    var varied = row(OWNER + OWNER.replace("Role", "RoleA"));
    reject(() -> PracticePadCatalog.owners(varied), "conflicting field");
    var union = row(LIST + LIST.replace("RoleA", "RoleB"));
    reject(() -> PracticePadCatalog.owners(union), "conflicting field");
  }

  private static String roster(int count) {
    StringBuilder rows = new StringBuilder("<root><Class>");
    for (int n = 1; n <= count; n++) {
      rows.append("<item><Id value='C").append(n).append("'/>");
      rows.append("<ClassType value='").append(n).append("'/></item>");
    }
    return rows.append("</Class></root>").toString();
  }

  private static void checkRoster(Path file, String xml, String expected) throws Exception {
    Files.writeString(file, xml, StandardCharsets.UTF_8);
    reject(() -> PracticePadCatalog.classes(List.of(file)), expected);
  }

  private static void roles() throws Exception {
    Path file = Files.createTempFile("class-pad-", ".xml");
    try {
      String complete = roster(32);
      Files.writeString(file, complete, StandardCharsets.UTF_8);
      var result = PracticePadCatalog.classes(List.of(file));
      check(result.size() == 32 && "C32".equals(result.get(32)), "roster changed");
      checkRoster(file, roster(31), "incomplete");
      checkRoster(file, roster(33), "unexpected class");
      checkRoster(file, complete.replace("'C32'", "'C3'"), "ambiguous");
      checkRoster(file, complete.replace("'32'", "'3'"), "ambiguous");
      checkRoster(file, "<root/>", "class table");
    } finally {
      Files.delete(file);
    }
  }

  private static void checkKeys() throws Exception {
    TreeMap<String, Set<String>> data = new TreeMap<>();
    data.put("AB", Set.of("RoleA"));
    data.put("A", Set.of("RoleA"));
    data.put("AAC", Set.of("RoleAX"));
    var selected = PracticePadCatalog.keys("RoleA", data);
    check(selected.equals(List.of(65L, 4264001L)), "ordering or 16-bit truncation");
    reject(() -> PracticePadCatalog.keys("roleA", data), "no eligible");
    var tooltip = row("<SkillTooltips/>");
    check(PracticePadCatalog.isAuxiliary(tooltip), "rejecting known supplementary table");
    check(!PracticePadCatalog.isAuxiliary(row("<Other/>")), "silent skip");
  }

  public static void main(String[] args) throws Exception {
    owners();
    roles();
    checkKeys();
    System.out.println("catalog: owners, roster and uint32 keys passed");
  }
}
