// 【模块职责】从资源目录提取时装、染色及套装显示的静态数据。
// 【上游入口与下游输出】独立加载资源配置，供 AvatarDyes、SoloGuildProgress 查询。
// 【线程模型与不变量】目录载入后供查询，不负责装备归属和扣点。
// 【安全修改指南（供人类与轻量 AI 阅读）】增加配色前核对通道 ID、颜色定义及缺项处理。

package org.jfzr.feature;

import java.nio.file.*;
import java.util.*;
import javax.xml.parsers.DocumentBuilderFactory;
import org.w3c.dom.*;

/** Read only the shipped offline catalogs. External entity/network access is never needed. */
public final class AppearanceCatalog {
  private static final org.slf4j.Logger LOG =
      org.slf4j.LoggerFactory.getLogger(AppearanceCatalog.class);
  public static final int MAX_DYE_CHANNELS = 4;
  public static final int AVATAR_SLOT_COUNT = 15;
  public static final List<Float> DEFAULT_RGBA = List.of(1.0f, 1.0f, 1.0f, 1.0f);
  private static final List<String> AVATAR_SLOT_PARTS =
      List.of(
          "FACE",
          "HEAD",
          "UPPERACC",
          "HAND",
          "UPPER",
          "BACK",
          "FOOT",
          "LOWER",
          "LOWERACC",
          "EVENT",
          "EVENT",
          "EVENT",
          "EVENT",
          "EVENT_WEAPON",
          "FOOTPRINT");
  private static final Set<String> KNOWN_EQUIP_PARTS = initKnownParts();
  private static final DyeData DEFAULT_DYE =
      new DyeData(Map.of(0, DEFAULT_RGBA), Set.of(), Set.of(), Set.of());
  private static final GuildData DEFAULT_GUILD = new GuildData(List.of(0), 0, 0, 0, "");

  private record DyeData(
      Map<Integer, List<Float>> colors,
      Set<String> parts,
      Set<String> grades,
      Set<String> items) {}

  private record GuildData(
      List<Integer> thresholds,
      int loginXp,
      int fatigueXp,
      int spPerLevel,
      String soloPassive) {}

  public final Map<Integer, List<Float>> colors;
  public final Set<String> parts, grades, items;
  public final List<Integer> thresholds;
  public final int loginXp, fatigueXp, spPerLevel;
  public final String soloPassive;

  private AppearanceCatalog(Element dye, Element guild) {
    this(parseDye(dye), parseGuild(guild));
  }

  private AppearanceCatalog(DyeData dye, GuildData guild) {
    this(
        dye.colors(),
        dye.parts(),
        dye.grades(),
        dye.items(),
        guild.thresholds(),
        guild.loginXp(),
        guild.fatigueXp(),
        guild.spPerLevel(),
        guild.soloPassive());
  }

  private AppearanceCatalog(
      Map<Integer, List<Float>> colors,
      Set<String> parts,
      Set<String> grades,
      Set<String> items,
      List<Integer> thresholds,
      int loginXp,
      int fatigueXp,
      int spPerLevel,
      String soloPassive) {
    this.colors = Map.copyOf(colors);
    this.parts = Set.copyOf(parts);
    this.grades = Set.copyOf(grades);
    this.items = Set.copyOf(items);
    this.thresholds = List.copyOf(thresholds);
    this.loginXp = loginXp;
    this.fatigueXp = fatigueXp;
    this.spPerLevel = spPerLevel;
    this.soloPassive = soloPassive;
  }

  private static Set<String> initKnownParts() {
    var known = new LinkedHashSet<>(AVATAR_SLOT_PARTS);
    known.add("PET");
    return Set.copyOf(known);
  }

  private static Map<Integer, List<Float>> parseColors(Element dye) {
    Map<Integer, List<Float>> cmap = new TreeMap<>();
    for (Element child : children(element(dye, "ColorInfoList"), "item")) {
      int index = Integer.parseInt(value(child, "key"));
      List<Float> channels = parseRgba(value(child, "value"));
      if (index < 0 || cmap.put(index, channels) != null) {
        throw new IllegalArgumentException("Invalid dye catalog");
      }
    }
    return cmap;
  }

