import static org.jfzr.fairplay.CombatConsistencyValidator.*;
import static org.jfzr.fairplay.EconomyAndProtocolValidator.*;
import static org.jfzr.fairplay.FairPlayEnforcementEngine.*;
import static org.jfzr.fairplay.MovementConsistencyValidator.*;
import static org.jfzr.fairplay.Signal.Kind.*;

import java.nio.file.*;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import org.jfzr.admin.AdminSupport;
import org.jfzr.combat.*;
import org.jfzr.data.Database;
import org.jfzr.fairplay.*;
import org.jfzr.feature.P12CombatReports;
import org.jfzr.physics.*;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.StageCombatState;
import org.jfzr.session.Session;

/**
 * Pure in-process domain fixtures; no external targets, live accounts or network protocol mutation.
 */
public final class FairPlayValidatorRegression {
  private static int assertions;
  private static final List<String> categories = new ArrayList<>();
  private static final Map<String, Integer> grades = new TreeMap<>();
  private static final Bounds FIELD =
      new Bounds(new Vec(-1000, -10, -1000), new Vec(1000, 50, 1000));
  private static final Authority SPEEDS = new Authority(6, 1, 1, 0, 6, 0);

  private static void check(boolean pass, String label) {
    if (!pass) {
      throw new AssertionError(label);
    }
    assertions++;
  }

  private static FairPlayEnforcementEngine fresh() {
    return new FairPlayEnforcementEngine(Policy.standard());
  }

  private static ServerPhysicsWorld physics(boolean barrier) {
    return new ServerPhysicsWorld(
        true,
        barrier
            ? List.of(new SweptColliderCCD.Box(12, new Vec(1, -1, -1), new Vec(1.1, 3, 1)))
            : List.of(),
        List.of(),
        false,
        inputEvent -> {});
  }

  private static MovementConsistencyValidator motion(boolean barrier) {
    var movementConsistencyValidator = new MovementConsistencyValidator(physics(barrier), FIELD);
    check(
        movementConsistencyValidator.observe(0, 0, Vec.ZERO, 0, SPEEDS, Transition.STAGE_ENTRY)
            == Signal.OK,
        "start");
    return movementConsistencyValidator;
  }

  private static void record(Connection connection, Signal event, Signal.Kind kind, Grade expected)
      throws Exception {
    var fairPlayEnforcementEngine = fresh();
    var decision =
        fairPlayEnforcementEngine.assess(
            1000 + categories.size(), 5000L + categories.size(), event);
    check(!decision.accept(), "reject " + kind);
    check(decision.grade() == expected, "grade " + decision);
    check(event.kind() == kind, "type " + kind);
    check(decision.score() >= 30, "score");
    categories.add(kind.name());
    grades.merge(decision.grade().name(), 1, Integer::sum);
    journal(connection, decision);
    check(verifyJournal(connection), "digest " + kind);
  }

  private static void move(Connection connection) throws Exception {
    var movementConsistencyValidator = motion(false);
    record(
        connection,
        movementConsistencyValidator.observe(
            100, 100, new Vec(4, 0, 0), 0, SPEEDS, Transition.NONE),
        SPEED,
        Grade.OBSERVE);
    check(movementConsistencyValidator.lastAccepted().equals(Vec.ZERO), "no movement commit");
    record(
        connection,
        movementConsistencyValidator.observe(
            200, 200, new Vec(31, 0, 0), 0, SPEEDS, Transition.NONE),
        DISCONTINUITY,
        Grade.QUARANTINE);
    check(
        movementConsistencyValidator
            .observe(201, 201, new Vec(31, 0, 0), 0, SPEEDS, Transition.WARP)
            .allowedEvent(),
        "verified warp");
    movementConsistencyValidator = motion(false);
    check(
        movementConsistencyValidator
            .observe(100, 100, new Vec(0, .5, 0), 0, SPEEDS, Transition.NONE)
            .allowedEvent(),
        "jump");
    record(
        connection,
        movementConsistencyValidator.observe(
            1900, 1900, new Vec(0, 3, 0), 0, SPEEDS, Transition.NONE),
        FLIGHT,
        Grade.CORRECT);
    movementConsistencyValidator = motion(true);
    record(
        connection,
        movementConsistencyValidator.observe(
            300, 300, new Vec(2, 0, 0), 0, SPEEDS, Transition.NONE),
        GEOMETRY,
        Grade.QUARANTINE);
    check(
        !movementConsistencyValidator
            .observe(301, 301, new Vec(2000, 0, 0), 0, SPEEDS, Transition.BLINK)
            .allowedEvent(),
        "bounds");
    movementConsistencyValidator = motion(false);
    check(
        movementConsistencyValidator
            .observe(7000, 8050, Vec.ZERO, 0, SPEEDS, Transition.NONE)
            .allowedEvent(),
        "first clock window");
    record(
        connection,
        movementConsistencyValidator.observe(14000, 16100, Vec.ZERO, 0, SPEEDS, Transition.NONE),
        CLOCK,
        Grade.AUTO_SUSPEND);
    movementConsistencyValidator = motion(false);
    check(
        movementConsistencyValidator
            .observe(1000, 5000, Vec.ZERO, 0, SPEEDS, Transition.NONE)
            .allowedEvent(),
        "clock reorder anchor");
    check(
        movementConsistencyValidator
            .observe(1050, 4990, Vec.ZERO, 0, SPEEDS, Transition.NONE)
            .allowedEvent(),
        "10ms client reorder tolerated");
    check(
        movementConsistencyValidator
            .observe(1100, 4900, Vec.ZERO, 0, SPEEDS, Transition.NONE)
            .allowedEvent(),
        "100ms client reorder tolerated");
    Signal bigRollback =
        movementConsistencyValidator.observe(1150, 2000, Vec.ZERO, 0, SPEEDS, Transition.NONE);
    check(
        bigRollback.kind() == CLOCK && bigRollback.weight() == 65,
        "3000ms client rollback triggers CLOCK(65)");
  }

  private static void combat(Connection connection, double maximum) throws Exception {
    check(maximum > 0, "nonempty damage curve");
    check(damage(maximum * 1.15, maximum).allowedEvent(), "inclusive threshold");
    check(!damage(maximum * 1.16, maximum).allowedEvent(), "strict threshold");
    record(connection, damage(maximum * 10, maximum), DAMAGE, Grade.AUTO_SUSPEND);
    var combatConsistencyValidator = new CombatConsistencyValidator(50);
    check(combatConsistencyValidator.cast(1, 40, 600, 10).allowedEvent(), "cast");
    record(connection, combatConsistencyValidator.cast(1, 500, 600, 10), COOLDOWN, Grade.CORRECT);
    check(combatConsistencyValidator.energy() == 40, "no double debit");
    check(
        combatConsistencyValidator.cast(1, 640, 450, 5).allowedEvent()
            && combatConsistencyValidator.energy() == 35,
        "cast boundary");
    check(!combatConsistencyValidator.cast(2, 641, 450, 40).allowedEvent(), "insufficient");
    record(connection, range(Vec.ZERO, new Vec(9, 0, 0), 10, 10, 3, 6, 200), RANGE, Grade.CORRECT);
    check(!range(Vec.ZERO, Vec.ZERO, 12, 10, 3, 6, 200).allowedEvent(), "area");
    check(health(90, 70, 30, 10, 0, 80, 100).allowedEvent(), "shield");
    check(!health(90, 90, 30, 10, 0, 80, 100).allowedEvent(), "no immunity");
    check(!health(90, 90, 30, 10, 1000, 80, 100).allowedEvent(), "immunity bound");
  }

