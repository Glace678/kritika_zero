// 【模块职责】核实实际 SkillCast 目录、自定义旧资源目录和单个歧义技能的隔离行为。
// 【上游入口与下游输出】真实 XML 加载的可命中定义以 TSV 输出给独立客户端对账；合成边界只写本次临时目录。
// 【线程模型与不变量】每个用例使用独立资源根，不清空进程缓存，不修改角色、技能、存档或客户端文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】改清单顺序、编码或数值检查后，必须从 XML、静态表和归档重新核实。
package org.jfzr.combat;

import java.nio.charset.CharacterCodingException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.Arrays;
import java.util.Map;
import java.util.TreeMap;
import org.jfzr.protocol.ItemHash;

public final class ZenithSkillCatalogRegression {
  private static final String NAME = "SampleCast";
  private static final String ENTRY = "<item type='resource' value='/Database/Skill/Use.xml'/>";
  private static final String INDEX = "<allm><SkillList type='array'>" + ENTRY + "</SkillList></allm>";
  private static final String LEVEL = "<MaxLevel value='3'/>";
  private static final String SKILL = """
      <item><Id value='SampleCast'/><SkillType value='ACTIVE'/><SkillDetailInfo>
      <AttackNum value='2'/><MaxLevel value='3'/>
      <AttackPowerRate value='235'/><AttackPowerRatePerLevel value='20'/>
      <ConsumeMp value='.15'/><Cooldown value='2.5'/>
      </SkillDetailInfo></item>
      """;
  private static final String PEER = SKILL.replace(NAME, "ValidationPeer");
  private static int cases;

  private ZenithSkillCatalogRegression() {}

  private static void require(boolean value, String message) {
    if (!value) {
      throw new AssertionError(message);
    }
  }

  private static String table(String items) {
    return "<allm><Skills>" + items + "</Skills></allm>";
  }

  private static Path root(Path scratch, String resources, String items) throws Exception {
    Path base = Files.createTempDirectory(scratch, "skill-");
    Path folder = Files.createDirectories(base.resolve("Common/Database/Skill"));
    if (!resources.isEmpty()) {
      Files.writeString(folder.resolveSibling("SkillList.xml"), resources);
    }
    Files.writeString(folder.resolve("Use.xml"), table(PEER + items));
    return base;
  }

  private static void duplicate(Path scratch, String other) throws Exception {
    for (String sequence : new String[] {SKILL + other, other + SKILL}) {
      var alternate = root(scratch, INDEX, sequence);
      var active = SkillCast.load(alternate);
      require(active.size() == 1 && active.containsKey(ItemHash.of("ValidationPeer")), "local rejection");
      cases++;
    }
  }

  private static void duplicateChecks(Path scratch) throws Exception {
    duplicate(scratch, SKILL.replace(LEVEL, ""));
    duplicate(scratch, SKILL.replace(LEVEL, LEVEL + LEVEL));
    duplicate(scratch, SKILL.replace("'2.5'", "'missing'"));
    duplicate(scratch, SKILL.replace("'235'", "'NaN'"));
    duplicate(scratch, SKILL.replace("'20'", "'1.2e308'"));
    duplicate(scratch, SKILL.replace("'235'", "'301'"));
    duplicate(scratch, SKILL.replace("'235'", "'0'"));
    duplicate(scratch, SKILL.replace("'2'", "'0'"));
    duplicate(scratch, SKILL.replace("'2'", "'257'"));
    duplicate(scratch, SKILL.replace("'.15'", "'-1'"));
    duplicate(scratch, SKILL.replace("'2.5'", "'2e12'"));
    duplicate(scratch, SKILL.replace("<SkillDetailInfo>", "<SkillDetailInfo/><SkillDetailInfo>"));
    duplicate(scratch, SKILL.replace("<SkillType", "<SkillType value='PASSIVE'/><SkillType"));
    duplicate(scratch, SKILL.replace("<Id", "<Id value='duplicate'/><Id"));
    duplicate(scratch, SKILL.replace("<SkillType", "<PhysicalAttribute/><PhysicalAttribute/><SkillType"));
  }

