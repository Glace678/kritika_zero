// 【模块职责】对机主的原始回归表验证不可变源、已知两字节投影和未知来源的透明传递。
// 【上游入口与下游输出】接受只读 Resource 目录，调用生产投影及回归政策加载器。
// 【线程模型与不变量】单进程，不写游戏资源或玩家数据库；合成数据只保护 CDATA 边界。
// 【安全修改指南】新增版本须独立取证；不可放宽摘要、跳过 XML 错误或合成奖励。
package org.jfzr.feature.zenith;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Document;

public final class Phase18ReturneeStockProof {
  private static void check(boolean ok, String msg) {
    if (!ok) {
      throw new AssertionError(msg);
    }
  }

  private static String sha(byte[] bytes) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
  }

  private static Document parse(byte[] bytes) throws Exception {
    var factory = DocumentBuilderFactory.newInstance();
    factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
    factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    return factory.newDocumentBuilder().parse(new ByteArrayInputStream(bytes));
  }

  public static void main(String[] args) throws Exception {
    var resource = Path.of(args[0]);
    var file = resource.resolve("Common/Database/ReturneeInfo.xml");
    byte[] raw = Files.readAllBytes(file);
    byte[] view = ReturneeStockXml.forParser(raw);
    check(raw.length == 28536 && view.length == 28534, "expected known raw and projected lengths");
    String expected = "2258ca64f9b5c548e8cb5f40317d0b59a9e9d7690e6667a7f7dec1e95b2a3bb0";
    check(sha(view).equals(expected), "wrong projection");
    byte[] restored = new byte[raw.length];
    System.arraycopy(view, 0, restored, 0, 12910);
    restored[12910] = 60;
    System.arraycopy(view, 12910, restored, 12912, view.length - 12910);
    check(Arrays.equals(restored, raw), "the repaired marker is the only difference");
    var doc = parse(view);
    check(doc.getElementsByTagName("item").getLength() == 39, "structural item count");
    byte[] other = "<r><![CDATA[<<!--]]></r>".getBytes(StandardCharsets.UTF_8);
    check(ReturneeStockXml.forParser(other) == other, "unknown source must not be changed");
    check(parse(other).getDocumentElement().getTextContent().equals("<<!--"), "literal CDATA was damaged");
    byte[] similar = raw.clone();
    similar[similar.length - 1] ^= 1;
    check(ReturneeStockXml.forParser(similar) == similar, "similar size is not proof");
    var service = ReturneeWishlistService.loadFromResourceRoot(resource);
    check(service != null, "stock policy was not loaded");
    check(Arrays.equals(raw, Files.readAllBytes(file)), "stock policy load changed source");
    System.out.println("returnee-stock=verified original-unchanged=true " +
        "changed-bytes=2 items=39 unknown-input=untouched");
  }
}