  private static void economy(Connection connection) throws Exception {
    verifyInventoryUniqueness(connection);

    Signal cap = verifyCurrencyAndProtocol(connection);
    verifyEnforcementAndJournal(connection, cap);
  }

  private static int[] normal(
      DamageFormulaEngine formula,
      DamageFormulaEngine.Actor from,
      DamageFormulaEngine.Actor to,
      DamageFormulaEngine.Attack attack,
      double cap) {
    var rand = new SplittableRandom(0x5eb921dbL);
    int suspended = 0, rejected = 0, alerts = 0, events = 0;
    for (int i = 1; i <= 500; i++) {
      var scorer = fresh();
      var move = new MovementConsistencyValidator(physics(false), FIELD);
      var combat = new CombatConsistencyValidator(6000);
      var economyAndProtocolValidator = new EconomyAndProtocolValidator();
      var authority = new Authority(5 + i % 5, 1.35, 1.65, 2.5, 6, 260);
      long receive = 0;
      double x = 0;
      boolean stopped = false;
      for (int tick = 0; tick < 260; tick++) {
        long send = tick * 60L, lag = rand.nextLong(150, 301);
        receive = Math.max(receive, send + lag);
        Transition mode;
        if (tick == 0) {
          mode = Transition.STAGE_ENTRY;
        } else {
          if (tick % 41 == 0) {
            mode = Transition.BLINK;
          } else {
            mode = Transition.NONE;
          }
        }

        x += mode == Transition.BLINK ? 8 : authority.limit() * .056;
        Vec p = new Vec(x, 0, 5);
        var result = formula.roll(from, to, attack, rand.nextDouble(), rand.nextDouble());
        var samples =
            List.of(
                move.observe(receive, send, p, 0, authority, mode),
                damage(result.amount() * 1.35, cap),
                combat.cast(tick % 8, receive, 300, 10),
                range(p, p.add(new Vec(5, 0, 0)), 42, 42, 4, 7, lag),
                health(100, 84, 20, 4, 0, receive, 80),
                economyAndProtocolValidator.currency(
                    receive, tick % 10 == 0 ? Source.ADMIN : Source.LOOT, 50, 20, 70),
                economyAndProtocolValidator.message(
                    receive, tick, Scene.STAGE, Scene.STAGE, 100, 200));
        for (Signal signal : samples) {
          var decision = scorer.assess(i, receive, signal);
          events++;
          if (!decision.accept()) {
            rejected++;
          }

          if (decision.grade() != Grade.PASS) {
            alerts++;
          }

          if (decision.grade() == Grade.AUTO_SUSPEND) {
            stopped = true;
          }
        }
      }
      if (stopped) {
        suspended++;
      }
    }
    return new int[] {suspended, rejected, alerts, events};
  }

  public static void main(String[] args) throws Exception {
    var damageFormulaEngine = new DamageFormulaEngine(FormulaTables.load(Path.of(args[0])));
    var actor =
        new DamageFormulaEngine.Actor(
            60,
            true,
            "PLAYER",
            Map.of(
                "AttackPower",
                8530d,
                "CriticalDamageRate",
                2.3,
                "DamagePlusRate",
                .35,
                "CriticalRating",
                500d,
                "BackAtkDmgRate",
                1.7,
                "DamagePlusRateForCounter",
                .5));
    var npc = new DamageFormulaEngine.Actor(60, false, "BOSS", Map.of("Armor", 8250d));
    var atk = new DamageFormulaEngine.Attack(3.15, true, false, "", "", true, true, false);
    double cap = ceiling(damageFormulaEngine, actor, npc, atk, 1.35);
    Path path = Files.createTempDirectory("p9-observations-").resolve("tmp.sqlite");
    try (var db = new Database(path.toString());
        var connection = db.open()) {
      createJournal(connection);
      move(connection);
      combat(connection, cap);
      economy(connection);
    }
    try (var db = new Database(path.toString());
        var currentConnection = db.open()) {
      check(
          verifyJournal(currentConnection)
              && AdminSupport.scalar(currentConnection, "SELECT COUNT(*) FROM p9_fairplay_evidence")
                  == 10,
          "reopen");
    }
    verifyConcurrentJournal();
    verifyNullSignalAtomicity();
    verifyCadenceWindowCap();
    verifyMonotonicEpochAndJournal();
    verifyV1MigrationAndTamperDetection();
    verifyMissingTableIdGapAndConsoleData();
    verifyAdversarialBypassesAndCooldownJitter();

    int[] values = normal(damageFormulaEngine, actor, npc, atk, cap);
    verifyBridgeAndNoCeilingSelfCheck();
    verifyHardeningBypassAndJitterRegressions();
    verifyRiskAwareRegistryEviction();
    var out = new LinkedHashMap<String, Object>();
    out.put("scope", "in-process policy recommendations; no account action");
    out.put("cases", categories);
    out.put("grades", grades);
    out.put("assertions", assertions);
    out.put("positiveCategories", categories.size());
    out.put("actors", 500);
    out.put("latencyMs", List.of(150, 300));
    out.put("events", values[3]);
    out.put("falseSuspensionRecommendations", values[0]);
    out.put("falseRejections", values[1]);
    out.put("alerts", values[2]);
    out.put("formulaUpperWithAuthoritativeBoost", cap);
    out.put("verifiedJournalEntries", 10);
    System.out.println(AdminSupport.json(out));
    check(
        assertions >= 55 && categories.size() == 10 && values[0] == 0 && values[1] == 0,
        "quality gate");
  }

  private static void verifyInventoryUniqueness(Connection connection) throws Exception {
    try (var statement = connection.createStatement()) {
      statement.execute(
          "CREATE TABLE character_inventory(id INTEGER,character_id INTEGER,item_serial INTEGER,item_serial_hi INTEGER)");
      statement.execute("INSERT INTO character_inventory VALUES(1,4,24,0),(2,4,25,0)");
    }
    check(inventory(connection, List.of()).isEmpty(), "unique bag");
    var both = inventory(connection, List.of(new Entry(24, new Position(6, Container.ESCROW, 2))));
    check(
        both.size() == 1 && both.getFirst().first().owner() != both.getFirst().second().owner(),
        "owners");
    record(connection, both.getFirst().signal(), DUPLICATE_OID, Grade.AUTO_SUSPEND);
    for (var kind : List.of(Container.MAIL, Container.STORAGE)) {
      check(
          inventory(connection, List.of(new Entry(24, new Position(8, kind, 2)))).size() == 1,
          "other locations");
    }
  }

  private static Signal verifyCurrencyAndProtocol(Connection connection) throws Exception {
    var economyAndProtocolValidator = new EconomyAndProtocolValidator();
    check(
        economyAndProtocolValidator.currency(0, Source.SHOP, 100, -10, 90).allowedEvent(), "shop");
    check(
        !economyAndProtocolValidator.currency(0, Source.UNSPECIFIED, 100, 40, 140).allowedEvent(),
        "origin");
    check(
        !economyAndProtocolValidator.currency(0, Source.SHOP, Long.MAX_VALUE, 1, 0).allowedEvent(),
        "overflow");
    record(
        connection,
        economyAndProtocolValidator.message(0, 0, Scene.TOWN, Scene.STAGE, 1, 30),
        PHASE,
        Grade.CORRECT);
    check(
        !economyAndProtocolValidator.message(0, 1, Scene.TOWN, Scene.TOWN, -1, 30).allowedEvent(),
        "negative");
    check(
        economyAndProtocolValidator.message(0, 1, Scene.TOWN, Scene.TOWN, 1, 30).allowedEvent(),
        "scene");
    check(
        !economyAndProtocolValidator.message(1, 1, Scene.TOWN, Scene.TOWN, 1, 30).allowedEvent(),
        "serial");
    Signal cap = Signal.OK;
    for (int i = 2; i < 100; i++) {
      cap = economyAndProtocolValidator.message(1, i, Scene.STAGE, Scene.STAGE, 1, 30);
    }

    check(cap.kind() == RATE, "rate");
    check(
        economyAndProtocolValidator
            .message(1500, 101, Scene.STAGE, Scene.STAGE, 1, 30)
            .allowedEvent(),
        "refilled");
    return cap;
  }

