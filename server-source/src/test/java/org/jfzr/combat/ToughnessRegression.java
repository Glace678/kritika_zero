package org.jfzr.combat;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/** Standalone CLI assertions use synthetic contacts and a disposable database clone only. */
public final class ToughnessRegression {
  private static int checks;

  private static void check(boolean ok, String message) {
    checks++;
    if (!ok) {
      throw new AssertionError(message);
    }
  }

  private static final ToughnessEngine.Policy POLICY =
      new ToughnessEngine.Policy(true, 1.15, .45, .3, .2, 1500, 1000);

  private static ToughnessEngine.Hit hit(
      long cast, int part, double rate, double damage, ToughnessEngine.HitType type) {
    return new ToughnessEngine.Hit(cast, part, rate, damage, "Fire", "Smash", type, false);
  }

  private static void lifecycle() {
    var toughnessEngine = ToughnessEngine.fixture(POLICY, 8, 200, true, Map.of());
    check(
        toughnessEngine.hit(8, hit(1, 0, 1, 5, ToughnessEngine.HitType.BASIC), 100),
        "first native hit");
    check(toughnessEngine.snapshot(8, 100).current() == 100, "native rate, not client damage");
    check(
        !toughnessEngine.hit(8, hit(1, 0, 1, 999, ToughnessEngine.HitType.EX), 110),
        "duplicate server contact");
    check(toughnessEngine.snapshot(8, 110).current() == 100, "no duplicate decrement");
    check(toughnessEngine.hit(8, hit(2, 0, 1, 5, ToughnessEngine.HitType.CRASH), 120), "break hit");
    check(toughnessEngine.snapshot(8, 120).broken(), "broken");
    check(toughnessEngine.multiplier(8, 120) == 1.15, "vulnerability exposed");
    check(
        !toughnessEngine.hit(8, hit(3, 0, 1, 5, ToughnessEngine.HitType.BASIC), 140),
        "broken window not refreshed");
    check(toughnessEngine.snapshot(8, 1619).broken(), "exact deadline minus one");
    check(
        !toughnessEngine.snapshot(8, 1620).broken(), "exact deadline recovers without new damage");
    check(
        toughnessEngine.snapshot(8, 1620).current() == 200
            && toughnessEngine.multiplier(8, 1620) == 1,
        "full recovery");
    check(
        !toughnessEngine.hit(8, hit(4, 0, 1, 5, ToughnessEngine.HitType.BASIC), 2000),
        "recovery immunity");
    check(
        toughnessEngine.hit(8, hit(4, 0, 1, 5, ToughnessEngine.HitType.BASIC), 2620),
        "immunity ends exactly");
    toughnessEngine.phase(8, 2800);
    check(toughnessEngine.snapshot(8, 2800).current() == 200, "boss phase reset");
    check(
        !toughnessEngine.hit(8, hit(5, 0, 5, 5, ToughnessEngine.HitType.EX), 2801),
        "phase transition immune");
    toughnessEngine.remove(8);
    check(toughnessEngine.snapshot(8, 3000) == null, "despawn releases target");
    toughnessEngine.reset();
    check(toughnessEngine.drain(4000).isEmpty(), "room/tower reset releases feedback");
  }

