// 【模块职责】用原始领域及增益数值验证现有 PvE 公式；不模拟客户端施放、地面几何或真实房间入退。
// 【上游入口与下游输出】读取关闭的静态 SDB，以独立的内存 SQLite 承接确定性攻击后的测试 HP。
// 【线程模型与不变量】单线程且每次新建库；增量和到期来自原表，永远不读取或写入真实玩家存档。
// 【安全修改指南（供人类与轻量 AI 阅读）】测试主动写入已验证的增量，不代表掌握了输入、授权或治疗节拍。
package org.jfzr.combat;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jfzr.balance.SingleplayerBalanceProfile;
import org.jfzr.protocol.ItemHash;

public final class PetFloorDamageRegression {
  private static final long START_HP = 10000;
  private static final DamageFormulaEngine.Actor ACTOR =
      new DamageFormulaEngine.Actor(20, true, "NORMAL", Map.of("AttackPower", 1000d));
  private static final DamageFormulaEngine.Actor NPC =
      new DamageFormulaEngine.Actor(20, false, "NORMAL", Map.of("AttackPower", 1000d));

  private record Effect(String name, Map<String, Double> changes, long lifetimeNanos) {}

  private record Hit(long outgoing, long incoming) {}

  private PetFloorDamageRegression() {}

  public static void main(String[] args) throws Exception {
    require(args.length == 2, "Usage: PetFloorDamageRegression <closed static SDB dir> <resource root>");
    Path staticSdb = Path.of(args[0]).toAbsolutePath().normalize();
    for (var table : List.of("BuffFloorInfo", "BuffList", "StatusDeltaInfo")) {
      checkClosed(staticSdb.resolve(table + ".db"));
    }
    var tables = FormulaTables.load(Path.of(args[1]));
    var baby = load(staticSdb, "BabyAngel", Map.of("DamagePlusRate", .05, "DamageMinusRate", .10));
    var guardian = load(staticSdb, "GuardianAngel", Map.of("DamagePlusRate", .10, "DamageMinusRate", .20));
    verifyProfile(new DamageFormulaEngine(tables), baby, guardian);
    var zenith = new DamageFormulaEngine(tables, SingleplayerBalanceProfile.DEFAULT_PHASE4, true);
    require(zenith.usesZenith(), "test must enter Zenith PvE path");
    verifyProfile(zenith, baby, guardian);
    System.out.println("PASS frame=ordinary_pve_formula fixture=sqlite_memory runtime_pet_activation=not_tested");
  }

  private static void verifyProfile(DamageFormulaEngine engine, Effect baby, Effect guardian) throws Exception {
    System.out.println("zenith_pve=" + engine.usesZenith());
    runCase(engine, baby, new Hit(1050, 900));
    runCase(engine, guardian, new Hit(1100, 800));
  }

  private static void checkClosed(Path file) throws Exception {
    require(Files.isRegularFile(file) && file.equals(file.toRealPath()), "expected a direct static SDB file");
    require(Files.size(file) <= 32L * 1024 * 1024, "static SDB exceeds size bound");
    for (var suffix : List.of("-journal", "-shm", "-wal")) {
      require(!Files.exists(Path.of(file + suffix), LinkOption.NOFOLLOW_LINKS), "expected a closed static SDB");
    }
  }

  private static Effect load(Path root, String kind, Map<String, Double> expected) throws Exception {
    String id = "Pet_Skill_" + kind + "_01_Buff";
    verifyTransitions(root, id);
    var buff = NativeBuff.decode(BlessingSdb.read(root, "BuffList", id), ItemHash.of(id));
    require(buff.id().equals(id) && buff.lifecycle().stacks() == 1, "buff key and stack count");
    require(buff.levels().size() == 1, "one native level");
    var level = buff.levels().getFirst();
    require(level.level() == 1 && level.success() == 1 && level.duration() == 10, "rank, chance and buff TTL");
    var key = buff.rules().deltaId();
    require(key.equals(id), "native buff points to expected modifier");
    var delta = NativeDelta.decode(BlessingSdb.read(root, "StatusDeltaInfo", key), ItemHash.of(key));
    require(delta.id().equals(id) && delta.type().equals("ADD") && delta.scope().equals("UNKNOWN"),
        "native additive modifier metadata");
    require(delta.tags().isEmpty() && delta.values().equals(expected), "exact native modifier values");
    return new Effect(kind, delta.values(), Math.round((double) level.duration() * 1_000_000_000L));
  }