  private static void verifyEnforcementAndJournal(Connection connection, Signal cap)
      throws Exception {
    var score = fresh();
    var alarm = score.assess(1, 100, cap);
    check(alarm.grade() == Grade.OBSERVE, "L1");
    check(score.assess(1, 100, cap).grade() == Grade.CORRECT, "L2");
    check(score.assess(1, 100, cap).grade() == Grade.QUARANTINE, "L3");
    check(score.assess(1, 100, cap).grade() == Grade.AUTO_SUSPEND, "L4 recommendation");
    check(score.assess(1, 90100, Signal.OK).grade() == Grade.PASS, "3 half-lives");
    score.configure(new Policy(50, 70, 90, 150, 60000));
    check(score.assess(1, 90101, cap).grade() == Grade.PASS, "live policy");
    try {
      connection.createStatement().execute("UPDATE p9_fairplay_evidence SET verdict='change'");
      throw new AssertionError();
    } catch (SQLException safe) {
      check(safe.getMessage().contains("append-only"), "append only");
    }
    check(verifyJournal(connection), "integrity after rejected alteration");
  }

  private static void verifyConcurrentJournal() throws Exception {
    Path dir = Files.createTempDirectory("p9-concurrent-journal-");
    Path dbPath = dir.resolve("concurrent.sqlite");
    int threads = 8;
    int perThread = 10;
    try (var db = new Database(dbPath.toString())) {
      try (var initConn = db.open()) {
        createJournal(initConn);
      }
      var startGate = new CountDownLatch(1);
      var errors = new ConcurrentLinkedQueue<Throwable>();
      var pool = Executors.newFixedThreadPool(threads);
      var futures = new ArrayList<Future<?>>();
      for (int t = 0; t < threads; t++) {
        int workerId = t;
        futures.add(
            pool.submit(() -> runJournalWorker(db, workerId, perThread, startGate, errors)));
      }
      startGate.countDown();
      for (var future : futures) {
        future.get(30, TimeUnit.SECONDS);
      }
      pool.shutdown();
      check(errors.isEmpty(), "concurrent journal errors: " + errors);
      try (var verifyConn = db.open()) {
        check(verifyJournal(verifyConn), "concurrent journal chain intact");
        check(
            AdminSupport.scalar(verifyConn, "SELECT COUNT(*) FROM p9_fairplay_evidence")
                == (long) threads * perThread,
            "concurrent journal count");
      }
    } finally {
      try (var stream = Files.walk(dir)) {
        stream.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
      }
    }
  }

  private static void runJournalWorker(
      Database db,
      int workerId,
      int perThread,
      CountDownLatch startGate,
      ConcurrentLinkedQueue<Throwable> errors) {
    try {
      startGate.await(10, TimeUnit.SECONDS);
      var engine = fresh();
      for (int i = 0; i < perThread; i++) {
        var signal = damage(50_000 + workerId * 100 + i, 1_000);
        var decision =
            engine.assess(10_000L + workerId * 100L + i, 50_000L + workerId * 100L + i, signal);
        try (var conn = db.open()) {
          journal(conn, decision);
        }
      }
    } catch (Throwable failure) {
      errors.add(failure);
    }
  }

  private static void verifyNullSignalAtomicity() {
    var engine = fresh();
    var initial = engine.assess(77, 1000L, new Signal(DAMAGE, 60, 200, 100, false));
    check(Math.abs(initial.score() - 60.0) < 1e-9 && initial.at() == 1000L, "seed score 60");
    boolean threw = false;
    try {
      engine.assess(77, 31_000L, null);
    } catch (NullPointerException expected) {
      threw = true;
    }
    check(threw, "null signal throws NPE");
    var after = engine.assess(77, 1000L, Signal.OK);
    check(after.at() == 1000L, "null signal must not mutate clock");
    check(Math.abs(after.score() - 60.0) < 1e-9, "null signal must not decay score");
  }

  private static void verifyCadenceWindowCap() {
    var engine = fresh();
    var soft = new Signal(DAMAGE, 40, 1300, 1000, false);
    Decision sixth = null;
    Decision twelfth = null;
    for (int step = 0; step < 12; step++) {
      var decision = engine.assess(88, step * 30_000L, soft);
      if (step == 5) {
        sixth = decision;
      } else if (step == 11) {
        twelfth = decision;
      }
    }
    check(sixth != null && sixth.grade() == Grade.QUARANTINE && sixth.score() >= 85.0,
        "30s cadence escalates to QUARANTINE on long-window cap");
    check(twelfth != null && twelfth.grade() == Grade.AUTO_SUSPEND && twelfth.score() >= 100.0,
        "30s cadence escalates to AUTO_SUSPEND on suspend cap");

    var cleanEngine = fresh();
    for (int step = 0; step < 20; step++) {
      var okDecision = cleanEngine.assess(89, step * 30_000L, Signal.OK);
      check(okDecision.grade() == Grade.PASS && okDecision.score() == 0.0,
          "OK signals never trigger long-window cap");
    }
  }

  private static void verifyMonotonicEpochAndJournal() throws Exception {
    var engine = fresh();
    long epochMs = System.currentTimeMillis();
    check(epochMs > 1_700_000_000_000L, "valid Unix epoch ms");
    var first = engine.assessMonotonic(99, epochMs, new Signal(DAMAGE, 40, 1400, 1000, false));
    check(first.at() == epochMs, "monotonic initial epoch");
    var rolledBack =
        engine.assessMonotonic(99, epochMs - 5_000L, new Signal(DAMAGE, 40, 1500, 1000, false));
    check(rolledBack.at() == epochMs, "clock rollback clamped monotonically");
    check(rolledBack.score() >= 80.0, "rolled-back violation still accumulates");

    Path tmpDb = Files.createTempDirectory("p9-epoch-journal-").resolve("epoch.sqlite");
    try (var db = new Database(tmpDb.toString());
        var conn = db.open()) {
      createJournal(conn);
      journal(conn, first);
      journal(conn, rolledBack);
      check(verifyJournal(conn), "epoch journal hash chain valid");
    }
  }