  private static void nativeElementalAndNullSafety() {
    var nullHit = new ToughnessEngine.Hit(1, 0, 1, 5, null, null, ToughnessEngine.HitType.BASIC, false);
    var blankHit = new ToughnessEngine.Hit(2, 0, 1, 5, "   ", "", ToughnessEngine.HitType.BASIC, false);
    check(ToughnessDamageFormula.nativeLoss(Map.of(), nullHit) == 100.0, "null attributes do not throw NPE");
    check(ToughnessDamageFormula.nativeLoss(Map.of(), blankHit) == 100.0, "blank attributes use factor 1");

    var fireImmune = Map.of("TG_ElementalDmgRate_FIRE", "0.0");
    var singleFire = new ToughnessEngine.Hit(3, 0, 1, 5, "FIRE", "NONE", ToughnessEngine.HitType.SKILL, false);
    var multiFireIce = new ToughnessEngine.Hit(4, 0, 1, 5, "FIRE ICE", "NONE", ToughnessEngine.HitType.SKILL, false);
    var multiIceFire = new ToughnessEngine.Hit(5, 0, 1, 5, "ICE FIRE", "NONE", ToughnessEngine.HitType.SKILL, false);
    check(ToughnessDamageFormula.nativeLoss(fireImmune, singleFire) == 0.0, "single FIRE immunity");
    check(ToughnessDamageFormula.nativeLoss(fireImmune, multiFireIce) == 0.0, "multi FIRE ICE immunity");
    check(ToughnessDamageFormula.nativeLoss(fireImmune, multiIceFire) == 0.0, "multi ICE FIRE immunity");

    var rates = Map.of("TG_ElementalDmgRate_FIRE", "0.5", "TG_PhysicalDmgRate_SMASH", "1.2");
    var singleNormal = new ToughnessEngine.Hit(6, 0, 1, 5, "Fire", "Smash", ToughnessEngine.HitType.BASIC, false);
    check(Math.abs(ToughnessDamageFormula.nativeLoss(rates, singleNormal) - 60.0) < 1e-9,
        "single element and physical rates unchanged");
    var comboEngine = ToughnessEngine.fixture(POLICY, 31, 300, true, rates);
    check(comboEngine.hit(31, new ToughnessEngine.Hit(7, 0, 1, 5, "Fire", "Smash", ToughnessEngine.HitType.BASIC, false), 100),
        "combo hit 1 accepted");
    check(comboEngine.hit(31, new ToughnessEngine.Hit(7, 1, 1, 5, "Fire", "Smash", ToughnessEngine.HitType.BASIC, false), 110),
        "combo hit 2 accepted");
    check(Math.abs(comboEngine.snapshot(31, 110).current() - 180.0) < 1e-9,
        "multi-hit single-element toughness depletion unchanged");
  }

  private static void batch() {
    var toughnessEngine = ToughnessEngine.fixture(POLICY, 1, 1e9, false, Map.of());
    for (int i = 2; i <= 128; i++) {
      toughnessEngine.add(i, 1e9, false, Map.of(), 0);
    }

    for (int target = 1; target <= 128; target++) {
      check(
          toughnessEngine.hit(target, hit(100, 0, 1, 10, ToughnessEngine.HitType.EX), 1000),
          "AOE target accepted");
      check(
          !toughnessEngine.hit(target, hit(100, 0, 1, 10, ToughnessEngine.HitType.EX), 1000),
          "AOE duplicate ignored");
      check(toughnessEngine.snapshot(target, 1000).current() == 1e9 - 25, "EX coefficient");
    }
    check(toughnessEngine.drain(1000).size() == 128, "coalesced one snapshot per target");
    check(toughnessEngine.drain(1000).isEmpty(), "no duplicate delta flush");
    var hitFeedbackValidator = new HitFeedbackValidator();
    for (int i = 1; i <= 10000; i++) {
      check(hitFeedbackValidator.claim(i, 0, 1, i), "bounded trusted-token window");
    }

    check(hitFeedbackValidator.size() <= 8192, "bounded token memory");
    check(!hitFeedbackValidator.claim(1, 0, 1, 10001), "retired server contact cannot reappear");
    check(
        hitFeedbackValidator.claim(1, 0, 1, 10002, true),
        "independent normal-attack identity namespace");
    hitFeedbackValidator.reset();
    check(hitFeedbackValidator.claim(1, 0, 1, 10003), "new room can reuse the same identity");
    var profile = org.jfzr.balance.SingleplayerBalanceProfile.VANILLA;
    check(
        !ToughnessEngine.Policy.fromProfile(profile).enabled(),
        "vanilla disables solo feedback entirely");
    var properties = new Properties();
    properties.setProperty("singleplayer.rebalance.p6.feedback.publish-ms", "37");
    properties.setProperty("singleplayer.rebalance.p6.feedback.ex", "3.0");
    var tuned =
        org.jfzr.balance.SingleplayerBalanceProfile.fromProperties(
            properties, org.jfzr.balance.SingleplayerBalanceProfile.DEFAULT_PHASE4);
    check(
        tuned.feedback().publishMs() == 37 && tuned.feedback().ex() == 3,
        "profile controls cadence and EX cost");
    check(
        "SKILL".equals(P6SkillTags.forSkill("P6_UNMAPPED_ID")),
        "unmapped skill uses ordinary fallback");
    check(!hitFeedbackValidator.claim(0, 0, 1, 0), "no client zero token");
    check(!hitFeedbackValidator.claim(1, -1, 1, 0), "invalid segment");
    crossStreamEvictionIsolation();
    basicBurstDedup();
    verifyFeedbackGeometry();
  }

