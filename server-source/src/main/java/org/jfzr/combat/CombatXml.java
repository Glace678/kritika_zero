package org.jfzr.combat;

import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;
import org.xml.sax.ErrorHandler;
import org.xml.sax.InputSource;
import org.xml.sax.SAXParseException;

/** Read only direct SDB children. Nested item/value pairs are not interchangeable. */
final class CombatXml {
  private static final ErrorHandler QUIET_ERRORS =
      new ErrorHandler() {
        public void warning(SAXParseException saxParseException) {}

        public void error(SAXParseException saxParseException) throws SAXParseException {
          throw saxParseException;
        }

        public void fatalError(SAXParseException saxParseException) throws SAXParseException {
          throw saxParseException;
        }
      };

  private static String decodeBom(byte[] raw) {
    if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE) {
      return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
    }

    if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF) {
      return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16BE);
    }

    if (raw.length >= 3
        && (raw[0] & 0xFF) == 0xEF
        && (raw[1] & 0xFF) == 0xBB
        && (raw[2] & 0xFF) == 0xBF) {
      return new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
    }

    return new String(raw, StandardCharsets.UTF_8);
  }

  static Element load(Path path) throws Exception {
    var documentBuilderFactory = DocumentBuilderFactory.newInstance();
    documentBuilderFactory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    documentBuilderFactory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
    documentBuilderFactory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    documentBuilderFactory.setXIncludeAware(false);
    var documentBuilder = documentBuilderFactory.newDocumentBuilder();
    documentBuilder.setErrorHandler(QUIET_ERRORS);
    return documentBuilder
        .parse(new InputSource(new StringReader(decodeBom(Files.readAllBytes(path)))))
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
