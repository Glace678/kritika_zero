// 【模块职责】实现本地终局的点数、探索及家园等已支持业务。
// 【上游入口与下游输出】Bootstrap 初始化，Phase9GameplayRouter 或离线入口提供角色、规则与时钟。
// 【线程模型与不变量】数据库访问沿读写通道；购买或领取不从报文采信价格、时间或奖励。
// 【安全修改指南（供人类与轻量 AI 阅读）】添加子功能需先明确库存、金额及领取事务，保持未证路径不写。

package org.jfzr.feature;

import java.sql.*;
import java.util.*;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.physics.ServerPhysicsWorld;

/**
 * Offline economy. Never trusts an account id, item price, NPC drop, current time or zone from an
 * uplink.
 */
public final class Phase9Endgame {
  public record Offer(long id, String item, long price, int remaining) {}

  public record FishCatch(String itemId, int quantity, int gold) {}

  public record GardenSlot(int slot, String kind, long readyEpochSeconds) {}

  final Database db;

  final long who;

  final String root;

  private final java.time.Clock clock;

  private final SqliteWriteBatchEngine lane;
  final PlantViewSession plantView;
  private volatile FishCatch lastFishCatch;

  public Phase9Endgame(Database db, long who, String root, java.time.Clock clock) {
    this(db, who, root, clock, null);
  }

  public Phase9Endgame(
      Database db, long who, String root, java.time.Clock clock, SqliteWriteBatchEngine lane) {
    this(db, who, root, clock, lane, new PlantViewSession(who));
  }

  Phase9Endgame(
      Database db,
      long who,
      String root,
      java.time.Clock clock,
      SqliteWriteBatchEngine lane,
      PlantViewSession plantView) {
    this.plantView = plantView;
    this.lane = lane;
    if (who <= 0 || !db.solo().enabled()) {
      throw new IllegalArgumentException("A solo character is required");
    }

    this.db = db;
    this.who = who;
    this.root = root;
    this.clock = clock == null ? java.time.Clock.systemUTC() : clock;
  }

  public static java.time.Clock defaultClock() {
    return java.time.Clock.systemUTC();
  }

  public java.time.Clock clock() {
    return clock;
  }

  public FishCatch lastFishCatch() {
    return lastFishCatch;
  }

  void setLastFishCatch(FishCatch fishCatch) {
    this.lastFishCatch = fishCatch;
  }

  interface Tx<T> {
    T apply(Connection connection) throws Exception;
  }

  <T> T read(Tx<T> op) throws Exception {
    if (lane != null) {
      return lane.read(op::apply);
    }

    try (var connection = db.open()) {
      return op.apply(connection);
    }
  }

  <T> T write(Tx<T> op) throws Exception {
    // Critical gameplay mutations never wait for the timer and never acknowledge before commit.
    if (lane != null) {
      List<Runnable> postCommit = new ArrayList<>(4);
      T result =
          lane.write(
              true,
              connection ->
                  org.jfzr.economy.EconomyTransaction.captureAuditWork(
                      db,
                      () -> {
                        require(
                            one(connection, "SELECT count(*) FROM game_character WHERE id=?", who)
                                == 1);
                        return op.apply(connection);
                      },
                      postCommit::add));
      for (Runnable task : postCommit) {
        task.run();
      }
      return result;
    }

    return org.jfzr.economy.EconomyTransaction.runWithAuditScope(
        db,
        () -> {
          try (Connection currentConnection = db.open();
              var tx = new WriteTxn(currentConnection)) {
            require(
                one(currentConnection, "SELECT count(*) FROM game_character WHERE id=?", who) == 1);
            T result = op.apply(currentConnection);
            tx.commit();
            return result;
          }
        });
  }

  static void require(boolean b) {
    if (!b) {
      throw new IllegalArgumentException("Invalid or out-of-order endgame action");
    }
  }