  private static void crossStreamEvictionIsolation() {
    var validator = new HitFeedbackValidator();
    check(validator.claim(10, 0, 1, 100, false), "register active skill cast segment 0");
    for (int i = 1; i <= 9000; i++) {
      check(validator.claim(i, 0, 1, 100L + i, true), "basic stream fill " + i);
    }
    check(validator.size() <= 8192, "bounded total token memory across streams");
    check(
        validator.claim(10, 1, 1, 10000L, false),
        "basic flood must not evict or starve active skill segment 1");
    check(
        validator.claim(10, 2, 1, 10001L, false),
        "basic flood must not evict or starve active skill segment 2");
    check(
        !validator.claim(10, 0, 1, 10002L, false),
        "duplicate skill segment 0 remains rejected");
  }

  private static void basicBurstDedup() {
    var burstEngine = ToughnessEngine.fixture(POLICY, 201, 500, false, Map.of());
    burstEngine.add(202, 500, false, Map.of(), 0);
    long now = 5_000_000_000L;
    for (int i = 0; i < 10; i++) {
      burstEngine.accepted(201, null, 100, false, now);
    }
    var snapshot = burstEngine.snapshot(201, now);
    check(!snapshot.broken(), "same-ns 10x basic burst does not break toughness");
    check(snapshot.current() == 400, "same-ns 10x basic burst applies exactly once");

    burstEngine.accepted(202, null, 100, false, now);
    check(burstEngine.snapshot(202, now).current() == 400, "basic dedup is per target");

    long justBefore = now + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS - 1L;
    burstEngine.accepted(201, null, 100, false, justBefore);
    check(burstEngine.snapshot(201, justBefore).current() == 400, "basic hit inside window ignored");

    long atWindow = now + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS;
    burstEngine.accepted(201, null, 100, false, atWindow);
    check(burstEngine.snapshot(201, atWindow).current() == 300, "basic hit after window accepted");

    var validator = new HitFeedbackValidator();
    long wrapStart = Long.MAX_VALUE - 20_000_000L;
    check(validator.claimBasic(9, wrapStart), "basic claim near wrap start");
    check(
        !validator.claimBasic(9, wrapStart + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS - 1L),
        "wrap-safe basic dedup rejects inside window");
    check(
        validator.claimBasic(9, wrapStart + HitFeedbackValidator.BASIC_MIN_INTERVAL_NANOS),
        "wrap-safe basic dedup accepts at window");
  }

  private static Map<String, String> classifications() throws IOException {
    Map<String, String> ids = new TreeMap<>();
    var stream = ToughnessRegression.class.getResourceAsStream("/p6-verified-skill-tags.tsv");
    check(stream != null, "packaged P6 skill tags");
    try (var input = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
      for (String line; (line = input.readLine()) != null; ) {
        if (line.isBlank() || line.startsWith("#")) {
          continue;
        }

        var parts = line.split("\\t", -1);
        check(
            parts.length == 2 && ids.putIfAbsent(parts[0], parts[1]) == null, "unique source tag");
        check(
            parts[1].equals(P6SkillTags.forSkill(parts[0])),
            "each packaged tag resolved by exact skill ID");
      }
    }
    check(ids.size() == 99, "all approved skill IDs installed");
    check(Collections.frequency(ids.values(), "CRASH") == 42, "all 42 CRASH classifications");
    check(Collections.frequency(ids.values(), "EX") == 57, "all 57 EX classifications");
    return ids;
  }

