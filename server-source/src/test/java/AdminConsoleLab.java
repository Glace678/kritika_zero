package org.jfzr.admin;

import static org.jfzr.admin.AdminSupport.*;
import java.nio.file.*;
import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.session.SessionManager;

/**
 * Test-only administrative rehearsal. There is no caller-specified path, external service,
 * production account, or arbitrary SQL. The live jar doesn't contain this class.
 */
public final class AdminConsoleLab implements AutoCloseable, AdminControlPlane.Rehearsal {
  private static final String PLAYERS =
      "SELECT g.id,g.name,g.level,g.gold,a.cash_point,v.vip_step,"
          + "f.fatigue,f.mute_until FROM game_character g JOIN account a ON a.id=g.account_id "
          + "JOIN character_vip v ON v.character_id=g.id JOIN p9_fixture f ON f.id=g.id ORDER BY g.id";
  private static final String MAIL =
      "SELECT id,owner,milestone,title,message,sent_at,gold,item,quantity,"
          + "is_read,claimed,deleted FROM track2_mail ORDER BY id";
  private static final String LOG =
      "SELECT revision,at,actor,event,previous,digest FROM p9_admin_audit_log";
  private final Path dir;
  private final Database db;
  private final AdminControlPlane api;

  private record Snapshot(
      List<Map<String, Object>> players, List<Map<String, Object>> mail, String digest) {}

  private final LinkedHashMap<String, Snapshot> points = new LinkedHashMap<>();

  public AdminConsoleLab(Map<String, char[]> secrets) throws Exception {
    dir = Files.createTempDirectory("p9-offline-rehearsal-");
    var file = Files.createFile(dir.resolve("isolated.db"));
    db = new Database(file.toString());
    try {
      db.applySchema();
      org.jfzr.data.EquipmentMigration.apply(db);
      try (var connection = db.open()) {
        seed(connection);
      }
      try (var guard = new org.jfzr.data.SaveGuardianService(file, 2)) {
        guard.snapshot();
      }
      var score =
          new org.jfzr.fairplay.FairPlayEnforcementEngine(
              org.jfzr.fairplay.FairPlayEnforcementEngine.Policy.standard());
      var warm = org.jfzr.fairplay.CombatConsistencyValidator.damage(124, 100);
      org.jfzr.fairplay.SessionObservations.add(db, score.assess(1, 220, warm));
      var event = org.jfzr.fairplay.CombatConsistencyValidator.damage(141, 100);
      org.jfzr.fairplay.SessionObservations.add(db, score.assess(1, 1000, event));
      api = new AdminControlPlane(db, new SessionManager(), 0, secrets, this);
    } catch (Exception ex) {
      db.close();
      throw ex;
    }
  }

  public int port() {
    return api.port();
  }

  private static void seed(Connection connection) throws Exception {
    check(scalar(connection, "SELECT count(*) FROM account") == 0, "not_empty");
    update(
        connection,
        "CREATE TABLE p9_fixture(id INTEGER PRIMARY KEY,fatigue INTEGER,mute_until INTEGER)");
    update(
        connection,
        "CREATE TABLE p9_admin_audit_log(revision INTEGER PRIMARY KEY,at,actor,event,previous,digest)");
    for (String op : List.of("UPDATE", "DELETE")) {
      update(
          connection,
          "CREATE TRIGGER protect_"
              + op
              + " BEFORE "
              + op
              + " ON p9_admin_audit_log "
              + "BEGIN SELECT RAISE(ABORT,'append-only'); END");
    }
    for (int i = 1; i <= 2; i++) {
      update(
          connection, "INSERT INTO account(id,login,cash_point) VALUES(?,?,0)", i, "isolated-" + i);
      update(
          connection,
          "INSERT INTO game_character(id,account_id,slot_index,name,level,class_id,gold) "
              + "VALUES(?,?,0,?,15,3,1080)",
          i,
          i,
          i == 1 ? "Jade" : "Cobalt");
      update(connection, "INSERT INTO character_vip(character_id) VALUES(?)", i);
      update(connection, "INSERT INTO p9_fixture VALUES(?,150,0)", i);
    }
  }