  private static void verifyV1MigrationAndTamperDetection() throws Exception {
    Path dir = Files.createTempDirectory("p9-v1-v2-journal-");
    try {
      // 1. Legacy v1 table: verify before migration, migrate idempotently, append v2 row
      Path dbPath = dir.resolve("mixed.sqlite");
      try (var db = new Database(dbPath.toString());
          var conn = db.open()) {
        AdminSupport.update(
            conn,
            "CREATE TABLE p9_fairplay_evidence(id INTEGER PRIMARY KEY,at INTEGER NOT NULL,"
                + "owner INTEGER NOT NULL,category TEXT NOT NULL,score REAL NOT NULL,"
                + "verdict TEXT NOT NULL,detail TEXT NOT NULL,previous TEXT NOT NULL,"
                + "digest TEXT UNIQUE NOT NULL)");
        String prev = "0".repeat(64);
        String detail = AdminSupport.json(List.of(50000.0, 1000.0, true));
        String v1Digest =
            AdminSupport.sha(
                AdminSupport.json(
                    List.of(2_000_000L, 42L, "DAMAGE", 100.0, "AUTO_SUSPEND", detail, prev)));
        AdminSupport.update(
            conn,
            "INSERT INTO p9_fairplay_evidence(at,owner,category,score,verdict,detail,previous,digest)"
                + " VALUES(?,?,?,?,?,?,?,?)",
            2_000_000L,
            42L,
            "DAMAGE",
            100.0,
            "AUTO_SUSPEND",
            detail,
            prev,
            v1Digest);
        check(verifyJournal(conn), "unmigrated v1 table verifies read-only");
        createJournal(conn);
        createJournal(conn); // idempotent second call
        var decision = fresh().assess(43L, 1_500_000L, damage(50_000, 1_000));
        journal(conn, decision);
        check(verifyJournal(conn), "mixed v1+v2 chain verifies after migration");
        var v2Row =
            AdminSupport.rows(conn, "SELECT at, digest_ver FROM p9_fairplay_evidence WHERE id=2")
                .getFirst();
        check(((Number) v2Row.get("at")).longValue() == 2_000_000L, "v2 write clamps monotonic at");
        check(((Number) v2Row.get("digest_ver")).intValue() == 2, "v2 row records digest_ver=2");
      }

      // 2. Backdated timestamp row (even with valid digest) must fail verifyJournal
      Path backdatePath = dir.resolve("backdate.sqlite");
      try (var db = new Database(backdatePath.toString());
          var conn = db.open()) {
        createJournal(conn);
        journal(conn, fresh().assess(1L, 2_000_000L, damage(50_000, 1_000)));
        String prev =
            String.valueOf(
                AdminSupport.rows(conn, "SELECT digest FROM p9_fairplay_evidence WHERE id=1")
                    .getFirst()
                    .get("digest"));
        String detail = AdminSupport.json(List.of(50000.0, 1000.0, true));
        String backdatedDigest =
            AdminSupport.sha(
                AdminSupport.json(
                    List.of(
                        2, 1_000_000L, 2L, "DAMAGE", 100.0, "AUTO_SUSPEND", detail, "", "", 0L,
                        prev)));
        AdminSupport.update(
            conn,
            "INSERT INTO p9_fairplay_evidence(at,owner,category,score,verdict,detail,previous,digest,"
                + "account,ip,ban_id,digest_ver) VALUES(?,?,?,?,?,?,?,?,?,?,?,2)",
            1_000_000L,
            2L,
            "DAMAGE",
            100.0,
            "AUTO_SUSPEND",
            detail,
            prev,
            backdatedDigest,
            "",
            "",
            0L);
        check(!verifyJournal(conn), "backdated timestamp row rejected");
      }

      // 3. Dropped-trigger tampering on verdict/account/ip/ban_id/digest_ver must fail verifyJournal
      String[] tamperSqls = {
        "UPDATE p9_fairplay_evidence SET verdict='PASS' WHERE id=1",
        "UPDATE p9_fairplay_evidence SET account='tampered' WHERE id=1",
        "UPDATE p9_fairplay_evidence SET ip='1.2.3.4' WHERE id=1",
        "UPDATE p9_fairplay_evidence SET ban_id=999 WHERE id=1",
        "UPDATE p9_fairplay_evidence SET digest_ver=1 WHERE id=1"
      };
      for (int i = 0; i < tamperSqls.length; i++) {
        Path tamperPath = dir.resolve("tamper-" + i + ".sqlite");
        try (var db = new Database(tamperPath.toString());
            var conn = db.open()) {
          createJournal(conn);
          journal(conn, fresh().assess(10L + i, 3_000_000L, damage(50_000, 1_000)));
          check(verifyJournal(conn), "clean journal before tamper #" + i);
          AdminSupport.update(conn, "DROP TRIGGER p9_evidence_no_UPDATE");
          AdminSupport.update(conn, tamperSqls[i]);
          check(!verifyJournal(conn), "tampered journal rejected #" + i);
        }
      }
    } finally {
      try (var stream = Files.walk(dir)) {
        stream.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
      }
    }
  }

  private static void verifyBridgeAndNoCeilingSelfCheck() throws Exception {
    Path dir = Files.createTempDirectory("p9-bridge-check-");
    Path dbPath = dir.resolve("bridge.sqlite");
    Session session = new Session("fp-bridge-cast", null, null);
    session.characterId(202);
    session.account("cast_tester");
    session.playerSerial(1000);
    session.combatPlayerHp(1000.0);
    try (Database db = new Database(dbPath.toString())) {
      check(
          FairPlayReportBridge.checkSkillCast(db, session, 0x1234, 500L, 20L).allowedEvent(),
          "bridge first skill cast ok");
      Signal cd = FairPlayReportBridge.checkSkillCast(db, session, 0x1234, 500L, 20L);
      check(cd.kind() == COOLDOWN, "bridge rapid recast triggers COOLDOWN");
      check(
          SessionObservations.list(db).stream().anyMatch(r -> COOLDOWN.equals(r.get("category"))),
          "bridge COOLDOWN recorded in SessionObservations");
    } finally {
      FairPlayReportBridge.clear(session);
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }

    StageCombatState state = new StageCombatState();
    state.monsterHp(9001, 1000.0);
    List<Integer> emitted = new ArrayList<>();
    java.util.function.BiConsumer<Integer, byte[]> send = (op, body) -> emitted.add(op);
    check(
        state.validateClientDamageClaim(session, 9001, 1000, 500.0, false, 600.0, send),
        "validateClientDamageClaim accepts valid claim");
    check(
        !state.validateClientDamageClaim(session, 9001, 1000, 99999.0, false, 600.0, send),
        "validateClientDamageClaim rejects tampered high damage");
    check(emitted.size() == 1 && emitted.getFirst() == 59254, "corrective HP emitted on tamper");

    Path contactSrc =
        Path.of("server-source/src/main/java/org/jfzr/protocol/StageProjectileContact.java");
    if (Files.isRegularFile(contactSrc)) {
      String src = Files.readString(contactSrc);
      check(
          !src.contains("CombatConsistencyValidator.ceiling("),
          "StageProjectileContact no longer runs ceiling self-check");
      check(
          src.contains("CombatConsistencyValidator.range("),
          "StageProjectileContact keeps real range check");
    }
  }

  private static void verifyHardeningBypassAndJitterRegressions() throws Exception {
    verifyClockRollbackAndAlternatingBypass();
    verifyGravityAndStationaryClimbHardening();
    verifyRecoverySplitAndMpBatchHardening();
    verifyCooldownJitterToleranceNoFalseBan();
    verifyAdversarialBypassesAndCooldownJitter();
  }