  private static List<Float> parseRgba(String rgba) {
    String trimmed = rgba == null ? "" : rgba.trim();
    if (trimmed.length() < 2 || !trimmed.startsWith("(") || !trimmed.endsWith(")")) {
      throw new IllegalArgumentException("Invalid dye catalog");
    }
    String[] tokens = trimmed.substring(1, trimmed.length() - 1).split(",");
    if (tokens.length != 4) {
      throw new IllegalArgumentException("Invalid dye catalog");
    }
    var channels = new ArrayList<Float>(4);
    for (String token : tokens) {
      float component = Float.parseFloat(token.trim());
      if (!Float.isFinite(component)) {
        throw new IllegalArgumentException("Invalid dye catalog");
      }
      channels.add(component);
    }
    return List.copyOf(channels);
  }

  private static List<Integer> parseThresholds(Element guild) {
    List<Integer> list =
        children(element(guild, "XpTable"), "item").stream()
            .map(inputElement -> Integer.parseInt(inputElement.getAttribute("value")))
            .toList();
    if (list.size() != Integer.parseInt(value(guild, "MaxLevel")) || list.get(0) != 0) {
      throw new IllegalArgumentException("Invalid guild thresholds");
    }
    for (int i = 1; i < list.size(); i++) {
      if (list.get(i) <= list.get(i - 1)) {
        throw new IllegalArgumentException("Non-increasing guild threshold");
      }
    }
    return list;
  }

  private static Set<String> optionalLimited(Element inputElement, String key) {
    var groups = children(inputElement, key);
    if (groups.isEmpty()) {
      return Set.of();
    }
    if (groups.size() != 1) {
      throw new IllegalArgumentException("Missing or ambiguous element " + key);
    }
    var members = new HashSet<String>();
    for (var currentElement : children(groups.get(0), "item")) {
      String attr = currentElement.getAttribute("value");
      if (attr != null && !attr.isBlank()) {
        members.add(attr);
      }
    }
    return Set.copyOf(members);
  }

  public static List<String> avatarSlotParts() {
    return AVATAR_SLOT_PARTS;
  }

  public static boolean isValidWearSlot(int tab, int slot) {
    if (tab == 1 || tab == 2) {
      return slot >= 0 && slot < AVATAR_SLOT_PARTS.size();
    }
    return tab == 3 && slot == 0;
  }

  public static String partForSlot(int tab, int slot) {
    if (!isValidWearSlot(tab, slot)) {
      throw new IllegalArgumentException("Unsupported wear slot: tab=" + tab + " slot=" + slot);
    }
    return tab == 3 ? "PET" : AVATAR_SLOT_PARTS.get(slot);
  }

  public static boolean isKnownEquipPart(String part) {
    return part != null && KNOWN_EQUIP_PARTS.contains(part);
  }

  public static boolean isValidChannel(int channel) {
    return channel >= 0 && channel < MAX_DYE_CHANNELS;
  }

  public boolean hasColor(int colorIndex) {
    return colors.containsKey(colorIndex);
  }

  public List<Float> resolveColor(int colorIndex) {
    List<Float> exact = colors.get(colorIndex);
    if (exact != null) {
      return exact;
    }
    List<Float> base = colors.get(0);
    return base != null ? base : DEFAULT_RGBA;
  }

  public boolean isDyeable(String itemId, String grade, String equipPart, boolean dyeableFlag) {
    if (!dyeableFlag || itemId == null || itemId.isBlank()) {
      return false;
    }
    return (grade == null || !grades.contains(grade))
        && (equipPart == null || !parts.contains(equipPart))
        && !items.contains(itemId);
  }

  public static AppearanceCatalog fallback() {
    return new AppearanceCatalog(DEFAULT_DYE, DEFAULT_GUILD);
  }