  private static void verifyTransitions(Path root, String id) throws Exception {
    var uri = root.resolve("BuffFloorInfo.db").toUri().toASCIIString();
    var sql = "SELECT SerializedBinary FROM BuffFloorInfo WHERE Hash=?"
        + " AND typeof(SerializedBinary)='blob' AND length(SerializedBinary) BETWEEN 1 AND 65536 LIMIT 2";
    try (var db = DriverManager.getConnection("jdbc:sqlite:" + uri + "?mode=ro&immutable=1");
        var query = db.prepareStatement(sql)) {
      int key = ItemHash.of(id);
      query.setInt(1, key);
      try (var rows = query.executeQuery()) {
        require(rows.next(), "expected native floor row");
        var floor = NativeFloor.decode(java.nio.ByteBuffer.wrap(rows.getBytes(1)), key);
        require(!rows.next() && floor.id().equals(id), "unique native floor key");
        var scope = new NativeFloor.Scope("ALL", "PLAYER", "", "", false);
        var grant = new NativeFloor.Grant(id, 1);
        var expected = new NativeFloor.Target(scope, List.of(grant), List.of(), List.of(), List.of(grant));
        require(floor.targets().equals(List.of(expected)), "exact player filter and enter/exit transitions");
      }
    }
  }

  private static void runCase(DamageFormulaEngine engine, Effect effect, Hit expected) throws Exception {
    var active = new CombatModifiers();
    var clean = new Hit(1000, 1000);
    long start = 1;
    long expiry = start + effect.lifetimeNanos();
    var results = new LinkedHashMap<String, Hit>();
    results.put("outside", roll(engine, ACTOR.stats()));
    active.put(effect.name(), effect.changes(), expiry);
    results.put("grant", roll(engine, active.apply(ACTOR.stats(), start)));
    active.put(effect.name(), effect.changes(), expiry);
    results.put("repeat", roll(engine, active.apply(ACTOR.stats(), start)));
    results.put("before_expiry", roll(engine, active.apply(ACTOR.stats(), expiry - 1)));
    results.put("expiry", roll(engine, active.apply(ACTOR.stats(), expiry)));
    active.put(effect.name(), effect.changes(), expiry);
    active.clear();
    results.put("clear", roll(engine, active.apply(ACTOR.stats(), start)));
    require(results.values().stream().toList().equals(List.of(clean, expected, expected, expected, clean, clean)),
        "same-source replace, expiration boundary or effect reset differs");
    try (var db = DriverManager.getConnection("jdbc:sqlite::memory:")) {
      hpFixture(db, effect, results);
    }
  }

  private static Hit roll(DamageFormulaEngine engine, Map<String, Double> stats) {
    var actor = new DamageFormulaEngine.Actor(ACTOR.level(), true, ACTOR.rank(), stats);
    var attack = DamageFormulaEngine.Attack.ORDINARY;
    var outgoing = engine.roll(actor, NPC, attack, 1, 1);
    var incoming = engine.roll(NPC, actor, attack, 1, 1);
    require(!outgoing.critical() && !incoming.critical(), "fixture must exercise non-critical hits");
    return new Hit(outgoing.amount(), incoming.amount());
  }

  private static void hpFixture(Connection db, Effect effect, Map<String, Hit> results) throws Exception {
    try (var sql = db.createStatement()) {
      sql.execute("CREATE TABLE fixture_hp (id INTEGER PRIMARY KEY, hp INTEGER NOT NULL CHECK (hp >= 0))");
      sql.execute("INSERT INTO fixture_hp (id, hp) VALUES (1, " + START_HP + "), (2, " + START_HP + ")");
    }
    db.setAutoCommit(false);
    for (var row : results.entrySet()) {
      var hit = row.getValue();
      long npcHp = subtract(db, 1, hit.outgoing());
      long actorHp = subtract(db, 2, hit.incoming());
      require(npcHp == START_HP - hit.outgoing() && actorHp == START_HP - hit.incoming(), "fixture HP mismatch");
      System.out.printf("%s phase=%s outgoing=%d incoming=%d npc_hp=%d actor_hp=%d%n",
          effect.name(), row.getKey(), hit.outgoing(), hit.incoming(), npcHp, actorHp);
      db.rollback();
    }
  }

  private static long subtract(Connection db, int actor, long damage) throws Exception {
    try (var update = db.prepareStatement("UPDATE fixture_hp SET hp=hp-? WHERE id=? RETURNING hp")) {
      update.setLong(1, damage);
      update.setInt(2, actor);
      try (var rows = update.executeQuery()) {
        require(rows.next(), "missing fixture actor");
        long hp = rows.getLong(1);
        require(!rows.next(), "multiple fixture actors");
        return hp;
      }
    }
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new AssertionError(message);
    }
  }
}