  private static void invalidIndex(Path scratch, String manifest) throws Exception {
    Path source = root(scratch, manifest, SKILL);
    try {
      SkillCast.load(source);
      throw new AssertionError("Invalid manifest fell back to a scan");
    } catch (IllegalStateException problem) {
      require(problem.getCause() instanceof java.io.IOException, "manifest failure class");
      cases++;
    }
  }

  private static void badFile(Path scratch, String contents) throws Exception {
    Path sample = root(scratch, INDEX.replace("Use.xml", "Other.xml"), SKILL);
    Files.writeString(sample.resolve("Common/Database/Skill/Other.xml"), contents);
    try {
      SkillCast.load(sample);
      throw new AssertionError("Unexpected resource shape");
    } catch (IllegalStateException invalid) {
      require(invalid.getCause() instanceof IllegalStateException, "list count check");
      cases++;
    }
  }

  private static void manifestChecks(Path scratch) throws Exception {
    Path scoped = root(scratch, INDEX, SKILL);
    Path spare = scoped.resolve("Common/Database/Skill/Copy.xml");
    Files.writeString(spare, table(SKILL.replace("235", "100") + SKILL.replace(NAME, "Extra")));
    var active = SkillCast.load(scoped);
    require(active.size() == 2 && !active.containsKey(ItemHash.of("Extra")), "ignored extra");
    require(active == SkillCast.load(scoped.resolve(".")), "normalized cache");
    var cast = active.get(ItemHash.of(NAME));
    require(cast.rateAt(3) == 2.75 && cast.hits() == 2 && cast.mp() == .15 && cast.cooldown() == 2.5, "keep");
    var legacy = SkillCast.load(root(scratch, "", SKILL + SKILL));
    require(legacy.equals(active), "legacy and repeated identical declaration");
    cases += 4;
    badFile(scratch, "<allm/>");
    badFile(scratch, "<allm><Skills/><Skills/></allm>");
    invalidIndex(scratch, INDEX.replace("Use.xml", "Missing.xml"));
    invalidIndex(scratch, INDEX.replace(ENTRY, ENTRY + ENTRY));
    invalidIndex(scratch, INDEX.replace(ENTRY, ""));
    invalidIndex(scratch, INDEX.replace("resource", "plain"));
    invalidIndex(scratch, INDEX.replace("Skill/Use.xml", "Other/Use.xml"));
    invalidIndex(scratch, INDEX.replace("array", "unknown"));
    invalidIndex(scratch, INDEX.replace("Use.xml", "Use.db"));
  }

  private static void decode(byte[] bytes, int length) throws Exception {
    byte[] invalid = Arrays.copyOf(bytes, length);
    try {
      CombatXml.parseBytes(invalid);
      throw new AssertionError("Invalid bytes silently replaced");
    } catch (CharacterCodingException expected) {
      cases++;
    }
  }

  private static void encodingChecks() throws Exception {
    String test = "<A><Name value='术'/></A>";
    var encodings = java.util.List.of(
        StandardCharsets.UTF_16LE, StandardCharsets.UTF_16BE, StandardCharsets.UTF_8);
    for (var encoding : encodings) {
      byte[] data = ("\uFEFF" + test).getBytes(encoding);
      require("术".equals(CombatXml.val(CombatXml.parseBytes(data), "Name")), "decoded scalar");
      if (encoding == StandardCharsets.UTF_8) {
        data[12] = (byte) 0x80;
        decode(data, data.length);
      } else {
        decode(data, data.length - 1);
      }
      cases++;
    }
    byte[] raw = test.getBytes(StandardCharsets.UTF_8);
    require("术".equals(CombatXml.val(CombatXml.parseBytes(raw), "Name")), "utf8");
    raw[9] = (byte) 0x80;
    decode(raw, raw.length);
    cases++;
  }