  private static void tuning() throws IOException {
    var ids = classifications();
    var props = new Properties();
    props.setProperty("singleplayer.rebalance.p6.feedback.crash", "3.25");
    props.setProperty("singleplayer.rebalance.p6.feedback.ex", "4.50");
    var profile =
        org.jfzr.balance.SingleplayerBalanceProfile.fromProperties(
            props, org.jfzr.balance.SingleplayerBalanceProfile.DEFAULT_PHASE4);
    var policy = ToughnessEngine.Policy.fromProfile(profile);
    int serial = 97;
    var fallback = ToughnessEngine.fixture(policy, serial, 1000, false, Map.of());
    var nativeGauge =
        ToughnessEngine.fixture(
            policy, serial, 1000, true, Map.of("TG_SuperArmorCrashRate", "1.25"));
    double remaining = 1000;
    double nativeRemaining = 1000;
    int seq = 0;
    for (String type : List.of("CRASH", "EX", "SKILL")) {
      String id =
          ids.entrySet().stream()
              .filter(entry -> entry.getValue().equals(type))
              .map(Map.Entry::getKey)
              .findFirst()
              .orElse("P6_UNMAPPED_ID");
      var contact = new SkillCast.Contact(0.1, "Fire", "Smash", id, ++seq, 0);
      fallback.accepted(serial, contact, 12, false, 100 + seq);
      nativeGauge.accepted(serial, contact, 12, false, 100 + seq);
      double crashMultiplier;
      if (type.equals("CRASH")) {
        crashMultiplier = 3.25;
      } else {
        if (type.equals("EX")) {
          crashMultiplier = 4.50;
        } else {
          crashMultiplier = 1;
        }
      }
      remaining -= 12 * (crashMultiplier);
      nativeRemaining -= 10 * (type.equals("CRASH") ? 1.25 : 1);
      check(
          fallback.snapshot(serial, 100 + seq).current() == remaining,
          "verified ID applies configured fallback weight");
      check(
          nativeGauge.snapshot(serial, 100 + seq).current() == nativeRemaining,
          "native TG precedence remains unchanged");
    }
  }

  private static void waveSpawn(
      StageCombatState room, Session session, int serial, WaveSpawner.WaveNpc npc) {
    byte[] spawn = WaveSpawner.buildCreateNpc(npc, serial, session.playerSerial());
    room.noteFrame(session, 1, 27988, spawn);
    check(
        room.toughness().snapshot(serial, System.nanoTime()) != null,
        "authoritative boss gauge registered");
  }

  private static void bossReplacement(Path resources, Database database) {
    WaveSpawner.bindResourceRoot(resources.toString());
    NpcClassifier.bindResourceRoot(resources.toString());
    NpcClassifier.bindDatabase(database);
    var wave =
        WaveSpawner.groups("Ep05Stage05", "Sector06").stream()
            .filter(waveGroup -> "ZealotLeaderBoss".equals(waveGroup.destroyedNpcId))
            .findFirst()
            .orElseThrow();
    var newBoss =
        wave.pools.stream()
            .flatMap(List::stream)
            .filter(waveNpc -> "ZealotDevil".equals(waveNpc.npcId))
            .findFirst()
            .orElseThrow();
    var room = new StageCombatState();
    var clientSession = new Session("p6-wave-regression", null, Stage.GAME);
    clientSession.currentStage("Ep05Stage05");
    clientSession.dungeonRunId("p6-wave-regression");
    clientSession.playerSerial(881);
    room.bindCombat(database, resources, clientSession, 50, 50, "NORMAL");
    int before = 51001, next = 51002;
    var prior = new WaveSpawner.WaveNpc(wave.destroyedNpcId, 0, 0, 0, 0, 1, 1, "", 1, 1, 1, 100);
    waveSpawn(room, clientSession, before, prior);
    waveSpawn(room, clientSession, next, newBoss);
    verifyReplacementGauge(room, clientSession, before, next, wave.destroyedNpcId);
  }

