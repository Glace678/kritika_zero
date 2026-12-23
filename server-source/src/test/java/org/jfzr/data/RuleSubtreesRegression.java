/* 【模块职责】按字节对比掉落规则流式子树与旧版 DOM 的类型筛选及序列化。
 * 【上游入口与下游输出】接收调用者的私有测试目录；只写自造 XML 和最后的通过标记。
 * 【线程模型与不变量】单进程、无库、无网络；嵌套规则按原文先序核对。
 * 【安全修改指南（供人类与轻量 AI 阅读）】保留真实 QuestRulesDao 转换与拒绝控制，不加入游戏原件。
 */

package org.jfzr.data;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import javax.xml.stream.XMLStreamException;
import org.jfzr.data.dao.QuestRulesDao;
import org.w3c.dom.Element;

public final class RuleSubtreesRegression {
  private static final String TYPE = "Apple::Sdb::ItemDropRule";

  private RuleSubtreesRegression() {}

  public static void main(String[] args) throws Exception {
    if (args.length != 1 || !Files.isDirectory(Path.of(args[0]))) {
      throw new IllegalArgumentException("Provide an existing private fixture directory");
    }
    Path root = Files.createTempDirectory(Path.of(args[0]), "rule-subtrees-");
    parity(write(root, "lexical.xml", """
        <root><item type="other"/>
          <item xmlns:x="urn:synthetic" x:label="one &amp; two" type="Apple::Sdb::ItemDropRule">
            <DropRuleName value="outer"/><![CDATA[a<&>]]><!-- retained --><?scope yes?>
            <x:extension x:value="line&#xA;two"/>
            <item type="Apple::Sdb::ItemDropRule"><DropRuleName value="inner"/></item>
          </item>
          <item type="Apple::Sdb::ItemDropRule"><DropRuleName value="last"/></item>
        </root>
        """));
    rejected(write(root, "doctype.xml", "<!DOCTYPE root><root/>"));
    rejected(write(root, "truncated.xml", "<root><item type=\"" + TYPE + "\"/>"));
    StageRuleSourceRace.verify(root);
    System.out.println("rule_subtrees_regression: 3 ordered byte-exact rules and 2 rejection controls");
  }

  private static Path write(Path root, String name, String text) throws Exception {
    return Files.writeString(root.resolve(name), text, StandardCharsets.UTF_8);
  }

  private static void parity(Path path) throws Exception {
    var nodes = QuestRulesDao.document(path).getElementsByTagName("item");
    List<byte[]> expected = new ArrayList<>();
    for (int i = 0; i < nodes.getLength(); i++) {
      Element element = (Element) nodes.item(i);
      if (TYPE.equals(element.getAttribute("type"))) {
        expected.add(xml(element));
      }
    }
    List<byte[]> observed = new ArrayList<>();
    List<String> order = new ArrayList<>();
    RuleSubtrees.read(path, element -> {
      observed.add(xml(element));
      order.add(QuestRulesDao.read(element).value("DropRuleName"));
    });
    if (!order.equals(List.of("outer", "inner", "last")) || observed.size() != expected.size()) {
      throw new AssertionError("Wrong order or rule count: " + order);
    }
    for (int i = 0; i < observed.size(); i++) {
      if (!Arrays.equals(expected.get(i), observed.get(i))) {
        throw new AssertionError("Definition XML differs at " + i);
      }
    }
  }

  private static byte[] xml(Element element) throws Exception {
    return QuestRulesDao.xml(element).getBytes(StandardCharsets.UTF_8);
  }

  private static void rejected(Path path) throws Exception {
    try {
      RuleSubtrees.read(path, element -> {});
    } catch (XMLStreamException | IllegalArgumentException expected) {
      return;
    }
    throw new AssertionError("Invalid document accepted: " + path.getFileName());
  }
}
