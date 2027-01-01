// 【模块职责】读取战斗资源 XML 并提取直接子元素及 value 属性。
// 【上游入口与下游输出】SkillCast、ChaosTower 和 TowerBuffs 等加载器调用；返回 DOM/字段值，不访问数据库。
// 【线程模型与不变量】每次解析独立构造解析器；按 BOM 解码，禁止外部 DTD 和 Schema。
// 【安全修改指南（供人类与轻量 AI 阅读）】嵌套 item/value 不等价于同名直子节点；改后用原 Skill 与 StageBuff 文件复核。

package org.jfzr.combat;

import java.io.StringReader;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.*;
import org.jfzr.util.SecureXml;
import org.w3c.dom.*;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXParseException;

/** Read only direct SDB children. Nested item/value pairs are not interchangeable. */
final class CombatXml {
  private static final ErrorHandler PARSE_ERRORS =
      new ErrorHandler() {
        public void warning(SAXParseException warning) {
          org.slf4j.LoggerFactory.getLogger(CombatXml.class)
              .warn("Combat XML warning at line {}, column {}",
                  warning.getLineNumber(), warning.getColumnNumber());
        }

        public void error(SAXParseException saxParseException) throws SAXParseException {
          throw saxParseException;
        }

        public void fatalError(SAXParseException saxParseException) throws SAXParseException {
          throw saxParseException;
        }
      };

  // Never manufacture U+FFFD in a skill name, a hashed identifier or a numeric field.
  private static String decode(byte[] raw, int skip, Charset encoding) throws CharacterCodingException {
    ByteBuffer bytes = ByteBuffer.wrap(raw, skip, raw.length - skip);
    return encoding.newDecoder().decode(bytes).toString();
  }

  private static String decodeBom(byte[] raw) throws CharacterCodingException {
    if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
      return decode(raw, 2, StandardCharsets.UTF_16LE);
    }

    if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF) {
      return decode(raw, 2, StandardCharsets.UTF_16BE);
    }

    if (raw.length >= 3
        && (raw[0] & 0xFF) == 0xEF
        && (raw[1] & 0xFF) == 0xBB
        && (raw[2] & 0xFF) == 0xBF) {
      return decode(raw, 3, StandardCharsets.UTF_8);
    }

    return decode(raw, 0, StandardCharsets.UTF_8);
  }

  static Element load(Path path) throws Exception {
    return load(path, SecureXml.DEFAULT_MAX_FILE_BYTES);
  }

  static Element load(Path path, long maxBytes) throws Exception {
    return parseBytes(SecureXml.readRegularFileBytes(path, maxBytes));
  }

  static Element parseBytes(byte[] document) throws Exception {
    if (document == null) {
      throw new IllegalArgumentException("Combat XML bytes must not be null");
    }
    if (document.length > SecureXml.DEFAULT_MAX_FILE_BYTES) {
      throw new IllegalArgumentException(
          "Combat XML exceeds size limit (" + document.length + " > "
              + SecureXml.DEFAULT_MAX_FILE_BYTES + " bytes)");
    }
    var documentBuilder = SecureXml.newDocumentBuilderFactory().newDocumentBuilder();
    documentBuilder.setErrorHandler(PARSE_ERRORS);
    return documentBuilder
        .parse(new InputSource(new StringReader(decodeBom(document))))
        .getDocumentElement();
  }

  static List<Element> children(Element element, String name) {
    if (element == null) {
      return List.of();
    }
    List<Element> elementList = new ArrayList<>();
    for (var node = element.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element currentElement && currentElement.getTagName().equals(name)) {
        elementList.add(currentElement);
      }
    }

    return elementList;
  }

  static Element child(Element element, String childKey) {
    return children(element, childKey).stream().findFirst().orElse(null);
  }

  static String val(Element element, String valKey) {
    var currentElement = child(element, valKey);
    return currentElement == null ? "" : currentElement.getAttribute("value");
  }

  private CombatXml() {}
}
