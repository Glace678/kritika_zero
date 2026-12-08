package org.jfzr.feature;

import java.io.IOException;
import java.io.StringReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

/** Bounded read-only access to the player's local SDB. DTDs and external resources are disabled. */
final class P4Sdb {
    private P4Sdb() {}

    static Element load(Path resource, String name) throws IOException {
        Path root = resource.resolve("Common/Database").toRealPath();
        Path file = root.resolve(name).normalize();
        if (!Files.isRegularFile(file)) return null;
        file = file.toRealPath();
        if (!file.startsWith(root) || Files.size(file) > 16L * 1024 * 1024) {
            throw new IOException("Invalid SDB resource: " + name);
        }
        byte[] bytes = Files.readAllBytes(file);
        return parseXml(bytes, name);
    }

    private static Element parseXml(byte[] bytes, String name) throws IOException {
        try {
            boolean utf16 = bytes.length >= 2 && ((bytes[0] == (byte) 0xff && bytes[1] == (byte) 0xfe)
                || (bytes[0] == (byte) 0xfe && bytes[1] == (byte) 0xff));
            String xml = new String(bytes, utf16 ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8);
            if (xml.startsWith("\ufeff")) xml = xml.substring(1);
            var parser = DocumentBuilderFactory.newInstance();
            parser.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            parser.setFeature("http://xml.org/sax/features/external-general-entities", false);
            parser.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            parser.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            parser.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            parser.setXIncludeAware(false);
            parser.setExpandEntityReferences(false);
            var document = parser.newDocumentBuilder().parse(new InputSource(new StringReader(xml)));
            return elements(document.getDocumentElement()).stream().findFirst().orElseThrow();
        } catch (Exception invalid) {
            throw new IOException("Cannot parse SDB resource: " + name, invalid);
        }
    }

    static List<Element> elements(Element root) {
        var all = new ArrayList<Element>();
        if (root != null) {
            for (var node = root.getFirstChild(); node != null; node = node.getNextSibling()) {
                if (node instanceof Element e) all.add(e);
            }
        }
        return all;
    }

    static Element child(Element root, String tag) {
        return elements(root).stream().filter(e -> e.getTagName().equals(tag)).findFirst().orElse(null);
    }

    static String value(Element root, String tag) {
        return value(child(root, tag));
    }

    static String value(Element node) {
        return node == null ? "" : (node.hasAttribute("value") ? node.getAttribute("value") : node.getTextContent()).strip();
    }

    static List<String> values(Element root, String tag) {
        return elements(child(root, tag)).stream().map(P4Sdb::value).filter(x -> !x.isBlank()).toList();
    }

    static int integer(Element root, String tag, int defaultValue) {
        String value = value(root, tag);
        return value.isEmpty() ? defaultValue : Integer.parseInt(value);
    }

    static int[] range(String input) {
        if (!input.matches("\\(\\s*\\d+\\s*,\\s*\\d+\\s*\\)")) throw new IllegalArgumentException("Bad inclusive range");
        return Arrays.stream(input.substring(1, input.length() - 1).split(","))
            .map(String::strip).mapToInt(Integer::parseInt).toArray();
    }

    static String id(String value) {
        if (!Objects.requireNonNull(value).matches("[A-Za-z0-9_.:-]{1,160}")) {
            throw new IllegalArgumentException("Invalid catalog identifier");
        }
        return value;
    }
}
