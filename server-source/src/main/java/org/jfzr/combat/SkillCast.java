// 【模块职责】读取已校验的技能体，核实已学等级、施法窗口与 MP。
// 【上游入口与下游输出】由房间传入去除一次校验尾帧的 0xA99E 正文；返回本次施法是否生效。
// 【线程模型与不变量】每个战斗角色独有冷却表，拒绝无归属和不完整的请求，拒绝过程不得扣蓝。
// 【安全修改指南（供人类与轻量 AI 阅读）】改协议时先跑 ZenithCastBoundaryRegression、Phase8PlayabilityRegression 和双向 TCP 施法复验。
package org.jfzr.combat;

import java.nio.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.Database;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;
import org.w3c.dom.Element;

/** Immutable definitions are shared; cooldowns, MP and the finite contact budget are not. */
public final class SkillCast {
  public record Definition(
      String id,
      int max,
      int hits,
      double rate,
      double growth,
      double mp,
      double cooldown,
      String element,
      String physical) {
    /** 与正常施放提交共用的原定义冷却；不虚构角色 CDR 通道。 */
    public long ordinaryCooldownNanos() {
      return (long)Math.ceil(cooldown * 1e9);
    }

    public double rateAt(int level) {
      if (level < 1 || level > max) {
        throw new IllegalArgumentException("skill level");
      }
      return (rate + (level - 1) * growth) / 100;
    }
  }

  public record Contact(
      double rate, String element, String physical, String skillId, long castId, int segment) {
    public Contact(double rate, String element, String physical) {
      this(rate, element, physical, "", 0, 0);
    }
  }

  private long castSequence;
  private static final Map<Path, Map<Integer, Definition>> CATALOG = new ConcurrentHashMap<>();
  private final Map<String, Long> ready = new HashMap<>();
  private double lastMp = Double.NaN;
  private int manaOwner;
  // No flag on a client packet supplies this binding: only a learned, paid cast sets the serial.
  private int castingSerial;
  private PracticeResetGate practice;
  private PracticeDoubleSlash.Plan practicePlan;
  private Session practiceOwner;
  private String practiceRun;
  private long practiceStart;
  private List<Contact> contacts = List.of();
  private int next;
  private long until;
  private long nextEligible;
  private long pulse;

  private record Learned(int level, NativeLaunchClock clock, PracticeDoubleSlash.Plan practice) {}

  public void clearWindow() {
    contacts = List.of();
    practicePlan = null;
    practiceOwner = null;
    practiceRun = null;
    next = 0;
    until = 0;
    nextEligible = 0;
    pulse = 0;
  }

  public void reset() {
    practice = null;
    castingSerial = 0;
    ready.clear();
    clearWindow();
  }

  public void bindPractice(Database database, Path root, Session owner) {
    practice = new PracticeResetGate(database, root, owner);
  }

  /** The practice command must not change contacts, contact deadlines, cast IDs, HP or MP. */
  public boolean resetPracticeCooldowns(Database db, Session actor) {
    if (practice == null || actor == null || actor.characterId() != manaOwner
        || actor.playerSerial() != castingSerial || ready.isEmpty() || !practice.permits(db, actor)) {
      return false;
    }
    ready.clear();
    return true;
  }

  public Contact take(long now) {
    if (practicePlan != null) {
      return takePractice(now);
    }
    if (next >= contacts.size() || now - until >= 0 || pulse > 0 && now - nextEligible < 0) {
      return null;
    }
    if (pulse > 0) {
      nextEligible = now + pulse;
    }
    return contacts.get(next++);
  }

  private Contact takePractice(long now) {
    if (next >= contacts.size() || !PracticeDoubleSlash.current(practiceOwner)
        || practiceOwner.playerSerial() != castingSerial
        || !Objects.equals(practiceRun, practiceOwner.dungeonRunId())) {
      return null;
    }
    int chosen = practicePlan.eligible(next, now - practiceStart);
    if (chosen < 0) {
      return null;
    }
    next = chosen + 1;
    return contacts.get(chosen);
  }

