// 【模块职责】实现本地终局的点数、探索及家园等已支持业务。
// 【上游入口与下游输出】Bootstrap 初始化，Phase9GameplayRouter 或离线入口提供角色、规则与时钟。
// 【线程模型与不变量】数据库访问沿读写通道；购买或领取不从报文采信价格、时间或奖励。
// 【安全修改指南（供人类与轻量 AI 阅读）】添加子功能需先明确库存、金额及领取事务，保持未证路径不写。

package org.jfzr.feature;

import java.sql.*;
import java.util.*;
import org.jfzr.admin.SqliteWriteBatchEngine;
import org.jfzr.data.Database;
import org.jfzr.data.dao.RewardInventory;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.protocol.OpcodeHash;

/**
 * Offline economy. Never trusts an account id, item price, NPC drop, current time or zone from an
 * uplink.
 */
public final class Phase9Endgame {
  public record Offer(long id, String item, long price, int remaining) {}

  final Database db;
  final long who;
  private final String root;
  private final java.time.Clock clock;

  private final SqliteWriteBatchEngine lane;

  public Phase9Endgame(Database db, long who, String root, java.time.Clock clock) {
    this(db, who, root, clock, null);
  }

  public Phase9Endgame(
      Database db, long who, String root, java.time.Clock clock, SqliteWriteBatchEngine lane) {
    this.lane = lane;
    if (who <= 0 || !db.solo().enabled()) {
      throw new IllegalArgumentException("A solo character is required");
    }

    this.db = db;
    this.who = who;
    this.root = root;
    this.clock = clock;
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
      return lane.write(
          true,
          connection -> {
            require(one(connection, "SELECT count(*) FROM game_character WHERE id=?", who) == 1);
            return op.apply(connection);
          });
    }

    try (Connection currentConnection = db.open();
        var tx = new WriteTxn(currentConnection)) {
      require(one(currentConnection, "SELECT count(*) FROM game_character WHERE id=?", who) == 1);
      T result = op.apply(currentConnection);
      tx.commit();
      return result;
    }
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
                  + " INTEGER)",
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

