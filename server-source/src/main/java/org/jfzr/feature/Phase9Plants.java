package org.jfzr.feature;

import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

final class Phase9Plants {
    private static final Map<Path,Set<String>> CACHE=new java.util.concurrent.ConcurrentHashMap<>();
    private Phase9Plants() {}

    static Set<String> ids(String root) { return CACHE.computeIfAbsent(Path.of(root).toAbsolutePath(),Phase9Plants::read); }

    private static Set<String> read(Path root) {
        try {
            var f=DocumentBuilderFactory.newInstance();
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
            byte[] bytes=Files.readAllBytes(root.resolve("Common/Database/PlantInfo_CN.xml"));
            var charset=bytes.length>1 && (bytes[0]==-1 || bytes[0]==-2)?StandardCharsets.UTF_16:StandardCharsets.UTF_8;
            String s=new String(bytes,charset);
            var xml=f.newDocumentBuilder().parse(new InputSource(new java.io.StringReader(s.substring(s.indexOf('<')))));
            var list=(Element)xml.getElementsByTagName("Objects").item(0);
            var set=new HashSet<String>();
            for (var node=list.getFirstChild();node!=null;node=node.getNextSibling()) {
                if (!(node instanceof Element e) || !e.getTagName().equals("item")) continue;
                Element id=(Element)e.getElementsByTagName("Id").item(0);
                if (id!=null && !id.getAttribute("value").isBlank()) set.add(id.getAttribute("value"));
            }
            return Set.copyOf(set);
        } catch (Exception ex) { throw new IllegalArgumentException("Invalid plant catalog",ex); }
    }
}