  private static void ensure(Connection connection) throws Exception {
    check(scalar(connection, "SELECT count(*) FROM p9_fixture") == 2, "wrong_fixture");
    check(
        scalar(
                connection,
                "SELECT count(*) FROM account WHERE login IN ('isolated-1','isolated-2')")
            == 2,
        "fixture");
  }

  private static String hash(long rev, long at, String who, String event, String prev)
      throws Exception {
    return sha(json(List.of(rev, at, who, event, prev)));
  }

  private static long revision(Connection connection) throws Exception {
    return scalar(connection, "SELECT coalesce(max(revision),0) FROM p9_admin_audit_log");
  }

  private static String chain(Connection connection) throws Exception {
    String prev = "0".repeat(64);
    long n = 0;
    for (var row : rows(connection, LOG + " ORDER BY revision")) {
      long stamp = ((Number) row.get("at")).longValue();
      check(
          ((Number) row.get("revision")).longValue() == ++n && row.get("previous").equals(prev),
          "log_gap");
      prev = hash(n, stamp, (String) row.get("actor"), (String) row.get("event"), prev);
      check(row.get("digest").equals(prev), "log_digest");
    }
    return prev;
  }

  private static void log(Connection connection, long rev, String actor, String event)
      throws Exception {
    String prev = chain(connection);
    long at = now();
    update(
        connection,
        "INSERT INTO p9_admin_audit_log VALUES(?,?,?,?,?,?)",
        rev,
        at,
        actor,
        event,
        prev,
        hash(rev, at, actor, event, prev));
  }

  private static Snapshot image(Connection connection) throws Exception {
    var entries = rows(connection, PLAYERS);
    var currentEntries = rows(connection, MAIL);
    return new Snapshot(entries, currentEntries, sha(json(List.of(entries, currentEntries))));
  }

  private static void set(
      Connection connection, long id, long level, long gold, long cash, long vip, long fatigue)
      throws Exception {
    check(
        update(connection, "UPDATE game_character SET level=?,gold=? WHERE id=?", level, gold, id)
            == 1,
        "owner");
    update(
        connection,
        "UPDATE account SET cash_point=? WHERE id=(SELECT account_id FROM game_character WHERE id=?)",
        cash,
        id);
    update(connection, "UPDATE character_vip SET vip_step=? WHERE character_id=?", vip, id);
    update(connection, "UPDATE p9_fixture SET fatigue=? WHERE id=?", fatigue, id);
  }

  private static void restore(Connection connection, Snapshot point) throws Exception {
    check(
        point != null && point.digest.equals(sha(json(List.of(point.players, point.mail)))),
        "snapshot");
    for (var row : point.players) {
      long id = (int) row.get("id");
      set(
          connection,
          id,
          (int) row.get("level"),
          (int) row.get("gold"),
          (int) row.get("cash_point"),
          (int) row.get("vip_step"),
          (int) row.get("fatigue"));
      update(
          connection, "UPDATE p9_fixture SET mute_until=? WHERE id=?", row.get("mute_until"), id);
    }
    update(connection, "DELETE FROM track2_mail WHERE owner IN (1,2)");
    for (var row : point.mail) {
      update(
          connection,
          "INSERT INTO track2_mail(id,owner,milestone,title,message,sent_at,gold,item,quantity,"
              + "is_read,claimed,deleted) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
          row.values().toArray());
    }
    check(image(connection).digest.equals(point.digest), "restore_digest");
  }

  private static long integer(Map<String, String> lookup, String integerKey, int min, int max) {
    check(lookup.containsKey(integerKey), "missing");
    return number(lookup, integerKey, min, max);
  }

  private static long owner(Map<String, String> lookup) {
    return integer(lookup, "owner", 1, 2);
  }

