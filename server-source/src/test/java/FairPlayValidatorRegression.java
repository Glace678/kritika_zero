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
import org.jfzr.physics.*;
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
    record(connection, combatConsistencyValidator.cast(1, 600, 600, 10), COOLDOWN, Grade.CORRECT);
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
    int[] values = normal(damageFormulaEngine, actor, npc, atk, cap);
    verifyBridgeAndNoCeilingSelfCheck();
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
}