  private static void verifyClockRollbackAndAlternatingBypass() {
    // Case 2A：前跳 +600s 后在 6s 漂移窗发送 1ms 回滚不再跳过漂移检查
    var rollbackSingle = motion(false);
    check(
        rollbackSingle.observe(100, 600_100, Vec.ZERO, 0, SPEEDS, Transition.NONE).allowedEvent(),
        "Case 2A 单包前跳基线");
    Signal rollbackDrift =
        rollbackSingle.observe(6100, 600_099, Vec.ZERO, 0, SPEEDS, Transition.NONE);
    check(rollbackDrift.kind() == CLOCK, "Case 2A 1ms 回滚跨 6s 窗触发 CLOCK");

    // Case 2A：同窗高频 1ms 回滚触发 CLOCK，正常 10ms/100ms 乱序仍放行
    var rollbackBurst = motion(false);
    check(
        rollbackBurst.observe(100, 5000, Vec.ZERO, 0, SPEEDS, Transition.NONE).allowedEvent(),
        "Case 2A 乱序基线");
    check(
        rollbackBurst.observe(150, 4990, Vec.ZERO, 0, SPEEDS, Transition.NONE).allowedEvent(),
        "Case 2A 正常 10ms 乱序放行");
    check(
        rollbackBurst.observe(200, 4900, Vec.ZERO, 0, SPEEDS, Transition.NONE).allowedEvent(),
        "Case 2A 正常 100ms 乱序放行");
    Signal burstResult = Signal.OK;
    for (int step = 0; step < 10; step++) {
      burstResult =
          rollbackBurst.observe(250 + step * 50L, 4999, Vec.ZERO, 0, SPEEDS, Transition.NONE);
      if (!burstResult.allowedEvent()) {
        break;
      }
    }
    check(burstResult.kind() == CLOCK, "Case 2A 连续 1ms 回滚触发 CLOCK");

    // Case 2B：10x/1x 交替窗口首窗即被极端倍速直判拦截
    var extremeAlt = motion(false);
    Signal first10x = extremeAlt.observe(6000, 60_000, Vec.ZERO, 0, SPEEDS, Transition.NONE);
    check(first10x.kind() == CLOCK && first10x.hard(), "Case 2B 首窗 10x 加速直判 CLOCK");

    // Case 2B：1.8x/1.0x 低幅交替（低于 2x 单窗直判且每双窗衰减 drift）被 30s 长窗拦截
    var subtleAlt = motion(false);
    long serverMs = 0L;
    long clientMs = 0L;
    Signal longWindowHit = Signal.OK;
    for (int win = 0; win < 6; win++) {
      serverMs += 6000L;
      clientMs += (win % 2 == 0) ? 10_800L : 6000L;
      longWindowHit = subtleAlt.observe(serverMs, clientMs, Vec.ZERO, 0, SPEEDS, Transition.NONE);
      if (!longWindowHit.allowedEvent()) {
        break;
      }
    }
    check(longWindowHit.kind() == CLOCK && longWindowHit.hard(), "Case 2B 1.8x/1x 交替触发 30s 长窗 CLOCK");
  }

  private static void verifyGravityAndStationaryClimbHardening() {
    // Case 2C：原地 dx=0, dz=0 连续 dy=+0.29 垂直升空不再抬升 lastGroundedY 并触发 FLIGHT
    Session climbSession = new Session("fp-case2c-climb", null, null);
    climbSession.characterId(9001);
    climbSession.account("climb_tester");
    climbSession.playerSerial(9001);
    try {
      check(
          FairPlayReportBridge.checkPosition(null, climbSession, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "Case 2C 基线位置通过");
      Signal climbSignal = Signal.OK;
      for (int i = 1; i <= 700; i++) {
        climbSignal =
            FairPlayReportBridge.checkPosition(
                null, climbSession, new float[] {0f, i * 0.29f, 0f}, 1000L + i * 20L);
        if (!climbSignal.allowedEvent()) {
          break;
        }
      }
      check(climbSignal.kind() == FLIGHT, "Case 2C 原地 dy=+0.29 垂直升空触发 FLIGHT");
    } finally {
      FairPlayReportBridge.clear(climbSession);
    }

    // Case 2C 对照：满足 planar >= dy * 2.0 的正常斜坡行走不误报
    Session slopeSession = new Session("fp-case2c-slope", null, null);
    slopeSession.characterId(9002);
    slopeSession.account("slope_tester");
    slopeSession.playerSerial(9002);
    try {
      check(
          FairPlayReportBridge.checkPosition(null, slopeSession, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "Case 2C 斜坡基线通过");
      for (int i = 1; i <= 200; i++) {
        Signal step =
            FairPlayReportBridge.checkPosition(
                null, slopeSession, new float[] {i * 1.0f, i * 0.29f, 0f}, 1000L + i * 20L);
        check(step.allowedEvent(), "Case 2C 正常斜坡行走不应误报 step=" + i);
      }
    } finally {
      FairPlayReportBridge.clear(slopeSession);
    }

    // Case 2D：世界单位重力下 y=5000 悬停首包即触发 FLIGHT
    Session hoverSession = new Session("fp-case2d-hover", null, null);
    hoverSession.characterId(9003);
    hoverSession.account("hover_tester");
    hoverSession.playerSerial(9003);
    try {
      check(
          FairPlayReportBridge.checkPosition(null, hoverSession, new float[] {0f, 0f, 0f}, 1000L)
              .allowedEvent(),
          "Case 2D 悬停基线通过");
      Signal hover =
          FairPlayReportBridge.checkPosition(null, hoverSession, new float[] {0f, 5000f, 0f}, 1050L);
      check(hover.kind() == FLIGHT, "Case 2D y=5000 悬停首包即触发 FLIGHT");
    } finally {
      FairPlayReportBridge.clear(hoverSession);
    }

    // Case 2D 低空滞空上限（<=3s）与 Case 2E（2000 u/s 平面加速触发 SPEED）对照
    var worldBounds =
        new Bounds(new Vec(-100_000, -10_000, -100_000), new Vec(100_000, 10_000, 100_000));
    var worldAuth = new Authority(600.0, 1.5, 1.2, 200.0, 600.0, 1000L, 981.0);
    var hoverValidator = new MovementConsistencyValidator(physics(false), worldBounds);
    check(
        hoverValidator.observe(0, 0, Vec.ZERO, 0, worldAuth, Transition.STAGE_ENTRY).allowedEvent(),
        "Case 2D 低空基线");
    check(
        hoverValidator.observe(100, 100, new Vec(0, 100, 0), 0, worldAuth, Transition.NONE).allowedEvent(),
        "Case 2D 合法起跳高度");
    Signal airTimeout =
        hoverValidator.observe(2800, 2800, new Vec(0, 100, 0), 0, worldAuth, Transition.NONE);
    check(airTimeout.kind() == FLIGHT, "Case 2D 世界单位重力 <=3s 滞空触发 FLIGHT");

    var speedValidator = new MovementConsistencyValidator(physics(false), worldBounds);
    check(
        speedValidator.observe(0, 0, Vec.ZERO, 0, worldAuth, Transition.STAGE_ENTRY).allowedEvent(),
        "Case 2E 平面加速基线");
    Signal speedSignal = Signal.OK;
    for (int step = 1; step <= 10; step++) {
      speedSignal =
          speedValidator.observe(
              step * 100L, step * 100L, new Vec(step * 200.0, 0, 0), 0, worldAuth, Transition.NONE);
      if (!speedSignal.allowedEvent()) {
        break;
      }
    }
    check(speedSignal.kind() == SPEED, "Case 2E 2000 u/s 平面加速持续触发 SPEED");
  }

  private static void verifyRecoverySplitAndMpBatchHardening() throws Exception {
    String prevEnforce = System.getProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
    Session session = new Session("fp-case3ab-recovery", null, null);
    session.characterId(9004);
    session.account("recovery_tester");
    session.playerSerial(9004);
    session.actorStatusValues(Map.of("MaxHp", 10_000.0, "MaxMp", 1_000.0));
    session.combatPlayerHp(1_000.0);
    session.combatPlayerMp(100.0);
    try {
      System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, "true");
      // Case 3A：0ms 双包各 5000 回血，第二包触发 HP 滑动窗信号
      Signal heal1 = FairPlayReportBridge.checkHeal(null, session, 9004L, 5000L, false);
      check(heal1.allowedEvent(), "Case 3A 第一包 50% 回血通过");
      Signal heal2 = FairPlayReportBridge.checkHeal(null, session, 9004L, 5000L, false);
      check(heal2.kind() == HP, "Case 3A 0ms 第二包 50% 回血触发 HP 滑动窗拦截");

      // Case 3B：单包 OP_CHANGE_MP_RESULTS 含 4 条 500 MP（合计 200% MaxMp），汇总后触发 RESOURCE 并阻断写回
      byte[] mpBody = new byte[8 + 4 * 8];
      putLe32(mpBody, 0, 1);
      putLe32(mpBody, 4, 4);
      for (int i = 0; i < 4; i++) {
        putLe32(mpBody, 8 + i * 8, 9004);
        putLe32(mpBody, 12 + i * 8, 500);
      }
      P12CombatReports.handle(
          null, session, new Packet(P12CombatReports.OP_CHANGE_MP_RESULTS, mpBody), null, null);
      check(
          FairPlayReportBridge.lastSignal(session).kind() == RESOURCE,
          "Case 3B 单包 4x500 MP 汇总触发 RESOURCE");
      check(session.combatPlayerMp() == 100.0, "Case 3B enforceReports=true 阻断 combatPlayerMp 越界写回");
    } finally {
      P12CombatReports.clearState(session);
      if (prevEnforce == null) {
        System.clearProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP);
      } else {
        System.setProperty(FairPlayReportBridge.ENFORCE_REPORTS_PROP, prevEnforce);
      }
    }
  }