  static Map<Integer, Definition> load(Path root) {

    return CATALOG.computeIfAbsent(root.toAbsolutePath().normalize(), SkillCast::readSkillCatalog);
  }

  private static Map<Integer, Definition> readSkillCatalog(Path inputPath) {
    Map<Integer, Definition> ds = new HashMap<>();
    Set<Integer> ambiguous = new HashSet<>();
    try {
      var manifest = SkillManifest.read(inputPath);
      for (Path file : manifest.files()) {
        readSkillFile(file, manifest.required(), ds, ambiguous);
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot load local skill catalog", failure);
    }
    ambiguous.forEach(ds::remove);
    return Map.copyOf(ds);
  }

  private static void readSkillFile(
      Path file, boolean required, Map<Integer, Definition> ds, Set<Integer> ambiguous)
      throws Exception {
    var lists = CombatXml.children(CombatXml.load(file), "Skills");
    if (lists.size() > 1 || required && lists.isEmpty()) {
      throw new IllegalStateException("Unexpected skill list count");
    }
    for (Element skills : lists) {
      for (Element item : CombatXml.children(skills, "item")) {
        putSkill(item, ds, ambiguous);
      }
    }
  }

  private static void putSkill(Element item, Map<Integer, Definition> ds, Set<Integer> ambiguous) {
    var kinds = CombatXml.children(item, "SkillType");
    if (kinds.stream().noneMatch(kind -> "ACTIVE".equals(kind.getAttribute("value")))) {
      return;
    }
    var ids = CombatXml.children(item, "Id");
    if (kinds.size() != 1 || ids.size() != 1) {
      for (Element field : ids) {
        String key = field.getAttribute("value");
        if (!key.isBlank()) {
          ambiguous.add(ItemHash.of(key));
        }
      }
      return;
    }
    String id = ids.getFirst().getAttribute("value");
    if (id.isBlank()) {
      return;
    }
    int hash = ItemHash.of(id);
    Definition parsed = definition(item, id);
    // Exclude unsupported shapes too, regardless of whether they precede or follow a usable row.
    if (parsed == null) {
      ambiguous.add(hash);
      return;
    }
    var before = ds.putIfAbsent(hash, parsed);
    if (before != null && !before.equals(parsed)) {
      ambiguous.add(hash);
    }
  }

  private static String number(Element fields, String key) {
    var values = CombatXml.children(fields, key);
    if (values.size() != 1) {
      throw new NumberFormatException("Missing or duplicate skill number");
    }
    return values.getFirst().getAttribute("value");
  }

  static Definition definition(Element item, String id) {
    var details = CombatXml.children(item, "SkillDetailInfo");
    if (details.size() != 1 || CombatXml.children(item, "ElementalAttribute").size() > 1
        || CombatXml.children(item, "PhysicalAttribute").size() > 1) {
      return null;
    }
    Element fields = details.getFirst();
    try {
      int count = Integer.parseInt(number(fields, "AttackNum"));
      int max = Integer.parseInt(number(fields, "MaxLevel"));
      double power = Double.parseDouble(number(fields, "AttackPowerRate"));
      double growth = Double.parseDouble(number(fields, "AttackPowerRatePerLevel"));
      double mp = Double.parseDouble(number(fields, "ConsumeMp"));
      double cooldown = Double.parseDouble(number(fields, "Cooldown"));
      if (max < 1 || count < 1 || count > 256 || power <= 0 || growth < 0 || mp < 0 || cooldown < 0
          || !Double.isFinite(power + growth + mp + cooldown)
          || !Double.isFinite(power + (max - 1) * growth)
          || cooldown * 1e9 >= Long.MAX_VALUE) {
        return null;
      }
      return new Definition(
          id, max, count, power, growth, mp, cooldown,
          CombatXml.val(item, "ElementalAttribute").toUpperCase(Locale.ROOT),
          CombatXml.val(item, "PhysicalAttribute").toUpperCase(Locale.ROOT));
    } catch (NumberFormatException malformed) {
      org.slf4j.LoggerFactory.getLogger(SkillCast.class)
          .warn("Omitting nonnumeric or ambiguous active skill: {}", Integer.toUnsignedString(ItemHash.of(id)));
      return null;
    }
  }

  private static boolean reject(String reason) {
    if (Boolean.getBoolean("jfzr.castDiagnostics")) {
      org.slf4j.LoggerFactory.getLogger(SkillCast.class).info("Skill request declined: {}", reason);
    }
    return false;
  }

  private static final Map<Path, Map<String, List<Double>>> PROJECTILES = new ConcurrentHashMap<>();

  private static List<Path> projectileFiles(Path inputPath, Path dir) throws Exception {
    Path manifest = inputPath.resolve("Common/Database/ProjectileList.xml");
    if (Files.isRegularFile(manifest)) {
      Element list = CombatXml.child(CombatXml.load(manifest), "ProjectileList");
      List<Path> ordered = new ArrayList<>();
      Set<Path> seen = new LinkedHashSet<>();
      for (Element item : CombatXml.children(list, "item")) {
        if (!"resource".equals(item.getAttribute("type"))) {
          continue;
        }

        String raw = item.getAttribute("value");
        int bar = raw.indexOf('|');
        String rel = (bar >= 0 ? raw.substring(0, bar) : raw).trim();
        if (rel.startsWith("/Database/")) {
          rel = rel.substring("/Database/".length());
        } else if (rel.startsWith("/")) {
          rel = rel.substring(1);
        }

        if (rel.isEmpty()) {
          continue;
        }

        Path candidate = inputPath.resolve("Common/Database").resolve(rel).normalize();
        if (Files.isRegularFile(candidate) && seen.add(candidate)) {
          ordered.add(candidate);
        }
      }
      if (!ordered.isEmpty()) {
        return ordered;
      }
    }
    try (var files = Files.walk(dir)) {
      return files
          .filter(Files::isRegularFile)
          .filter(localPath -> localPath.toString().endsWith(".xml"))
          .sorted()
          .toList();
    }
  }

  private static List<Double> fromXml(Path root, String skill) {
    var table =
        PROJECTILES.computeIfAbsent(
            root.toAbsolutePath().normalize(), SkillCast::readProjectileCatalog);
    return table.getOrDefault(skill, List.of());
  }

  private static Map<String, List<Double>> readProjectileCatalog(Path inputPath) {
    Path dir = inputPath.resolve("Common/Database/Projectile");
    if (!Files.isDirectory(dir)) {
      return Map.of();
    }

    Map<String, List<Double>> all = new HashMap<>();
    try {
      for (Path path : projectileFiles(inputPath, dir)) {
        readProjectileFile(path, all);
      }
    } catch (Exception failure) {
      throw new IllegalStateException("Cannot read configured projectiles", failure);
    }
    all.replaceAll((fromXmlKey, entries) -> List.copyOf(entries));
    return Map.copyOf(all);
  }

  private static void readProjectileFile(Path path, Map<String, List<Double>> all) {
    Element doc;
    try {
      doc = CombatXml.load(path);
    } catch (Exception malformed) {
      org.slf4j.LoggerFactory.getLogger(SkillCast.class)
          .debug(
              "Skipping malformed projectile XML {}: {}",
              path.getFileName(),
              malformed.getMessage());
      return;
    }
    var items = doc.getElementsByTagName("item");
    for (int i = 0; i < items.getLength(); i++) {
      addProjectile((Element) items.item(i), all);
    }
  }

  private static void addProjectile(Element currentElement, Map<String, List<Double>> all) {
    if (!currentElement.getAttribute("type").endsWith("::Projectile")
        || CombatXml.val(currentElement, "Id").isBlank()) {
      return;
    }

    var ids = CombatXml.child(currentElement, "SkillIds");
    if (ids == null) {
      return;
    }

    List<String> matched = new ArrayList<>();
    if (!ids.getAttribute("value").isBlank()) {
      matched.add(ids.getAttribute("value"));
    }

    for (var it : CombatXml.children(ids, "item")) {
      matched.add(it.getAttribute("value"));
    }

    double v;
    try {
      v = Double.parseDouble(CombatXml.val(currentElement, "AttackPowerRate"));
    } catch (NumberFormatException unknown) {
      v = Double.NaN;
    }
    for (String id : matched) {
      if (!id.isBlank()) {
        all.computeIfAbsent(id, unused -> new ArrayList<>()).add(v);
      }
    }
  }

  /**
   * Native writer (0x014a3e80): SkillHash(i32), Param(map<wstring,wstring>),
   * SelectedSkillTabIndex(i16), MaxDt(f32). Parses non-empty Param maps (AoE/targeted skills) and
   * Skill Tab 0..3 while still ignoring client MaxDt & numerical Params.
   */
  static Integer read(byte[] body) {
    // Kept only for the direct Phase 8 decoder fixture, never for production ingress.
    return read(body, true);
  }

  static Integer readPayload(byte[] body) {
    return read(body, false);
  }

  private static Integer read(byte[] body, boolean includeFixtureTrailer) {
    if (body == null || body.length < 18 || body.length > 2048) {
      return null;
    }

    try {
      var packetReader = new PacketReader(body);
      int id = (int) packetReader.u32();
      if (packetReader.u16() != OpcodeHash.hash16("Param")
          || packetReader.u16() != OpcodeHash.hash16("associative_array")) {
        return null;
      }

      long count = packetReader.u32();
      if (count > 16 || count * 4 > packetReader.remaining()) {
        return null;
      }

      for (int i = 0; i < count; i++) {
        QuestCodec.readString(packetReader);
        QuestCodec.readString(packetReader);
      }
      int skillTab = packetReader.u16();
      if (skillTab > 3) {
        return null;
      }

      float maxDt = Float.intBitsToFloat((int) packetReader.u32());
      if (!Float.isFinite(maxDt)) {
        return null;
      }

      int rem = packetReader.remaining();
      if (rem == 0) {
        return id;
      }

      if (includeFixtureTrailer && rem == 3) {
        packetReader.u8();
        if (packetReader.u16() == 0x55aa) {
          return id;
        }
      }
      return null;
    } catch (IndexOutOfBoundsException | IllegalArgumentException ex) {
      return null;
    }
  }

  private static String named(String namedKey) {
    return namedKey.isBlank()
        ? ""
        : namedKey.substring(0, 1) + namedKey.substring(1).toLowerCase(Locale.ROOT);
  }

  public boolean start(Database db, Path root, Session clientSession, byte[] body, long now) {
    return start(db, root, clientSession, body, now, null);
  }

  public boolean start(Database db, Path root, Session clientSession, byte[] body, long now,
      NativeLaunchBook launches) {
    if (clientSession == null
        || clientSession.villageEntry()
        || clientSession.characterId() <= 0
        || clientSession.playerSerial() == 0
        || clientSession.combatPlayerHp() == 0) {
      return reject("dead or unbound actor");
    }

    Integer hash = readPayload(body);
    if (launches != null && launches.practiceRequested(db, root, clientSession, hash)) {
      return startPractice(db, clientSession, launches.practiceDoubleSlash(), now);
    }
    Definition definition = hash == null ? null : load(root).get(hash);
    if (definition == null) {
      return reject("unknown skill or unsupported wire shape");
    }
    if (coolingDown(definition, now)) {
      return reject("cooldown");
    }
    List<Double> projectile = new ArrayList<>(fromXml(root, definition.id));
    Learned learned = readLearnedSkill(db, clientSession, definition, projectile, root, launches);
    if (learned == null) {
      return false;
    }
    return openCastWindow(clientSession, definition, projectile, learned, now);
  }

  private boolean coolingDown(Definition definition, long now) {
    Long release = ready.get(definition.id);
    return release != null && now - release < 0;
  }

  private boolean startPractice(
      Database db, Session actor, PracticeDoubleSlash.Verified source, long now) {
    if (source == null) {
      return reject("unverified original practice timeline");
    }
    if (coolingDown(source.definition(), now)) {
      return reject("cooldown");
    }
    if (!db.solo().enabled() || actor.actorStatusValues().getOrDefault("AttackSpeed", Double.NaN) != 1.0
        || !readPracticeSkill(db, actor) || !PracticeDoubleSlash.current(actor)) {
      return reject("unverified ordinary practice owner or skill");
    }
    var plan = source.plan();
    return openCastWindow(actor, source.definition(), plan.rates(), new Learned(1, null, plan), now);
  }

  private static boolean readPracticeSkill(Database db, Session actor) {
    String sql = """
        SELECT skill.level FROM character_skill skill
        JOIN game_character role ON role.id=skill.character_id JOIN account a ON a.id=role.account_id
        JOIN ClassInfo ci ON CAST(ci.ClassType AS INTEGER)=role.class_id
        WHERE role.id=? AND a.id=? AND a.login=? AND role.delete_at IS NULL
          AND ci.Id='F_WARRIOR' AND skill.skill_id=?
        """;
    try (var connection = db.open(); var query = connection.prepareStatement(sql)) {
      query.setLong(1, actor.characterId());
      query.setLong(2, actor.accountId());
      query.setString(3, actor.account());
      query.setString(4, PracticeDoubleSlash.SKILL);
      try (var rows = query.executeQuery()) {
        return rows.next() && rows.getInt(1) == 1 && !rows.next();
      }
    } catch (SQLException failure) {
      throw new IllegalStateException("Cannot read verified practice skill ownership", failure);
    }
  }

  public record PaidPractice(long castId, long startNanos, long endNanos) {}

  public PaidPractice paidPractice(Session actor) {
    if (practicePlan == null || actor != practiceOwner || !PracticeDoubleSlash.current(actor)
        || actor.playerSerial() != castingSerial || !Objects.equals(practiceRun, actor.dungeonRunId())) {
      return null;
    }
    if (actor.combatPlayerHp() == 0) {
      return null;
    }
    var second = practicePlan.segments().getLast();
    return new PaidPractice(contacts.getFirst().castId(), practiceStart + second.start(),
        practiceStart + second.end());
  }

  /** Only read following a successful start; this never consumes the first contact. */
  public Contact paidContact() {
    if (contacts.isEmpty()) {
      return null;
    }
    return contacts.getFirst();
  }

  private static Learned readLearnedSkill(
      Database db, Session clientSession, Definition definition, List<Double> projectile,
      Path root, NativeLaunchBook launches) {
    int lv;
    NativeLaunchClock clock = null;
    try (Connection connection = db.open();
        PreparedStatement findCharacterSkill =
            connection.prepareStatement(
                "SELECT level FROM character_skill WHERE character_id=? AND skill_id=?")) {
      findCharacterSkill.setInt(1, clientSession.characterId());
      findCharacterSkill.setString(2, definition.id);
      try (ResultSet rs = findCharacterSkill.executeQuery()) {
        if (!rs.next() || (lv = rs.getInt(1)) < 1 || lv > definition.max) {
          reject("not learned or invalid learned level");
          return null;
        }
      }
      // Explicit projectile XML is authoritative when present. Otherwise, legacy SkillIds may
      // point exclusively to conditional variants, even when their count matches AttackNum.
      if (projectile.isEmpty()) {
        if (!appendDatabaseProjectiles(connection, definition.id, projectile)) {
          return null;
        }
        if (launches != null
            && launches.useBase(db, root, connection, clientSession, definition, lv, projectile)) {
          // The named direct shot is neutral. Leave the base skill's per-contact rate untouched.
          projectile.clear();
          clock = launches.unitClock(definition.id, clientSession);
        }
      }

    } catch (SQLException sqlFailure) {
      throw new IllegalStateException("Cannot read learned skill", sqlFailure);
    }
    return new Learned(lv, clock, null);
  }

  private static boolean appendDatabaseProjectiles(
      Connection connection, String skillId, List<Double> projectile) throws SQLException {
    try (PreparedStatement q2 =
        connection.prepareStatement(
            "SELECT AttackPowerRate FROM Projectile WHERE SkillIds=? AND AttackPowerRate IS NOT NULL ORDER BY src_file,CAST(_ordinal AS INTEGER),row_id LIMIT 257")) {
      q2.setString(1, skillId);
      try (ResultSet rs = q2.executeQuery()) {
        while (rs.next()) {
          projectile.add(rs.getDouble(1));
        }
      }
      return true;
    } catch (SQLException failure) {
      if (failure.getErrorCode() != org.sqlite.SQLiteErrorCode.SQLITE_ERROR.code
          || hasLegacyProjectileColumns(connection)) {
        throw failure;
      }
      return reject("missing legacy projectile definitions");
    }
  }

  private static boolean hasLegacyProjectileColumns(Connection connection) throws SQLException {
    try (var check = connection.prepareStatement(
        """
        SELECT count(*) FROM pragma_table_info('Projectile')
        WHERE lower(name) IN ('attackpowerrate','skillids','src_file','_ordinal','row_id')
        """);
        var rows = check.executeQuery()) {
      return rows.next() && rows.getInt(1) == 5;
    }
  }

  private void setTiming(long now, int count, NativeLaunchClock clock) {
    if (clock == null) {
      until = now + (long) (Math.clamp(count * .3 + .5, .8, 6) * 1e9);
      nextEligible = 0;
      pulse = 0;
      return;
    }
    nextEligible = now + clock.first();
    pulse = clock.period();
    until = now + clock.end();
  }

  private boolean openCastWindow(
      Session clientSession, Definition definition, List<Double> projectile, Learned learned, long now) {
    int lv = learned.level();
    double total = definition.rateAt(lv),
        mp = clientSession.combatPlayerMp(),
        maximum = clientSession.actorStatusValues().getOrDefault("MaxMp", 0d);
    if (!Double.isFinite(maximum) || maximum <= 0 || !Double.isFinite(mp)) {
      return reject("missing authoritative MaxMp");
    }

    // A negative value is Session's uninitialized sentinel, not an empty mana pool.
    // Do not refill on an identity reprint/sector reload: retain the last observed debit.
    if (manaOwner != clientSession.characterId()) {
      lastMp = Double.NaN;
      manaOwner = clientSession.characterId();
    }
    if (mp < 0) {
      mp = Double.isNaN(lastMp) ? maximum : lastMp;
    }

    mp = Math.clamp(mp, 0d, maximum);
    double cost = Math.ceil(definition.mp <= 1 ? definition.mp * maximum : definition.mp);
    if (cost > mp) {
      return reject("insufficient MP " + mp + " < " + cost);
    }

    castingSerial = clientSession.playerSerial();
    long acceptedCast = ++castSequence;
    var parts = new ArrayList<Contact>();
    boolean mapped =
        projectile.size() == definition.hits
            && projectile.stream().allMatch(x -> Double.isFinite(x) && x > 0);
    // Skill rates are per segment in SDB; 75% and 125% projectiles retain their native relative
    // power.
    for (int i = 0; i < definition.hits; i++) {
      parts.add(
          new Contact(
              total * (mapped ? projectile.get(i) / 100 : 1),
              named(definition.element),
              named(definition.physical),
              definition.id,
              acceptedCast,
              i));
    }

    lastMp = mp - cost;
    clientSession.combatPlayerMp(lastMp);
    contacts = List.copyOf(parts);
    next = 0;
    long cd = definition.ordinaryCooldownNanos();
    ready.put(definition.id, now + cd);
    setAcceptedTiming(clientSession, now, definition, learned);
    org.jfzr.practice.zenith.PracticeContacts.opened(
        clientSession, contacts, lv, now, until, cd, mp, cost, lastMp, mapped);
    return true;
  }

  private void setAcceptedTiming(Session owner, long now, Definition definition, Learned learned) {
    practicePlan = learned.practice();
    practiceOwner = null;
    practiceRun = null;
    if (practicePlan == null) {
      setTiming(now, definition.hits(), learned.clock());
      return;
    }
    practiceOwner = owner;
    practiceRun = owner.dungeonRunId();
    practiceStart = now;
    until = now + practicePlan.end();
    pulse = 0;
    nextEligible = 0;
  }

}