  static int exec(Connection connection, String sql, Object... args) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }

      return statement.executeUpdate();
    }
  }

  static long one(Connection connection, String sql, Object... args) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }

      try (var rows = statement.executeQuery()) {
        if (!rows.next()) {
          throw new IllegalArgumentException("No matching record");
        }

        return rows.getLong(1);
      }
    }
  }

  public static void install(Database db) throws Exception {
    try (var connection = db.open();
        var tx = new WriteTxn(connection);
        var statement = connection.createStatement()) {
      for (String sql :
          List.of(
              "CREATE TABLE IF NOT EXISTS p9_book(account INTEGER,k TEXT,PRIMARY KEY(account,k))",
              "CREATE TABLE IF NOT EXISTS p9_force(owner INTEGER,k INTEGER,opt INTEGER DEFAULT 0,"
                  + "saved INTEGER DEFAULT 0,cube INTEGER DEFAULT -1,PRIMARY KEY(owner,k))",
              "CREATE UNIQUE INDEX IF NOT EXISTS p9_cube ON p9_force(owner,cube) WHERE cube>=0",
              "CREATE TABLE IF NOT EXISTS p9_tolerance(owner INTEGER,k INTEGER,lvl INTEGER,PRIMARY"
                  + " KEY(owner,k))",
              "CREATE TABLE IF NOT EXISTS p9_fishing(owner INTEGER PRIMARY KEY,at INTEGER,actor"
                  + " INTEGER,bait_item_id TEXT NOT NULL DEFAULT '')",
              "CREATE TABLE IF NOT EXISTS p9_garden(owner INTEGER,slot INTEGER,kind TEXT,ready"
                  + " INTEGER,PRIMARY KEY(owner,slot))",
              "CREATE TABLE IF NOT EXISTS p9_explore(owner INTEGER,slot INTEGER,tier INTEGER,ready"
                  + " INTEGER,PRIMARY KEY(owner,slot))",
              "CREATE TABLE IF NOT EXISTS p9_goods(owner INTEGER,item TEXT,n INTEGER CHECK(n>=0),"
                  + "PRIMARY KEY(owner,item))",
              "CREATE TABLE IF NOT EXISTS p9_market(oid INTEGER PRIMARY KEY,epoch INTEGER,item"
                  + " TEXT,price INTEGER CHECK(price>0),stock INTEGER CHECK(stock>=0))",
              "CREATE TABLE IF NOT EXISTS p9_orders(owner INTEGER,nonce TEXT,oid INTEGER,n INTEGER,"
                  + "PRIMARY KEY(owner,nonce))")) {
        statement.execute(sql);
      }

      Phase9HomesteadActivities.ensureFishingBaitColumn(connection);
      Phase9Expansion.install(statement);
      Phase9Offline.ensureOfflineSchema(connection);
      Phase9Expansion.installRevisionTriggers(connection);
      tx.commit();
    }
  }

  void gold(Connection connection, long delta) throws Exception {
    long before = one(connection, "SELECT gold FROM game_character WHERE id=?", who);
    require(
        exec(
                connection,
                "UPDATE game_character SET gold=gold+? WHERE id=? AND gold+? BETWEEN 0 AND"
                    + " 2147483647",
                delta,
                who,
                delta)
            == 1);
    if (delta != 0L) {
      org.jfzr.economy.EconomyTransaction.recordCurrencyChange(
          who,
          org.jfzr.fairplay.EconomyAndProtocolValidator.Source.MARKET,
          before,
          delta,
          before + delta);
    }
  }

  void credit(Connection connection, String name, int count) throws Exception {
    require(count > 0);
    exec(
        connection,
        "INSERT INTO p9_goods VALUES(?,?,?) ON CONFLICT(owner,item) DO UPDATE SET n=n+excluded.n",
        who,
        name,
        count);
  }

  void consume(Connection connection, String name, int count) throws Exception {
    require(
        count > 0
            && exec(
                    connection,
                    "UPDATE p9_goods SET n=n-? WHERE owner=? AND item=? AND n>=?",
                    count,
                    who,
                    name,
                    count)
                == 1);
  }

  public long count(String name) throws Exception {
    try (var connection = db.open()) {
      return one(
          connection,
          "SELECT coalesce(sum(n),0) FROM p9_goods WHERE owner=? AND item=?",
          who,
          name);
    }
  }

  List<CollectionPassiveService.Entry> crestGroups(String crest) {
    return CollectionPassiveService.catalog(root).values().stream()
        .filter(entry -> entry.category() == CollectionPassiveService.Category.CREST)
        .filter(entry -> entry.registrations().contains(crest))
        .toList();
  }

  public void bookmark(String id, boolean on) throws Exception {
    Phase9CollectionActivities.bookmark(this, id, on);
  }

  public boolean collect(String id) throws Exception {
    return Phase9CollectionActivities.collect(this, id);
  }

  public boolean collect(String id, int tab, int slot) throws Exception {
    return Phase9CollectionActivities.collect(this, id, tab, slot);
  }

  Phase9ForceCatalog forces() {
    return Phase9ForceCatalog.from(root);
  }

  public void unlock(int hash) throws Exception {
    Phase9ForceActivities.unlock(this, hash);
  }

  public void activate(int hash, int cube) throws Exception {
    Phase9ForceActivities.activate(this, hash, cube);
  }

  public void change(int hash, int opt) throws Exception {
    Phase9ForceActivities.change(this, hash, opt);
  }

  void change(int hash, int opt, Phase9ResponseData out) throws Exception {
    Phase9ForceActivities.change(this, hash, opt, out);
  }

  public void save(int hash) throws Exception {
    Phase9ForceActivities.save(this, hash);
  }

  public int enhance(int type) throws Exception {
    return Phase9ForceActivities.enhance(this, type);
  }

  Phase9ForceActivities.EnhanceOutcome enhanceDetail(int type) throws Exception {
    return Phase9ForceActivities.enhanceDetail(this, type);
  }

  long clockMillis() {
    return clock.millis();
  }

  long now() {
    return clock.instant().getEpochSecond();
  }

  /** @deprecated Use {@link #prepareWithAutoBait}, {@link #prepareWithBait}, or {@link #prepareWithBaitItem}. */
  @Deprecated
  public void prepare(ServerPhysicsWorld world, int actor, long nanos) throws Exception {
    Phase9HomesteadActivities.prepareWithAutoBait(this, world, actor, nanos);
  }

  public String prepareWithAutoBait(ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    return Phase9HomesteadActivities.prepareWithAutoBait(this, world, actor, nanos);
  }

  public String prepareWithBait(ServerPhysicsWorld world, int actor, long nanos, int baitSlot)
      throws Exception {
    return Phase9HomesteadActivities.prepareWithBait(this, world, actor, nanos, baitSlot);
  }

  public void prepareWithBaitItem(
      ServerPhysicsWorld world, int actor, long nanos, String baitItemId) throws Exception {
    Phase9HomesteadActivities.prepareWithBaitItem(this, world, actor, nanos, baitItemId);
  }

  public void cancel() throws Exception {
    Phase9HomesteadActivities.cancel(this);
  }

  public int catchFish(ServerPhysicsWorld world, int actor, long nanos) throws Exception {
    return Phase9HomesteadActivities.catchFish(this, world, actor, nanos);
  }

  public FishCatch catchFishDetail(
      ServerPhysicsWorld world, int actor, long nanos) throws Exception {
    return Phase9HomesteadActivities.catchFishDetail(this, world, actor, nanos);
  }

  public void sow(String id) throws Exception {
    Phase9HomesteadActivities.sow(this, id, 0);
  }

  public void sow(String id, int slot) throws Exception {
    Phase9HomesteadActivities.sow(this, id, slot);
  }

  public List<GardenSlot> activeGardenSlots() throws Exception {
    return Phase9HomesteadActivities.activeSlots(this);
  }

  public void harvest(int slot) throws Exception {
    harvestReturningFirst(slot);
  }

  boolean harvestReturningFirst(int slot) throws Exception {
    boolean isFirst = Phase9HomesteadActivities.harvestReturningFirst(this, slot);
    plantView.dismiss(slot);
    return isFirst;
  }

  public void uproot(int slot) throws Exception {
    Phase9HomesteadActivities.uproot(this, slot);
    plantView.dismiss(slot);
  }

  long expeditionSeconds(int tier) {
    var original = StockPetExpeditions.selected(root);
    if (original == null) {
      return Math.multiplyExact(600L, tier);
    }
    return original.area(tier).seconds();
  }

  public void explore(int tier, int slot) throws Exception {
    Phase9HomesteadActivities.explore(this, tier, slot);
  }

  public int returnPet(int slot) throws Exception {
    return Phase9HomesteadActivities.returnPet(this, slot);
  }

  public List<Offer> market() throws Exception {
    return Phase9MarketActivities.market(this);
  }

  public void buy(long id, int n, UUID nonce) throws Exception {
    Phase9MarketActivities.buy(this, id, n, nonce);
  }

  public void redeem(String item, int n) throws Exception {
    Phase9MarketActivities.redeem(this, item, n);
  }
}