  private static void wire() {
    var toughnessEngine = ToughnessEngine.fixture(POLICY, 91, 200, true, Map.of());
    List<Packet> list = CombatFeedbackSync.frames(toughnessEngine.snapshot(91, 0));
    check(list.size() == 2, "two existing native message types");
    for (Packet packet : list) {
      var decoded = NativeStructuredCodec.decode(packet.opcode(), packet.body());
      check(decoded.values().get("ActorSerial").equals(91L), "native actor identity round trip");
      check(
          java.util.Arrays.equals(
              NativeStructuredCodec.encode(packet.opcode(), decoded.values()), packet.body()),
          "native status byte round trip");
    }
  }

  private static void resources(Path root, Path dbpath) {
    var toughnessCatalog = new ToughnessCatalog(root);
    check(
        toughnessCatalog.unitCount() == 149
            && toughnessCatalog.armorCount() == 4
            && toughnessCatalog.gaugeCount() == 1,
        "native table shapes");
    check(
        toughnessCatalog.unit(1) == 148 && toughnessCatalog.unit(75) == 133012,
        "native level unit values");
    var configured = new org.jfzr.balance.SoloBalance(true, 0, 0, 0, 1, 150, 0);
    try (Database db = new Database(dbpath.toString(), configured)) {
      var lookup = toughnessCatalog.npc(db, "ActionNamed_Chrok");
      check("3000".equals(lookup.get("MaxToughnessGauge")), "authoritative native NPC maximum");
      check("15".equals(lookup.get("TG_Off_ResetTime")), "authoritative native recovery time");
      bossReplacement(root, db);
    }
  }

  private static void vectors(Path out) throws Exception {
    List<String> rows = new ArrayList<>();
    rows.add("rate\tarmor\tignore\tcap\telement\tphysical\tcrash\texpected");
    for (int i = 0; i < 240; i++) {
      double rate = (i % 12 + 1) * .25,
          armor = i % 4 * 20,
          ignored = i % 5 * 15,
          cap = i % 3 == 0 ? 0 : 125;
      double element = i % 2 == 0 ? 1.2 : .8,
          physical = i % 3 == 0 ? 1.3 : 1,
          crash = i % 7 == 0 ? 2 : 1;
      var lookup =
          Map.of(
              "TG_SetArmor",
              "" + armor,
              "TG_SetIgnoreLessDmg",
              "" + ignored,
              "TG_SetMaxDmg",
              "" + cap,
              "TG_ElementalDmgRate_FIRE",
              "" + element,
              "TG_PhysicalDmgRate_SMASH",
              "" + physical,
              "TG_SuperArmorCrashRate",
              "" + crash);
      var toughnessEngine = ToughnessEngine.fixture(POLICY, 1, 10000, true, lookup);
      toughnessEngine.hit(1, hit(i + 1, 0, rate, 5, ToughnessEngine.HitType.CRASH), 100);
      double actual = 10000 - toughnessEngine.snapshot(1, 100).current();
      rows.add(
          rate + "\t" + armor + "\t" + ignored + "\t" + cap + "\t" + element + "\t" + physical
              + "\t" + crash + "\t" + actual);
    }
    Files.write(out, rows);
  }