  private static void verifyCooldownJitterToleranceNoFalseBan() throws Exception {
    // 确定性验证 5 参 cast 的抖动容差与防漂移锚定
    var cdValidator = new CombatConsistencyValidator(500L);
    check(cdValidator.cast(1, 1000L, 500L, 10L, 80L).allowedEvent(), "Case 3C 首次施法通过");
    check(cdValidator.cast(1, 1480L, 500L, 10L, 80L).allowedEvent(), "Case 3C 提前 20ms 抖动通过");
    check(cdValidator.cast(1, 1981L, 500L, 10L, 80L).allowedEvent(), "Case 3C 提前 19ms 抖动通过");
    check(
        cdValidator.cast(1, 2400L, 500L, 10L, 80L).kind() == COOLDOWN,
        "Case 3C 提前 100ms 突破 80ms 容差触发 COOLDOWN");

    // 防止持续吃满 80ms 容差实现施法加速
    check(cdValidator.cast(2, 1000L, 500L, 10L, 80L).allowedEvent(), "Case 3C 防漂移首次施法");
    check(cdValidator.cast(2, 1420L, 500L, 10L, 80L).allowedEvent(), "Case 3C 防漂移单次边界 80ms 通过");
    check(
        cdValidator.cast(2, 1840L, 500L, 10L, 80L).kind() == COOLDOWN,
        "Case 3C 连续提前 80ms 被锚定就绪时间拦截");

    // 端到端验证：开启 -Djfzr.p9.fairplayEnforce=true 下，500ms 冷却两次提前 ~20ms 到达不触发封禁
    Path dir = Files.createTempDirectory("p9-case3c-jitter-");
    Path dbPath = dir.resolve("jitter.sqlite");
    String prevFairplayEnforce = System.getProperty("jfzr.p9.fairplayEnforce");
    Session session = new Session("fp-case3c-session", null, null);
    session.characterId(9005);
    session.account("jitter_normal_player");
    session.playerSerial(9005);
    try (Database db = new Database(dbPath.toString())) {
      System.setProperty("jfzr.p9.fairplayEnforce", "true");
      check(
          FairPlayReportBridge.checkSkillCast(db, session, 0x7777, 500L, 10L).allowedEvent(),
          "Case 3C 桥接首次施法通过");
      Thread.sleep(480L);
      check(
          FairPlayReportBridge.checkSkillCast(db, session, 0x7777, 500L, 10L).allowedEvent(),
          "Case 3C 桥接第一次 ~20ms 早到通过");
      Thread.sleep(480L);
      check(
          FairPlayReportBridge.checkSkillCast(db, session, 0x7777, 500L, 10L).allowedEvent(),
          "Case 3C 桥接第二次 ~20ms 早到通过");
      check(!session.isRevoked(), "Case 3C 正常网络抖动不触发账号封禁");
      check(
          SessionObservations.list(db).stream().noneMatch(r -> COOLDOWN.equals(r.get("category"))),
          "Case 3C 正常网络抖动不产生 COOLDOWN 观测记录");

      // 对照：0ms 连续重复施法仍触发 COOLDOWN
      Signal rapid = FairPlayReportBridge.checkSkillCast(db, session, 0x7777, 500L, 10L);
      check(rapid.kind() == COOLDOWN, "Case 3C 0ms 连发对照仍触发 COOLDOWN");
    } finally {
      FairPlayReportBridge.clear(session);
      if (prevFairplayEnforce == null) {
        System.clearProperty("jfzr.p9.fairplayEnforce");
      } else {
        System.setProperty("jfzr.p9.fairplayEnforce", prevFairplayEnforce);
      }
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void putLe32(byte[] buf, int offset, int value) {
    buf[offset] = (byte) (value & 0xFF);
    buf[offset + 1] = (byte) ((value >>> 8) & 0xFF);
    buf[offset + 2] = (byte) ((value >>> 16) & 0xFF);
    buf[offset + 3] = (byte) ((value >>> 24) & 0xFF);
  }
  private static void verifyRiskAwareRegistryEviction() throws Exception {
    var engineForMethod =
        FairPlayRiskRegistry.class.getDeclaredMethod(
            "engineFor",
            Database.class,
            String.class,
            long.class,
            Policy.class,
            long.class,
            int.class,
            long.class);
    engineForMethod.setAccessible(true);

    Path dir = Files.createTempDirectory("p9-risk-evict-");
    Path dbPath = dir.resolve("risk-evict.sqlite");
    Path dbAllRiskPath = dir.resolve("risk-all-active.sqlite");
    Policy policy = Policy.standard();
    long baseMs = 1_750_000_000_000L;
    long ttlMs = 60L * 60L * 1000L;

    try (Database db = new Database(dbPath.toString());
        Database allRiskDb = new Database(dbAllRiskPath.toString())) {
      FairPlayEnforcementEngine cheater =
          (FairPlayEnforcementEngine)
              engineForMethod.invoke(null, db, "cheater_acct", 9001L, policy, baseMs, 100, ttlMs);
      cheater.assessMonotonic(9001L, baseMs, new Signal(DAMAGE, 40, 1400, 1000, false));
      var beforeFlood =
          cheater.assessMonotonic(9001L, baseMs + 100L, new Signal(DAMAGE, 40, 1500, 1000, false));
      check(
          beforeFlood.score() >= 75.0 && beforeFlood.grade() == Grade.CORRECT,
          "cheater accumulated high risk score before normal traffic flood");

      for (int i = 0; i < 100; i++) {
        FairPlayEnforcementEngine normalEngine =
            (FairPlayEnforcementEngine)
                engineForMethod.invoke(
                    null,
                    db,
                    "normal_acct_" + i,
                    10_000L + i,
                    policy,
                    baseMs + 1_000L + i,
                    100,
                    ttlMs);
        normalEngine.assessMonotonic(10_000L + i, baseMs + 1_000L + i, Signal.OK);
      }
      check(FairPlayRiskRegistry.size(db) == 100, "registry enforces maxEntries=100 cap");

      FairPlayEnforcementEngine cheaterAfterFlood =
          (FairPlayEnforcementEngine)
              engineForMethod.invoke(
                  null, db, "cheater_acct", 9001L, policy, baseMs + 2_000L, 100, ttlMs);
      check(
          cheaterAfterFlood == cheater,
          "high-risk cheater engine preserved across 100 zero-risk normal accounts");
      var escalated =
          cheaterAfterFlood.assessMonotonic(
              9001L, baseMs + 2_000L, new Signal(DAMAGE, 20, 1300, 1000, false));
      check(
          escalated.grade() == Grade.QUARANTINE && escalated.score() >= 85.0,
          "preserved cheater reaches QUARANTINE on subsequent violation");

      // All-active-risk fallback: lowest decayed score is evicted while keeping maxEntries bound
      FairPlayEnforcementEngine high =
          (FairPlayEnforcementEngine)
              engineForMethod.invoke(null, allRiskDb, "risk_high", 1L, policy, baseMs, 3, ttlMs);
      high.assessMonotonic(1L, baseMs, new Signal(DAMAGE, 80, 2000, 1000, false));
      FairPlayEnforcementEngine low =
          (FairPlayEnforcementEngine)
              engineForMethod.invoke(
                  null, allRiskDb, "risk_low", 2L, policy, baseMs + 10L, 3, ttlMs);
      low.assessMonotonic(2L, baseMs + 10L, new Signal(DAMAGE, 30, 1200, 1000, false));
      FairPlayEnforcementEngine mid =
          (FairPlayEnforcementEngine)
              engineForMethod.invoke(
                  null, allRiskDb, "risk_mid", 3L, policy, baseMs + 20L, 3, ttlMs);
      mid.assessMonotonic(3L, baseMs + 20L, new Signal(DAMAGE, 60, 1600, 1000, false));
      engineForMethod.invoke(null, allRiskDb, "risk_new", 4L, policy, baseMs + 30L, 3, ttlMs);
      check(FairPlayRiskRegistry.size(allRiskDb) == 3, "all-active bucket keeps maxEntries=3");
      FairPlayEnforcementEngine highCheck =
          (FairPlayEnforcementEngine)
              engineForMethod.invoke(
                  null, allRiskDb, "risk_high", 1L, policy, baseMs + 40L, 3, ttlMs);
      FairPlayEnforcementEngine midCheck =
          (FairPlayEnforcementEngine)
              engineForMethod.invoke(
                  null, allRiskDb, "risk_mid", 3L, policy, baseMs + 40L, 3, ttlMs);
      FairPlayEnforcementEngine lowCheck =
          (FairPlayEnforcementEngine)
              engineForMethod.invoke(
                  null, allRiskDb, "risk_low", 2L, policy, baseMs + 40L, 3, ttlMs);
      check(highCheck == high && midCheck == mid, "higher-risk engines retained on all-active overflow");
      check(lowCheck != low, "lowest-risk engine evicted on all-active overflow");
    } finally {
      Files.deleteIfExists(dbPath);
      Files.deleteIfExists(dbAllRiskPath);
      Files.deleteIfExists(dir);
    }
  }

  private static void verifyAdversarialBypassesAndCooldownJitter() throws Exception {
    verifyAlternatingClockBypass();
    verifyResourceSlidingWindowBypass();
    verifyLongWindowWeightedFloor();
    verifyCooldownJitterTolerance();
  }

  private static void verifyAlternatingClockBypass() {
    check(
        runAlternatingClockCycles(12000L, 6000L, 10) > 0,
        "INV-4 alternating 2x speedhack triggers CLOCK");
    check(
        runAlternatingClockCycles(7500L, 6000L, 10) > 0,
        "INV-4 alternating 1.25x speedhack triggers CLOCK");
  }

  private static int runAlternatingClockCycles(long fastStepMs, long normalStepMs, int cycles) {
    var validator = motion(false);
    long serverMs = 0L;
    long clientMs = 0L;
    int clockSignals = 0;
    for (int cycle = 0; cycle < cycles; cycle++) {
      serverMs += 6000L;
      clientMs += fastStepMs;
      if (validator.observe(serverMs, clientMs, Vec.ZERO, 0, SPEEDS, Transition.NONE).kind()
          == CLOCK) {
        clockSignals++;
      }
      serverMs += 6000L;
      clientMs += normalStepMs;
      if (validator.observe(serverMs, clientMs, Vec.ZERO, 0, SPEEDS, Transition.NONE).kind()
          == CLOCK) {
        clockSignals++;
      }
    }
    return clockSignals;
  }

  private static void verifyResourceSlidingWindowBypass() throws Exception {
    Session session = new Session("fp-inv5-window", null, null);
    session.characterId(303);
    session.account("inv5_tester");
    session.playerSerial(3001);
    session.actorStatusValues(Map.of("MaxHp", 1000.0, "MaxMp", 1000.0));
    session.combatPlayerHp(100.0);
    session.combatPlayerMp(100.0);
    try {
      Signal h1 = FairPlayReportBridge.checkHeal(null, session, 3001L, 490L, false);
      Signal h2 = FairPlayReportBridge.checkHeal(null, session, 3001L, 490L, false);
      Signal m1 = FairPlayReportBridge.checkMpDelta(null, session, 3001, 490);
      Signal m2 = FairPlayReportBridge.checkMpDelta(null, session, 3001, 490);
      check(h1 == Signal.OK, "INV-5 first 49% heal allowed");
      check(h2.kind() == HP, "INV-5 second 49% heal within 3s triggers HP");
      check(m1 == Signal.OK, "INV-5 first 49% mp allowed");
      check(m2.kind() == RESOURCE, "INV-5 second 49% mp within 3s triggers RESOURCE");
      Thread.sleep(3_050L);
      Signal h3 = FairPlayReportBridge.checkHeal(null, session, 3001L, 490L, false);
      Signal m3 = FairPlayReportBridge.checkMpDelta(null, session, 3001, 490);
      check(h3 == Signal.OK, "INV-5 single 49% heal allowed after 3s window expires");
      check(m3 == Signal.OK, "INV-5 single 49% mp allowed after 3s window expires");
    } finally {
      FairPlayReportBridge.clear(session);
    }
  }

  private static void verifyLongWindowWeightedFloor() {
    var slowEngine = fresh();
    var cooldownSignal = new Signal(COOLDOWN, 60, 200, 0, false);
    Decision eighth = null;
    Decision fifteenth = null;
    Grade maxGrade = Grade.PASS;
    for (int step = 0; step < 20; step++) {
      Decision d = slowEngine.assess(404L, step * 181_000L, cooldownSignal);
      if (d.grade().ordinal() > maxGrade.ordinal()) {
        maxGrade = d.grade();
      }
      if (step == 7) {
        eighth = d;
      } else if (step == 14) {
        fifteenth = d;
      }
    }
    check(
        eighth != null && eighth.grade() == Grade.QUARANTINE && eighth.score() >= 85.0,
        "INV-6 8th slow COOLDOWN reaches QUARANTINE");
    check(
        fifteenth != null && fifteenth.grade() == Grade.AUTO_SUSPEND && fifteenth.score() >= 100.0,
        "INV-6 15th slow COOLDOWN reaches AUTO_SUSPEND");
    check(
        maxGrade.ordinal() >= Grade.QUARANTINE.ordinal(),
        "INV-6 maxGrade reaches at least QUARANTINE");
  }

  private static void verifyMissingTableIdGapAndConsoleData() throws Exception {
    Path dir = Files.createTempDirectory("p9-v2-console-verify-");
    // 1. Missing-table read-only safety: verifyJournal returns true without throwing
    try (var db = new Database(dir.resolve("missing-table.sqlite").toString());
        var conn = db.open()) {
      check(verifyJournal(conn), "missing p9_fairplay_evidence table verifies read-only as true");
    }

    // 2. ID-gap tamper interception: id=1 and id=3 with valid digest must return false
    try (var db = new Database(dir.resolve("id-gap.sqlite").toString());
        var conn = db.open()) {
      createJournal(conn);
      journal(conn, fresh().assess(1L, 4_000_000L, damage(50_000, 1_000)));
      String prev =
          String.valueOf(
              AdminSupport.rows(conn, "SELECT digest FROM p9_fairplay_evidence WHERE id=1")
                  .getFirst()
                  .get("digest"));
      String detail = AdminSupport.json(List.of(50000.0, 1000.0, true));
      String gapDigest =
          AdminSupport.sha(
              AdminSupport.json(
                  List.of(
                      2, 4_001_000L, 2L, "DAMAGE", 100.0, "AUTO_SUSPEND", detail, "", "", 0L,
                      prev)));
      AdminSupport.update(
          conn,
          "INSERT INTO p9_fairplay_evidence(id,at,owner,category,score,verdict,detail,previous,"
              + "digest,account,ip,ban_id,digest_ver) VALUES(3,?,?,?,?,?,?,?,?,?,?,?,2)",
          4_001_000L,
          2L,
          "DAMAGE",
          100.0,
          "AUTO_SUSPEND",
          detail,
          prev,
          gapDigest,
          "",
          "",
          0L);
      check(!verifyJournal(conn), "non-contiguous id=1,3 evidence chain rejected");
    }

    // 3. 06d63620a upgrade fail-fast startup + ConsoleData event() & fairPlayView() projection
    Path upgradePath = dir.resolve("v2-upgrade.sqlite");
    String prevFailFast = System.getProperty("jfzr.p9.integrityFailFast");
    try (var db = new Database(upgradePath.toString())) {
      db.applySchema();
      try (var conn = db.open()) {
        createJournal(conn);
        var decision = fresh().assess(55L, 5_000_000L, damage(50_000, 1_000));
        journal(conn, decision, "v2_upgrade_acct", "10.20.30.40", 77L);
        check(verifyJournal(conn), "06d63620a v2 columnar row verifies");
      }
      var sessions = new org.jfzr.session.SessionManager();
      var sql = new org.jfzr.admin.SqliteWriteBatchEngine(db, 10, 2);
      System.setProperty("jfzr.p9.integrityFailFast", "true");
      org.jfzr.admin.LiveGmOperator gm = new org.jfzr.admin.LiveGmOperator(db, sessions, sql);
      try {
        var lastEvMethod =
            org.jfzr.admin.LiveGmOperator.class.getDeclaredMethod("lastEvidenceChainOk");
        var lastAuditMethod =
            org.jfzr.admin.LiveGmOperator.class.getDeclaredMethod("lastAuditChainOk");
        lastEvMethod.setAccessible(true);
        lastAuditMethod.setAccessible(true);
        check(
            Boolean.TRUE.equals(lastEvMethod.invoke(gm)),
            "LiveGmOperator fail-fast startup reports lastEvidenceChainOk=true");
        check(
            Boolean.TRUE.equals(lastAuditMethod.invoke(gm)),
            "LiveGmOperator fail-fast startup reports lastAuditChainOk=true");

        Class<?> consoleClass = Class.forName("org.jfzr.admin.ConsoleData");
        Class<?> roleClass = Class.forName("org.jfzr.admin.AdminAuth$Role");
        @SuppressWarnings({"unchecked", "rawtypes"})
        Object gmRole = Enum.valueOf((Class<Enum>) roleClass, "GM_OPERATOR");
        @SuppressWarnings({"unchecked", "rawtypes"})
        Object superRole = Enum.valueOf((Class<Enum>) roleClass, "SUPER_ADMIN");
        @SuppressWarnings({"unchecked", "rawtypes"})
        Object viewerRole = Enum.valueOf((Class<Enum>) roleClass, "VIEWER");
        var ctor =
            consoleClass.getDeclaredConstructor(
                Database.class,
                org.jfzr.session.SessionManager.class,
                org.jfzr.admin.SqliteWriteBatchEngine.class,
                org.jfzr.admin.SqliteWriteBatchEngine.class,
                org.jfzr.admin.LiveGmOperator.class);
        ctor.setAccessible(true);
        var eventMethod = consoleClass.getDeclaredMethod("event", roleClass);
        eventMethod.setAccessible(true);
        var viewMethod = consoleClass.getDeclaredMethod("view", String.class, Map.class, roleClass);
        viewMethod.setAccessible(true);

        // Verify with gm != null and with gm == null (read-only 30s TTL cache path)
        for (Object console :
            List.of(
                ctor.newInstance(db, sessions, sql, null, gm),
                ctor.newInstance(db, sessions, sql, null, null))) {
          @SuppressWarnings("unchecked")
          Map<String, Object> gmEvt = (Map<String, Object>) eventMethod.invoke(console, gmRole);
          @SuppressWarnings("unchecked")
          Map<String, Object> saEvt = (Map<String, Object>) eventMethod.invoke(console, superRole);
          @SuppressWarnings("unchecked")
          Map<String, Object> viewerEvt =
              (Map<String, Object>) eventMethod.invoke(console, viewerRole);
          check(
              Boolean.TRUE.equals(gmEvt.get("evidenceChainOk"))
                  && Boolean.TRUE.equals(gmEvt.get("auditChainOk")),
              "ConsoleData.event(GM_OPERATOR) reports both chains ok");
          check(
              Boolean.TRUE.equals(saEvt.get("evidenceChainOk"))
                  && Boolean.TRUE.equals(saEvt.get("auditChainOk")),
              "ConsoleData.event(SUPER_ADMIN) reports both chains ok");
          check(
              !viewerEvt.containsKey("evidenceChainOk") && !viewerEvt.containsKey("auditChainOk"),
              "ConsoleData.event(VIEWER) omits chain status fields");
        }

        // Verify fairPlayView() DB fallback returns account, ip, ban_id
        Object consoleWithGm = ctor.newInstance(db, sessions, sql, null, gm);
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> fpRows =
            (List<Map<String, Object>>)
                viewMethod.invoke(consoleWithGm, "fairplay", Map.of(), superRole);
        check(fpRows.size() == 1, "fairPlayView DB fallback returns persisted row");
        Map<String, Object> fpRow = fpRows.getFirst();
        check("v2_upgrade_acct".equals(fpRow.get("account")), "fairPlayView includes account");
        check("10.20.30.40".equals(fpRow.get("ip")), "fairPlayView includes ip");
        check(((Number) fpRow.get("ban_id")).longValue() == 77L, "fairPlayView includes ban_id");
      } finally {
        gm.close();
        sql.close();
      }
    } finally {
      if (prevFailFast == null) {
        System.clearProperty("jfzr.p9.integrityFailFast");
      } else {
        System.setProperty("jfzr.p9.integrityFailFast", prevFailFast);
      }
    }
  }

  private static void verifyCooldownJitterTolerance() {
    var jitterValidator = new CombatConsistencyValidator(500);
    check(jitterValidator.cast(7, 10_000L, 1000L, 10L).allowedEvent(), "FP-2 first cast ok");
    check(
        jitterValidator.cast(7, 10_950L, 1000L, 10L).allowedEvent(),
        "FP-2 50ms early jitter cast allowed");
    Signal stacked = jitterValidator.cast(7, 11_900L, 1000L, 10L);
    check(
        stacked.kind() == COOLDOWN,
        "FP-2 stacked early cast (100ms early vs anchor) triggers COOLDOWN");
    check(
        jitterValidator.cast(7, 12_000L, 1000L, 10L).allowedEvent(),
        "FP-2 cast at anchored ready time succeeds");
  }

}
