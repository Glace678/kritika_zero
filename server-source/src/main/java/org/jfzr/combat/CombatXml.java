package org.jfzr.combat;
import java.nio.file.Path;
import java.util.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;
/** Read only direct SDB children. Nested item/value pairs are not interchangeable. */
final class CombatXml {
    static Element load(Path path) throws Exception {
        var f=DocumentBuilderFactory.newInstance();
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,""); f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
        f.setXIncludeAware(false);return f.newDocumentBuilder().parse(path.toFile()).getDocumentElement();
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