  private static void export(Map<Integer, SkillCast.Definition> catalog, Path output) throws Exception {
    var lines = new TreeMap<String, String>();
    for (var entry : catalog.entrySet()) {
      var d = entry.getValue();
      require(ItemHash.of(d.id()) == entry.getKey(), "wrong key");
      String data = String.join("\t", d.id(), Integer.toUnsignedString(entry.getKey()),
          Integer.toString(d.max()), Integer.toString(d.hits()), Double.toString(d.rate()),
          Double.toString(d.growth()), Double.toString(d.mp()), Double.toString(d.cooldown()),
          d.element(), d.physical(), Double.toString(d.rateAt(d.max())));
      require(lines.put(d.id(), data) == null, "duplicate exported id");
    }
    Files.write(output, lines.values(), StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW);
  }

  private static Path projectileRoot(Path scratch, String index) throws Exception {
    Path root = Files.createTempDirectory(scratch, "projectile-");
    Path folder = Files.createDirectories(root.resolve("Common/Database/Projectile"));
    String row = "<item type='Example::Projectile'><Id value='fromCatalog'/>"
        + "<SkillIds value='SampleCast'/><AttackPowerRate value='123'/></item>";
    Files.writeString(folder.resolve("Registered.xml"), "<allm>" + row + "</allm>");
    Files.writeString(folder.resolve("Spare.xml"), "<allm>" + row.replace("123", "999") + "</allm>");
    if (index != null) {
      Files.writeString(folder.resolveSibling("ProjectileList.xml"), index);
    }
    return root;
  }

  private static void projectileChecks(Path scratch) throws Exception {
    String open = "<allm><ProjectileList type='array'>";
    String close = "</ProjectileList></allm>";
    String entry = "<item type='resource' value='/Database/Projectile/Registered.xml'/>";
    var single = RegisteredProjectileCatalog.rates(projectileRoot(scratch, open + entry + close));
    require(single.get("SampleCast").equals(java.util.List.of(123.)), "only registered projectile");
    var empty = RegisteredProjectileCatalog.rates(projectileRoot(scratch, open + close));
    require(empty.isEmpty(), "explicit empty projectile manifest scanned unregistered files");
    var legacy = RegisteredProjectileCatalog.rates(projectileRoot(scratch, null));
    require(legacy.get("SampleCast").equals(java.util.List.of(123., 999.)), "sorted legacy projectiles");
    var repeated = RegisteredProjectileCatalog.rates(projectileRoot(scratch, open + entry + entry + close));
    require(repeated.equals(single), "duplicate registration changed rate order");
    Path missing = projectileRoot(scratch, open + entry.replace("Registered.xml", "Absent.xml") + close);
    try {
      RegisteredProjectileCatalog.rates(missing);
      throw new AssertionError("missing declared projectile accepted");
    } catch (IllegalStateException problem) {
      require(problem.getCause() instanceof java.io.IOException, "registered missing source");
    }
    cases += 5;
  }

  private static void exportProjectileRates(Path root, Path output) throws Exception {
    var rates = new TreeMap<>(RegisteredProjectileCatalog.rates(root));
    try (var writer = Files.newBufferedWriter(output, StandardCharsets.UTF_8, StandardOpenOption.CREATE_NEW)) {
      for (var entry : rates.entrySet()) {
        for (double rate : entry.getValue()) {
          writer.write(entry.getKey() + "\t" + Long.toHexString(Double.doubleToRawLongBits(rate)));
          writer.newLine();
        }
      }
    }
  }

  public static void main(String[] args) throws Exception {
    Path root = Path.of(args[0]);
    Path scratch = Path.of(args[1]);
    if (args.length == 4) {
      projectileChecks(scratch);
      exportProjectileRates(root, Path.of(args[3]));
    }
    encodingChecks();
    duplicateChecks(scratch);
    manifestChecks(scratch);
    var loaded = SkillCast.load(root);
    require(!loaded.isEmpty(), "empty cast catalog");
    export(loaded, Path.of(args[2]));
    long pid = ProcessHandle.current().pid();
    System.out.println("PASS catalog=" + loaded.size() + " controls=" + cases + " pid=" + pid);
  }
}