  private static void change(Connection connection, String op, Map<String, String> lookup, long rev)
      throws Exception {
    switch (op) {
      case "edit" ->
          set(
              connection,
              owner(lookup),
              integer(lookup, "level", 1, 75),
              integer(lookup, "gold", 0, 1_000_000_000),
              integer(lookup, "points", 0, 1_000_000),
              integer(lookup, "vip", 1, 10),
              integer(lookup, "fatigue", 0, 999));
      case "mute" -> {
        long s = integer(lookup, "seconds", 0, 3600);
        update(
            connection,
            "UPDATE p9_fixture SET mute_until=? WHERE id=?",
            s == 0 ? 0 : now() + s,
            owner(lookup));
      }
      case "mail" -> {
        String item = text(lookup, "item", 48);
        check(Set.of("Potion", "Event_Bind_EnhanceStone").contains(item), "catalog");
        update(
            connection,
            "INSERT INTO track2_mail(owner,milestone,title,message,sent_at,gold,item,quantity) "
                + "VALUES(?,?,'演练奖励','仅限隔离测试角色',?,0,?,?)",
            owner(lookup),
            -rev,
            now(),
            item,
            integer(lookup, "qty", 1, 99));
      }
      case "recall" ->
          check(
              update(
                      connection,
                      "UPDATE track2_mail SET deleted=1 WHERE owner=? AND id=? "
                          + "AND claimed=0 AND deleted=0 AND milestone<0",
                      owner(lookup),
                      integer(lookup, "mail", 1, 1000000))
                  == 1,
              "unavailable");
      default -> throw new IllegalArgumentException("unknown");
    }
  }

  private Map<String, Object> view(Connection connection) throws Exception {
    var state = image(connection);
    return Map.of(
        "revision",
        revision(connection),
        "players",
        state.players,
        "mail",
        state.mail,
        "digest",
        state.digest,
        "points",
        List.copyOf(points.keySet()),
        "chain",
        chain(connection),
        "audit",
        rows(connection, LOG + " ORDER BY revision DESC LIMIT 50"));
  }

  @Override
  public synchronized Object run(
      SqliteWriteBatchEngine engine, AdminAuth.Login user, Map<String, String> args, boolean post)
      throws Exception {
    if (user.role() != AdminAuth.Role.SUPER_ADMIN) {
      throw new AdminAuth.Denied(403);
    }

    if (!post) {
      return engine.read(this::view);
    }

    String op = text(args, "action", 12);
    Snapshot created =
        engine.write(
            true,
            connection -> {
              ensure(connection);
              long rev = integer(args, "revision", 0, 10000);
              check(revision(connection) == rev && rev < 10000, "stale");
              var before = image(connection);
              if (op.equals("restore")) {
                restore(connection, points.get(text(args, "point", 64)));
              } else if (!op.equals("save")) {
                change(connection, op, args, rev + 1);
              }

              log(
                  connection,
                  rev + 1,
                  user.user(),
                  op + " " + before.digest + " -> " + image(connection).digest);
              return op.equals("save") ? before : null;
            });
    if (created != null) {
      points.put(created.digest, created);
      if (points.size() > 16) {
        points.remove(points.keySet().iterator().next());
      }
    }
    return engine.read(this::view);
  }

  public void close() throws Exception {
    try {
      api.close();
    } finally {
      db.close();
    }
    for (String suffix : List.of("-wal", "-shm", "")) {
      Files.deleteIfExists(dir.resolve("isolated.db" + suffix));
    }

    var guard = dir.resolve("isolated.db.guard");
    if (Files.isDirectory(guard, LinkOption.NOFOLLOW_LINKS)) {
      try (var paths = Files.list(guard)) {
        for (var currentPath : paths.toList()) {
          var name = currentPath.getFileName().toString();
          if (name.equals("single.lock")
              || name.matches("[0-9a-f]{64}[.]blk")
              || name.matches("[0-9]{16}-[a-f0-9]{64}[.]idx")) {
            Files.deleteIfExists(currentPath);
          }
        }
      }
      Files.deleteIfExists(guard);
    }
    Files.deleteIfExists(dir);
  }
}