  public static AppearanceCatalog loadOrFallback(Path root) {
    if (root == null) {
      LOG.warn("Appearance catalog root is null; falling back to default catalog");
      return fallback();
    }
    Path dbDir = root.resolve("Common/Database");
    DyeData dye = loadDyeOrFallback(dbDir.resolve("Item/AvatarDyeColorInfo.xml"));
    GuildData guild = loadGuildOrFallback(dbDir.resolve("GuildInfo.xml"));
    return new AppearanceCatalog(dye, guild);
  }

  private static DyeData parseDye(Element dye) {
    return new DyeData(
        Map.copyOf(parseColors(dye)),
        optionalLimited(dye, "LimitedEquipPartList"),
        optionalLimited(dye, "LimitedGradeList"),
        optionalLimited(dye, "LimitedItemList"));
  }

  private static GuildData parseGuild(Element guild) {
    List<Integer> thresholds = parseThresholds(guild);
    int loginXp = Integer.parseInt(value(guild, "ConnectionGainGuildXp"));
    int fatigueXp = Integer.parseInt(value(guild, "SpentFatigueGainGuildXp"));
    int spPerLevel = Integer.parseInt(value(guild, "SpGainPerLevelUp"));
    List<Element> skills = children(element(guild, "Skills"), "item");
    if (skills.isEmpty()) {
      throw new IllegalArgumentException("Missing guild skills");
    }
    return new GuildData(thresholds, loginXp, fatigueXp, spPerLevel, value(skills.get(0), "Id"));
  }

  private static DyeData loadDyeOrFallback(Path dyeFile) {
    if (!Files.isRegularFile(dyeFile)) {
      LOG.warn("Missing dye catalog {}; falling back to default dye config", dyeFile);
      return DEFAULT_DYE;
    }
    try {
      DyeData parsed = parseDye(read(dyeFile, "AvatarDyeColorInfo"));
      if (parsed.colors().isEmpty()) {
        return new DyeData(
            Map.of(0, DEFAULT_RGBA), parsed.parts(), parsed.grades(), parsed.items());
      }
      return parsed;
    } catch (Exception ex) {
      LOG.warn("Failed to load dye catalog {}; falling back to default dye config", dyeFile, ex);
      return DEFAULT_DYE;
    }
  }

  private static GuildData loadGuildOrFallback(Path guildFile) {
    if (!Files.isRegularFile(guildFile)) {
      LOG.warn("Missing guild catalog {}; falling back to default guild config", guildFile);
      return DEFAULT_GUILD;
    }
    try {
      return parseGuild(read(guildFile, "GuildInfo"));
    } catch (Exception ex) {
      LOG.warn(
          "Failed to load guild catalog {}; falling back to default guild config", guildFile, ex);
      return DEFAULT_GUILD;
    }
  }

  private static List<Element> children(Element el, String key) {
    var out = new ArrayList<Element>();
    for (Node node = el.getFirstChild(); node != null; node = node.getNextSibling()) {
      if (node instanceof Element currentElement && currentElement.getTagName().equals(key)) {
        out.add(currentElement);
      }
    }
    return out;
  }

  private static Element element(Element el, String key) {
    var els = children(el, key);
    if (els.size() != 1) {
      throw new IllegalArgumentException("Missing or ambiguous element " + key);
    }
    return els.get(0);
  }

  private static String value(Element inputElement, String key) {
    return element(inputElement, key).getAttribute("value");
  }

  private static Element read(Path file, String key) throws Exception {
    var documentBuilderFactory = DocumentBuilderFactory.newInstance();
    documentBuilderFactory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
    documentBuilderFactory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_DTD, "");
    documentBuilderFactory.setAttribute(javax.xml.XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
    documentBuilderFactory.setXIncludeAware(false);
    try (var in = Files.newInputStream(file)) {
      return element(
          documentBuilderFactory.newDocumentBuilder().parse(in).getDocumentElement(), key);
    }
  }

  public static AppearanceCatalog load(Path root) throws Exception {
    Path path = root.resolve("Common/Database");
    return new AppearanceCatalog(
        read(path.resolve("Item/AvatarDyeColorInfo.xml"), "AvatarDyeColorInfo"),
        read(path.resolve("GuildInfo.xml"), "GuildInfo"));
  }
}
