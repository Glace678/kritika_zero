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
    private static final ErrorHandler QUIET_ERRORS = new ErrorHandler() {
        public void warning(SAXParseException e) {}
        public void error(SAXParseException e) throws SAXParseException { throw e; }
        public void fatalError(SAXParseException e) throws SAXParseException { throw e; }
    };
    private static String decodeBom(byte[] raw) {
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFF && (raw[1] & 0xFF) == 0xFE)
            return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16LE);
        if (raw.length >= 2 && (raw[0] & 0xFF) == 0xFE && (raw[1] & 0xFF) == 0xFF)
            return new String(raw, 2, raw.length - 2, StandardCharsets.UTF_16BE);
        if (raw.length >= 3 && (raw[0] & 0xFF) == 0xEF && (raw[1] & 0xFF) == 0xBB && (raw[2] & 0xFF) == 0xBF)
            return new String(raw, 3, raw.length - 3, StandardCharsets.UTF_8);
        return new String(raw, StandardCharsets.UTF_8);
    }
    static Element load(Path path) throws Exception {
        var f=DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,""); f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
        f.setXIncludeAware(false);
        var b=f.newDocumentBuilder();
        b.setErrorHandler(QUIET_ERRORS);
        return b.parse(new InputSource(new StringReader(decodeBom(Files.readAllBytes(path))))).getDocumentElement();
    }
    static List<Element> children(Element p,String name){
        if(p==null)return List.of();List<Element> r=new ArrayList<>();
        for(var n=p.getFirstChild();n!=null;n=n.getNextSibling())if(n instanceof Element e&&e.getTagName().equals(name))r.add(e);
        return r;
    }
    static Element child(Element p,String k){return children(p,k).stream().findFirst().orElse(null);}
    static String val(Element p,String k){var e=child(p,k);return e==null?"":e.getAttribute("value");}
    private CombatXml(){}
}