      Phase9Expansion.install(statement);
      tx.commit();
    }
  }

  void gold(Connection connection, long delta) throws Exception {
    require(
        exec(
                connection,
                "UPDATE game_character SET gold=gold+? WHERE id=? AND gold+? BETWEEN 0 AND"
                    + " 2147483647",
                delta,
                who,
                delta)
            == 1);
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

  private CollectionPassiveService.Entry entry(String id) {
    var matches =
        CollectionPassiveService.catalog(root).values().stream()
            .filter(inputEntry -> inputEntry.id().equals(id))
            .toList();
    require(matches.size() == 1);
    return matches.getFirst();
  }

  public void bookmark(String id, boolean on) throws Exception {
    entry(id);
    write(
        connection -> {
          long account = one(connection, "SELECT account_id FROM game_character WHERE id=?", who);
          return exec(
              connection,
              on
                  ? "INSERT OR IGNORE INTO p9_book VALUES(?,?)"
                  : "DELETE FROM p9_book WHERE account=? AND k=?",
              account,
              id);
        });
  }

  /** The existing P4 status pipeline reads this same table. Do not award on a bookmark alone. */
  public boolean collect(String id) throws Exception {
    var currentEntry = entry(id);
    require(!currentEntry.targetItems().isEmpty());
    return write(
        connection -> {
          long account = one(connection, "SELECT account_id FROM game_character WHERE id=?", who);
          for (String item : currentEntry.targetItems()) {
            require(
                one(
                        connection,
                        "SELECT count(*) FROM character_inventory WHERE character_id=? AND"
                            + " item_id=? AND stack_count>0",
                        who,
                        item)
                    > 0);
          }
          return exec(
                  connection,
                  "INSERT OR IGNORE INTO p4_account_collection(account_id,category,collection_id)"
                      + " VALUES(?,?,?)",
                  account,
                  currentEntry.category().name(),
                  id)
              > 0;
        });
  }

  Phase9ForceCatalog forces() {
    return Phase9ForceCatalog.from(root);
  }

  public void unlock(int hash) throws Exception {
    var entry = forces().resolve(hash);
    write(
        connection -> {
          int step = entry.stage();
          require(one(connection, "SELECT level FROM game_character WHERE id=?", who) >= step * 5);
          if (step > 1) {
            require(
                one(
                        connection,
                        "SELECT count(*) FROM p9_force WHERE owner=? AND k=?",
                        who,
                        OpcodeHash.hash("Force0" + (step - 1)))
                    == 1);
          }

          int inserted =
              exec(
                  connection,
                  "INSERT OR IGNORE INTO p9_force(owner,k) VALUES(?,?)",
                  who,
                  entry.key());
          if (inserted == 1 && entry.cost() > 0) {
            gold(connection, -entry.cost());
          }

          return inserted;
        });
  }

  public void activate(int hash, int cube) throws Exception {
    require(cube >= 0 && cube < 5);
    int key = forces().resolve(hash).key();
    write(
        connection -> {
          exec(connection, "UPDATE p9_force SET cube=-1 WHERE owner=? AND cube=?", who, cube);
          require(
              exec(connection, "UPDATE p9_force SET cube=? WHERE owner=? AND k=?", cube, who, key)
                  == 1);
          return true;
        });
  }

  public void change(int hash, int opt) throws Exception {
    change(hash, opt, new Phase9ResponseData());
  }

  void change(int hash, int opt, Phase9ResponseData out) throws Exception {
    var catalog = forces();
    var entry = catalog.resolve(hash);
    var option = catalog.resolve(entry, opt);
    write(
        connection -> {
          require(
              exec(
                      connection,
                      "UPDATE p9_force SET opt=? WHERE owner=? AND k=? AND cube>=0",
                      OpcodeHash.hash(option.id()),
                      who,
                      entry.key())
                  == 1);
          catalog.roll(connection, who, entry, option, out);
          return true;
        });
  }

  public void save(int hash) throws Exception {
    int key = forces().resolve(hash).key();
    write(
        connection -> {
          require(
              exec(
                      connection,
                      "UPDATE p9_force SET saved=opt WHERE owner=? AND k=? AND cube>=0 AND opt<>0",
                      who,
                      key)
                  == 1);
          exec(
              connection,
              "UPDATE p9_force_stats SET applied=pending WHERE owner=? AND k=?",
              who,
              key);
          return true;
        });
  }

  public int enhance(int type) throws Exception {
    require(type >= 0 && type < 4);
    return write(
        connection -> {
          require(
              one(connection, "SELECT count(*) FROM p9_force WHERE owner=? AND cube>=0", who) > 0);
          exec(connection, "INSERT OR IGNORE INTO p9_tolerance VALUES(?,?,0)", who, type);
          int lvl =
              (int)
                  one(connection, "SELECT lvl FROM p9_tolerance WHERE owner=? AND k=?", who, type);
          require(lvl < 15);
          consume(connection, "P9_Essence", 1 + lvl / 5);
          exec(connection, "UPDATE p9_tolerance SET lvl=lvl+1 WHERE owner=? AND k=?", who, type);
          return lvl + 1;
        });
  }

  long now() {
    return clock.instant().getEpochSecond();
  }

  public void prepare(ServerPhysicsWorld world, int actor, long nanos) throws Exception {
    require(world != null && world.canFish(actor, nanos));
    write(
        connection ->
            exec(
                connection,
                "INSERT INTO p9_fishing VALUES(?,?,?) ON CONFLICT(owner) DO UPDATE SET"
                    + " at=excluded.at,actor=excluded.actor",
                who,
                now(),
                actor));
  }

  public void cancel() throws Exception {
    write(connection -> exec(connection, "DELETE FROM p9_fishing WHERE owner=?", who));
  }

  public int catchFish(ServerPhysicsWorld world, int actor, long nanos) throws Exception {
    require(world != null && world.canFish(actor, nanos));
    return write(
        connection -> {
          long at =
              one(connection, "SELECT at FROM p9_fishing WHERE owner=? AND actor=?", who, actor);
          require(now() - at >= 3 && now() - at <= 20);
          require(exec(connection, "DELETE FROM p9_fishing WHERE owner=? AND at=?", who, at) == 1);
          credit(connection, "P9_Essence", 1);
          int amount = 5 + (int) Math.floorMod(at + who, 7L);
          gold(connection, amount);
          return amount;
        });
  }

  public void sow(String id) throws Exception {
    require(Phase9Plants.ids(root).contains(id));
    write(
        connection -> {
          require(
              exec(
                      connection,
                      "INSERT OR IGNORE INTO p9_garden VALUES(?,0,?,?)",
                      who,
                      id,
                      now() + 300)
                  == 1);
          gold(connection, -20);
          return true;
        });
  }

  public void harvest(int slot) throws Exception {
    write(
        connection -> {
          require(
              exec(
                      connection,
                      "DELETE FROM p9_garden WHERE owner=? AND slot=? AND ready<=?",
                      who,
                      slot,
                      now())
                  == 1);
          credit(connection, "P9_Essence", 2);
          exec(
              connection,
              "INSERT INTO p9_traits VALUES(?,'harvests',1) ON CONFLICT(owner,k) DO UPDATE SET"
                  + " v=v+1",
              who);
          gold(connection, 35);
          return true;
        });
  }

  public void uproot(int slot) throws Exception {
    write(
        connection -> {
          require(
              exec(connection, "DELETE FROM p9_garden WHERE owner=? AND slot=?", who, slot) == 1);
          return true;
        });
  }

  long expeditionSeconds(int tier) {
    var original = StockPetExpeditions.selected(root);
    if (original == null) {
      return Math.multiplyExact(600L, tier);
    }
    return original.area(tier).seconds();
  }

  public void explore(int tier, int slot) throws Exception {
    require(tier >= 1 && tier <= 5 && slot >= 0 && slot < 3);
    long duration = expeditionSeconds(tier);
    write(
        connection -> {
          require(one(connection, "SELECT level FROM game_character WHERE id=?", who) >= tier * 5);
          long acct = one(connection, "SELECT account_id FROM game_character WHERE id=?", who);
          require(
              one(
                      connection,
                      "SELECT count(*) FROM p4_account_collection WHERE account_id=? AND"
                          + " category='PET'",
                      acct)
                  > slot);
          require(
              exec(
                      connection,
                      "INSERT OR IGNORE INTO p9_explore VALUES(?,?,?,?)",
                      who,
                      slot,
                      tier,
                      Math.addExact(now(), duration))
                  == 1);
          return true;
        });
  }

  public int returnPet(int slot) throws Exception {
    return write(
        connection -> {
          int tier =
              (int)
                  one(
                      connection,
                      "SELECT tier FROM p9_explore WHERE owner=? AND slot=? AND ready<=?",
                      who,
                      slot,
                      now());
          require(
              exec(connection, "DELETE FROM p9_explore WHERE owner=? AND slot=?", who, slot) == 1);
          credit(connection, "P9_Essence", tier);
          gold(connection, 25L * tier);
          return tier;
        });
  }

  /** A deterministic 30-minute bot auction. Only validated existing ItemInfo rows can be listed. */
  private static void readWrittenMarketOffer(Connection connection, long oid, List<Offer> items)
      throws SQLException {
    try (var findP =
        connection.prepareStatement("SELECT item,price,stock FROM p9_market WHERE oid=?")) {
      findP.setLong(1, oid);
      try (var row = findP.executeQuery()) {
        if (row.next()) {
          items.add(new Offer(oid, row.getString(1), row.getLong(2), row.getInt(3)));
        }
      }
    }
  }

  public List<Offer> market() throws Exception {
    return write(
        connection -> {
          long epoch = now() / 1800;
          List<Offer> items = new ArrayList<>();
          try (var old =
              connection.prepareStatement(
                  "SELECT oid,item,price,stock FROM p9_market WHERE epoch=? ORDER BY oid")) {
            old.setLong(1, epoch);
            try (var rows = old.executeQuery()) {
              while (rows.next()) {
                items.add(
                    new Offer(rows.getLong(1), rows.getString(2), rows.getLong(3), rows.getInt(4)));
              }
            }
          }
          // Rotation is atomic. A committed nonempty page is authoritative until the next epoch.
          if (!items.isEmpty()) {
            return List.copyOf(items);
          }

          try (var findItemInfo =
                  connection.prepareStatement(
                      "WITH products AS (SELECT DISTINCT Id, CASE WHEN Id GLOB 'Avatar_*' THEN 1"
                          + " WHEN Id GLOB 'Material_*' THEN 2 ELSE 3 END AS kind FROM ItemInfo"
                          + " WHERE Id='Event_Bind_EnhanceStone' OR Id GLOB 'Material_*' OR Id GLOB"
                          + " 'Avatar_*'), ranked AS (SELECT Id,kind,row_number() OVER(PARTITION BY"
                          + " kind ORDER BY Id) AS rn FROM products) SELECT Id FROM ranked WHERE"
                          + " rn<=30 ORDER BY kind,Id");
              var rs = findItemInfo.executeQuery()) {
            while (rs.next()) {
              String id = rs.getString(1);
              int index = items.size();
              long oid = epoch * 100 + index + 1;
              boolean avatar = id.startsWith("Avatar_");
              int price =
                  (avatar ? 500 : 50)
                      * (85 + Math.floorMod(31 * id.hashCode() + epoch * 13, 31))
                      / 100;
              exec(
                  connection,
                  "INSERT OR IGNORE INTO p9_market VALUES(?,?,?,?,?)",
                  oid,
                  epoch,
                  id,
                  price,
                  avatar ? 1 : 12);
              readWrittenMarketOffer(connection, oid, items);
            }
          }
          exec(connection, "DELETE FROM p9_market WHERE epoch<?", epoch - 2);
          return List.copyOf(items);
        });
  }

  public void buy(long id, int n, UUID nonce) throws Exception {
    require(n >= 1 && n <= 12 && nonce != null);
    write(
        connection -> {
          long epoch = now() / 1800;
          try (var findP =
              connection.prepareStatement(
                  "SELECT item,price FROM p9_market WHERE oid=? AND epoch=? AND stock>=?")) {
            findP.setLong(1, id);
            findP.setLong(2, epoch);
            findP.setInt(3, n);
            try (var row = findP.executeQuery()) {
              require(row.next());
              long price = Math.multiplyExact(row.getLong(2), n);
              String item = row.getString(1);
              require(
                  exec(
                          connection,
                          "INSERT OR IGNORE INTO p9_orders VALUES(?,?,?,?)",
                          who,
                          nonce.toString(),
                          id,
                          n)
                      == 1);
              require(
                  exec(
                          connection,
                          "UPDATE p9_market SET stock=stock-? WHERE oid=? AND stock>=?",
                          n,
                          id,
                          n)
                      == 1);
              gold(connection, -price);
              credit(connection, item, n);
            }
          }
          return true;
        });
  }

  /** Transfer from offline escrow only through the normal full-bag/ownership-aware grant. */
  public void redeem(String item, int n) throws Exception {
    require(!item.startsWith("P9_") && n >= 1 && n <= 12);
    write(
        connection -> {
          consume(connection, item, n);
          return RewardInventory.give(connection, who, item, n);
        });
  }
}