  private static void wraparound() throws Exception {
    var fresh = ToughnessEngine.fixture(POLICY, 7, 200, true, Map.of());
    check(fresh.hit(7, hit(1, 0, 1, 5, ToughnessEngine.HitType.BASIC), Long.MIN_VALUE + 10L), "fresh negative now");
    var engine = ToughnessEngine.fixture(POLICY, 12, 200, true, Map.of());
    long t0 = Long.MAX_VALUE - 500L;
    check(engine.hit(12, hit(1, 0, 1, 5, ToughnessEngine.HitType.BASIC), t0 - 10L), "pre-wrap hit");
    check(engine.hit(12, hit(2, 0, 1, 5, ToughnessEngine.HitType.CRASH), t0), "wrap break hit");
    long breakUntil = t0 + 1500L;
    long immuneUntil = breakUntil + 1000L;
    check(engine.snapshot(12, breakUntil - 1L).broken(), "wrap break before deadline");
    check(!engine.snapshot(12, breakUntil).broken(), "wrap break recovers at exact deadline");
    check(!engine.hit(12, hit(3, 0, 1, 5, ToughnessEngine.HitType.BASIC), immuneUntil - 1L), "wrap immunity active");
    check(engine.hit(12, hit(3, 0, 1, 5, ToughnessEngine.HitType.BASIC), immuneUntil), "wrap immunity ends");
    engine.phase(12, Long.MAX_VALUE - 100L);
    check(!engine.hit(12, hit(4, 0, 1, 5, ToughnessEngine.HitType.BASIC), Long.MAX_VALUE + 899L), "wrap phase immune");
    check(engine.hit(12, hit(4, 0, 1, 5, ToughnessEngine.HitType.BASIC), Long.MAX_VALUE + 900L), "wrap phase ends");
    var mods = new CombatModifiers();
    long start = Long.MAX_VALUE - 50L, end = start + 100L;
    mods.put("timed", Map.of("AttackPower", 10.0), end);
    mods.putPermanent("perm", Map.of("AttackPower", 5.0));
    var base = Map.of("AttackPower", 100.0);
    check(mods.apply(base, start).get("AttackPower") == 115.0, "wrap timed+perm before wrap");
    check(mods.apply(base, end - 1L).get("AttackPower") == 115.0, "wrap timed+perm after wrap");
    check(mods.apply(base, end).get("AttackPower") == 105.0, "wrap timed expires, perm stays");
    check(mods.apply(base, Long.MAX_VALUE).get("AttackPower") == 105.0, "perm survives MAX_VALUE");
    check(mods.apply(base, Long.MIN_VALUE).get("AttackPower") == 105.0, "perm survives MIN_VALUE");
    towerBuffBounds();
  }

