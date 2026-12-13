package org.jfzr.feature;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.Element;
import org.xml.sax.InputSource;

/**
 * Offline-only assistance policy. Only active on maps actually enumerated in RaidInfo.
 * No fake player serials, completion packets, invulnerability or bypassing stage gates.
 */
public final class SoloRaidDirector {
    private SoloRaidDirector() {}

    public record Rule(String region, int step, int members, int seconds) {
        public Rule {
            if (members < 1 || members > 16 || seconds < 1 || step < 1)
                throw new IllegalArgumentException("Raid table out of range");
        }
        public double hpScale() { return 1.0 / (1 + .78 * (members - 1)); }
        public double attackScale() { return .55 + .45 / Math.sqrt(members); }

        /** Helpers cover other positions only while the real player is participating. */
        public int occupied(int required, boolean playerOnPoint) {
            if (required < 1) throw new IllegalArgumentException("required");
            return playerOnPoint ? Math.min(members, required) : 0;
        }
        public double share(double damage, int required, boolean playerOnPoint) {
            return damage / Math.max(1, occupied(required, playerOnPoint));
        }
        public double phaseSupport(double bossHealth, long elapsedSeconds) {
            if (elapsedSeconds < 0 || !(bossHealth >= 0 && bossHealth <= 1)) throw new IllegalArgumentException();
            double behind = bossHealth - Math.max(0, 1.0 - (double)elapsedSeconds / seconds);
            return 1.0 + Math.clamp(behind, 0, .45) + (bossHealth <= .25 ? .12 : 0);
        }
    }

    private static final Map<Path, Map<String, Rule>> CACHE = new java.util.concurrent.ConcurrentHashMap<>();
    public static Map<String, Rule> catalog(Path root) {
        return CACHE.computeIfAbsent(root.toAbsolutePath().normalize(), SoloRaidDirector::parse);
    }

    private static String field(Element e, String name) {
        for (var n = e.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element v && name.equals(v.getTagName())) return v.getAttribute("value");
        throw new IllegalArgumentException("Missing " + name);
    }
    private static int value(Element e, String field) { return Integer.parseInt(field(e, field)); }

    private static Map<String, Rule> parse(Path root) {
        Path file = root.resolve("Common/Database/RaidInfo_CN.xml");
        if (!Files.isRegularFile(file)) return Map.of();
        try {
            var factory = DocumentBuilderFactory.newInstance();
            factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            byte[] bytes = Files.readAllBytes(file);
            var charset = bytes.length > 1 && (bytes[0] == -1 || bytes[0] == -2)
                    ? StandardCharsets.UTF_16 : StandardCharsets.UTF_8;
            String text = new String(bytes, charset);
            var source = new InputSource(new java.io.StringReader(text.substring(text.indexOf('<'))));
            var doc = factory.newDocumentBuilder().parse(source);
            var map = new LinkedHashMap<String, Rule>();
            var lists = doc.getElementsByTagName("StageInfos");
            for (int i = 0; i < lists.getLength(); ++i) add((Element)lists.item(i), map);
            return Map.copyOf(map);
        } catch (Exception ex) {
            throw new IllegalArgumentException("Malformed raid rules", ex);
        }
    }

    private static void add(Element list, Map<String, Rule> map) {
        Element step = (Element)list.getParentNode();
        Element region = (Element)step.getParentNode().getParentNode().getParentNode();
        var rule = new Rule(field((Element)region.getParentNode(),"key"),
                value((Element)step.getParentNode(),"key"), value(region,"MaxMemberSize"),
                value(step,"ClearLimitSeconds"));
        // Shared maps: choose first occurrence in declared step order. Never multiply rewards.
        for (var n = list.getFirstChild(); n != null; n = n.getNextSibling())
            if (n instanceof Element item && item.getTagName().equals("item"))
                map.putIfAbsent(field(item, "key"), rule);
    }
}
