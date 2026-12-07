package org.jfzr.economy;

import java.nio.file.*;
import java.io.IOException;
import java.util.*;
import java.util.regex.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.*;
import org.w3c.dom.*;

/** Read only direct children: a flattened associative array loses recipe boundaries. */
final class SdbEconomyXml {
    private static final Pattern PAIR=Pattern.compile("\\(\\s*(-?[\\d.]+)\\s*,\\s*(-?[\\d.]+)\\s*\\)");
    static Element read(Path db,String file)throws Exception {
        Path root=db.toRealPath(),p=root.resolve(file).normalize().toRealPath();
        if(!p.startsWith(root))throw new IOException("SDB path escapes Database");
        var f=DocumentBuilderFactory.newInstance();f.setXIncludeAware(false);f.setExpandEntityReferences(false);
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl",true);
        f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD,"");f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA,"");
        try(var in=Files.newInputStream(p)){return f.newDocumentBuilder().parse(in).getDocumentElement();}
    }
    static List<Element> kids(Element parent,String name){
        var out=new ArrayList<Element>();if(parent==null)return out;
        for(Node n=parent.getFirstChild();n!=null;n=n.getNextSibling())if(n instanceof Element e&&(name==null||e.getTagName().equals(name)))out.add(e);
        return out;
    }
    static Element child(Element p,String n){var nodes=kids(p,n);if(nodes.size()>1)throw new IllegalArgumentException("Repeated field "+n);return nodes.isEmpty()?null:nodes.get(0);}
    static Element only(Element root){var x=kids(root,null);if(x.size()!=1)throw new IllegalArgumentException("Invalid SDB root");return x.get(0);}
    static String value(Element e,String name){var x=child(e,name);return x==null?"":x.getAttribute("value").trim();}
    static String file(Element e){var u=e.getAttribute("value");if(!u.startsWith("/Database/"))throw new IllegalArgumentException("Invalid resource reference");return u.substring(10);}
    static double[] pair(String s){var m=PAIR.matcher(s);if(!m.matches())throw new IllegalArgumentException("Invalid SDB range: "+s);double a=Double.parseDouble(m.group(1)),b=Double.parseDouble(m.group(2));if(a>b||!Double.isFinite(a)||!Double.isFinite(b))throw new IllegalArgumentException("Invalid range");return new double[]{a,b};}
    record Range(int lo,int hi){boolean has(double n){return n>=lo&&n<=hi;}}
    static Range ints(String s){var v=pair(s);if(v[0]!=(int)v[0]||v[1]!=(int)v[1]||v[0]<0)throw new IllegalArgumentException("Invalid integer range");return new Range((int)v[0],(int)v[1]);}
    static int positive(String n){int x=Integer.parseInt(n);if(x<=0)throw new IllegalArgumentException("Expected positive SDB count");return x;}
    private SdbEconomyXml(){}
}