  private static void towerBuffBounds() throws Exception {
    Path dir = Files.createTempDirectory("tower-buffs-bounds-");
    try {
      Path db = Files.createDirectories(dir.resolve("Common/Database/Buff"));
      String[] durs = {"Infinity", "-Infinity", "NaN", "0", "-2", "86401", "-1", "10"};
      StringBuilder defs = new StringBuilder("<Root><Buffs>");
      StringBuilder floors = new StringBuilder("<SelectBuffListOnFloor>");
      StringBuilder table = new StringBuilder("<BuffTable>");
      for (int i = 0; i < durs.length; i++) {
        String id = "B" + i;
        defs.append("<item><Id value='").append(id)
            .append("'/><StateId value='Buff_SetStatusDelta'/><Levels><item><Level value='1'/><Params>")
            .append("<item><key value='StatusId'/><value value='AttackPower'/></item>")
            .append("<item><key value='StatusDeltaValue'/><value value='5'/></item>")
            .append("</Params></item></Levels></item>");
        floors.append("<item><key value='").append(i + 1)
            .append("'/><value><item value='").append(id).append("'/></value></item>");
        table.append("<item><ConditionFunc value=''/><StartTime value='0'/><BuffId value='")
            .append(id).append("'/><Level value='1'/><Duration value='").append(durs[i]).append("'/></item>");
      }
      Files.writeString(db.resolve("StageBuff.xml"), defs.append("</Buffs></Root>").toString());
      Files.writeString(dir.resolve("Common/Database/StatusDeltaInfo.xml"), "<Root><List/></Root>");
      var cfg = CombatXml.parseBytes(("<Cfg>" + floors + "</SelectBuffListOnFloor>" + table + "</BuffTable></Cfg>")
          .getBytes(StandardCharsets.UTF_8));
      var buffs = new TowerBuffs(dir, cfg);
      var mods = new CombatModifiers();
      var rng = new Random(0);
      for (int floor = 1; floor <= 6; floor++) {
        check(!buffs.claim(floor, new HashSet<>(), mods, Long.MAX_VALUE - 10L, rng), "reject bad duration " + floor);
      }
      long now = Long.MAX_VALUE - 100L;
      check(buffs.claim(7, new HashSet<>(), mods, now, rng), "accept permanent -1");
      check(buffs.claim(8, new HashSet<>(), mods, now, rng), "accept finite timed 10s");
      long timedEnd = now + 10_000_000_000L;
      check(mods.apply(Map.of("AttackPower", 10.0), timedEnd - 1L).get("AttackPower") == 20.0, "tower timed+perm");
      check(mods.apply(Map.of("AttackPower", 10.0), timedEnd).get("AttackPower") == 15.0, "tower timed expired");
    } finally {
      try (var walk = Files.walk(dir)) {
        walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  public static void main(String[] args) throws Exception {
    lifecycle();
    nativeElementalAndNullSafety();
    wraparound();
    batch();
    tuning();
    wire();
    if (args.length > 0) {
      resources(Path.of(args[0]), Path.of(args[1]));
      vectors(Path.of(args[2]));
    }
    System.out.println(
        "toughness_checks="
            + checks
            + "; authenticated_skill_tags=99; native_wave_fixture=Ep05Stage05/Sector06; "
            + "windows_visual_verified=false");
  }

  private static void verifyFeedbackGeometry() {
    check(
        HitFeedbackValidator.behind(
            new EncounterGeometry.Pose(-1, 0, 1, 0),
            new EncounterGeometry.Pose(0, 0, 1, 0),
            2,
            -.5),
        "verified rear-facing geometry");
    check(
        !HitFeedbackValidator.behind(
            new EncounterGeometry.Pose(1, 0, -1, 0),
            new EncounterGeometry.Pose(0, 0, 1, 0),
            2,
            -.5),
        "front is not rear");
    check(
        !HitFeedbackValidator.behind(null, new EncounterGeometry.Pose(0, 0, 1, 0), 2, -.5),
        "unknown pose");
    check(
        !HitFeedbackValidator.airborne(Double.NaN, 1, 2), "unknown height never earns air reward");
    check(HitFeedbackValidator.airborne(1, 1.5, 1), "known air reach");
    check(
        HitFeedbackValidator.travel(3, 12, 4) == 13,
        "actual floor and vertical movement share one geometry budget");
    check(
        !Double.isFinite(HitFeedbackValidator.travel(0, Double.NaN, 0)),
        "unknown vertical movement has no bonus");
  }

  private static void verifyReplacementGauge(
      StageCombatState room, Session clientSession, int before, int next, String predecessor) {
    var toughnessEngine = room.toughness();
    var now = System.nanoTime();
    check(
        toughnessEngine.hit(next, hit(1, 0, .1, 1, ToughnessEngine.HitType.BASIC), now),
        "deplete the new boss before phase signal");
    var low = toughnessEngine.snapshot(next, now);
    check(
        low.current() < low.maximum() && low.current() > 0,
        "phase test observes nonzero damaged gauge");
    room.onNativeBossReplacement(next, predecessor);
    check(
        toughnessEngine.snapshot(next, System.nanoTime()).current() == low.current(),
        "predecessor still alive cannot reset");
    room.onMonsterDeath(clientSession, before);
    room.onNativeBossReplacement(next, "DifferentBoss");
    check(
        toughnessEngine.snapshot(next, System.nanoTime()).current() == low.current(),
        "unrelated trigger cannot reset");
    long transition = System.nanoTime();
    room.onNativeBossReplacement(next, predecessor);
    var recovered = toughnessEngine.snapshot(next, System.nanoTime());
    check(
        recovered.current() == recovered.maximum() && !recovered.broken(),
        "native XML boss replacement resets gauge");
    check(recovered.immuneUntilNanos() >= transition, "phase protection set from room clock");
    check(
        toughnessEngine.snapshot(before, System.nanoTime()) == null,
        "old boss no longer emits feedback");
    var deltas = toughnessEngine.drain(System.nanoTime());
    check(
        deltas.stream()
            .anyMatch(
                inputSnapshot ->
                    inputSnapshot.serial() == next
                        && inputSnapshot.current() == inputSnapshot.maximum()),
        "one full gauge delta");
    room.onNativeBossReplacement(next, predecessor);
    check(
        toughnessEngine.snapshot(next, System.nanoTime()).immuneUntilNanos()
            == recovered.immuneUntilNanos(),
        "duplicate wave doesn't extend protection");
    check(
        toughnessEngine.drain(System.nanoTime()).isEmpty(),
        "duplicate phase emits no extra status");
  }
}
