// 【模块职责】分派本地终局业务，按生活、城镇、卡片、魂石与外观定位所有者。
// 【上下游】现有玩法路由传已解析请求；常规事务从 game.write 进入。
// 【不变量】保持角色、材料、时间与资格校验，原有 SQL 与协议不调整。
// 【修改指南】变更行为只改一个域文件，不在路由里复制它的表或奖励。
package org.jfzr.feature;

import static org.jfzr.feature.Phase9Endgame.*;

import java.sql.*;
import java.util.*;
import org.jfzr.economy.TradeModels;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.protocol.*;

/** Opt-in, local policy only. Every destructive operation is conditional on server-owned state. */
final class Phase9Expansion {
  final Phase9Endgame game;

  final long owner;

  final long now;

  final Phase9ResponseData data = new Phase9ResponseData();

  Phase9Expansion(Phase9Endgame game) {
    this.game = game;
    owner = game.who;
    now = game.now();
  }

  static void install(Statement statement) throws SQLException {
    for (String sql :
        List.of(
            "p9_force_stats(owner INTEGER,k INTEGER,name TEXT,applied INTEGER NOT NULL,pending"
                + " INTEGER NOT NULL,PRIMARY KEY(owner,k,name))",
            "p9_cube_roll(owner INTEGER,slot INTEGER,name TEXT,value REAL NOT NULL,PRIMARY"
                + " KEY(owner,slot))",
            "p9_cubes(owner INTEGER,slot INTEGER,locked INTEGER,grade INTEGER,PRIMARY"
                + " KEY(owner,slot))",
            "p9_pet_repeat(owner INTEGER,slot INTEGER,PRIMARY KEY(owner,slot))",
            "p9_traits(owner INTEGER,k TEXT,v INTEGER NOT NULL CHECK(v>=0),PRIMARY KEY(owner,k))",
            "p9_souls(oid INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER,kind TEXT,identified"
                + " INTEGER DEFAULT 0,equipped INTEGER DEFAULT 0,lvl INTEGER DEFAULT 0)",
            "p9_trades(oid INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER,item TEXT,qty INTEGER"
                + " CHECK(qty>=0),price INTEGER CHECK(price>0),expires INTEGER)",
            "p9_tickets(id INTEGER PRIMARY KEY,owner INTEGER,created INTEGER,title TEXT,content"
                + " TEXT,category INTEGER)",
            "p9_pet_storage(oid INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER,kind TEXT,n"
                + " INTEGER)",
            "p9_selection(owner INTEGER PRIMARY KEY,kind INTEGER,id TEXT,active INTEGER,expires"
                + " INTEGER)",
            "p9_card_deck_summary(account_id INTEGER NOT NULL,stat_key TEXT NOT NULL,stat_value"
                + " REAL NOT NULL,is_static_stat INTEGER NOT NULL DEFAULT 0 CHECK(is_static_stat IN"
                + " (0,1)),PRIMARY KEY(account_id,stat_key))",
            "p9_wire_statistics(owner INTEGER,op INTEGER,accepted INTEGER,denied INTEGER,last_at"
                + " INTEGER,PRIMARY KEY(owner,op))",
            "p9_collection_milestone_claim(account_id INTEGER NOT NULL,category TEXT NOT NULL,"
                + "milestone_key TEXT NOT NULL,threshold_percent INTEGER NOT NULL"
                + " CHECK(threshold_percent BETWEEN 1 AND 100),reward_item TEXT NOT NULL,"
                + "reward_count INTEGER NOT NULL CHECK(reward_count>0),claimed_at INTEGER NOT NULL"
                + " DEFAULT 0,PRIMARY KEY(account_id,category,milestone_key))")) {
      statement.execute("CREATE TABLE IF NOT EXISTS " + sql);
    }

    ensurePetStorageAutoIncrement(statement);
    statement.execute(Phase9Plants.HARVEST_TABLE_DDL);
    statement.execute(Phase9Plants.COLLECTION_REWARD_TABLE_DDL);
    statement.execute("CREATE INDEX IF NOT EXISTS p9_soul_owner ON p9_souls(owner)");
    statement.execute("CREATE INDEX IF NOT EXISTS p9_product_owner ON p9_trades(owner,expires)");
  }

  private static void ensurePetStorageAutoIncrement(Statement statement) throws SQLException {
    Connection connection = statement.getConnection();
    String ddl = queryTableDdl(connection, "p9_pet_storage");
    if (ddl == null || ddl.toUpperCase(Locale.ROOT).contains("AUTOINCREMENT")) {
      return;
    }
    long maxStorageOid = one(connection, "SELECT coalesce(max(oid),0) FROM p9_pet_storage");
    long maxMailOid = queryMaxPetStorageMailOid(connection);
    long targetSeq = Math.max(maxStorageOid, maxMailOid);
    statement.execute("DROP TABLE IF EXISTS p9_pet_storage_mig");
    statement.execute(
        "CREATE TABLE p9_pet_storage_mig(oid INTEGER PRIMARY KEY AUTOINCREMENT,owner INTEGER,kind"
            + " TEXT,n INTEGER)");
    statement.execute(
        "INSERT INTO p9_pet_storage_mig(oid,owner,kind,n) SELECT oid,owner,kind,n FROM"
            + " p9_pet_storage ORDER BY oid ASC");
    statement.execute("DROP TABLE p9_pet_storage");
    statement.execute("ALTER TABLE p9_pet_storage_mig RENAME TO p9_pet_storage");
    if (targetSeq > 0L
        && exec(
                connection,
                "UPDATE sqlite_sequence SET seq=MAX(seq,?) WHERE name='p9_pet_storage'",
                targetSeq)
            == 0) {
      exec(
          connection,
          "INSERT INTO sqlite_sequence(name,seq) VALUES('p9_pet_storage',?)",
          targetSeq);
    }
  }

  private static String queryTableDdl(Connection connection, String table) throws SQLException {
    try (var ps =
        connection.prepareStatement(
            "SELECT sql FROM sqlite_master WHERE type='table' AND name=?")) {
      ps.setString(1, table);
      try (var rs = ps.executeQuery()) {
        return rs.next() ? rs.getString(1) : null;
      }
    }
  }

  private static long queryMaxPetStorageMailOid(Connection connection) throws SQLException {
    if (!TradeModels.tableExists(connection, "p4_mail_delivery")) {
      return 0L;
    }
    long maxOid = 0L;
    try (var ps =
            connection.prepareStatement(
                "SELECT source_key FROM p4_mail_delivery WHERE source_key LIKE 'pet_storage:%'");
        var rs = ps.executeQuery()) {
      while (rs.next()) {
        long oid = parsePetStorageMailOid(rs.getString(1));
        if (oid > maxOid) {
          maxOid = oid;
        }
      }
    }
    return maxOid;
  }

  private static long parsePetStorageMailOid(String sourceKey) {
    if (sourceKey == null) {
      return 0L;
    }
    String[] parts = sourceKey.split(":");
    if (parts.length < 3 || !"pet_storage".equals(parts[0])) {
      return 0L;
    }
    String oidText = parts[2];
    if (oidText.isEmpty() || oidText.length() > 18) {
      return 0L;
    }
    for (int i = 0; i < oidText.length(); i++) {
      char c = oidText.charAt(i);
      if (c < '0' || c > '9') {
        return 0L;
      }
    }
    return Long.parseLong(oidText);
  }

  static void installRevisionTriggers(Connection connection) throws SQLException {
    if (!TradeModels.tableExists(connection, "p3_status_revision")) {
      return;
    }
    try (Statement statement = connection.createStatement()) {
      for (String table :
          List.of(
              "p9_force",
              "p9_force_stats",
              "p9_cubes",
              "p9_cube_roll",
              "p9_tolerance",
              "p9_souls")) {
        installOwnerRevisionTrigger(statement, table);
      }
      if (TradeModels.tableExists(connection, "p9_card_deck_summary")) {
        installAccountRevisionTrigger(statement, "p9_card_deck_summary");
      }
    }
  }

  private static void installOwnerRevisionTrigger(Statement statement, String table)
      throws SQLException {
    for (String op : List.of("INSERT", "UPDATE", "DELETE")) {
      String ref = op.equals("DELETE") ? "OLD" : "NEW";
      statement.execute(
          "CREATE TRIGGER IF NOT EXISTS p9_rev_"
              + table
              + "_"
              + op
              + " AFTER "
              + op
              + " ON "
              + table
              + " BEGIN INSERT INTO p3_status_revision SELECT "
              + ref
              + ".owner,1 WHERE EXISTS(SELECT 1 FROM game_character WHERE id="
              + ref
              + ".owner) ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END");
    }
  }

  private static void installAccountRevisionTrigger(Statement statement, String table)
      throws SQLException {
    for (String op : List.of("INSERT", "UPDATE", "DELETE")) {
      String ref = op.equals("DELETE") ? "OLD" : "NEW";
      statement.execute(
          "CREATE TRIGGER IF NOT EXISTS p9_rev_"
              + table
              + "_"
              + op
              + " AFTER "
              + op
              + " ON "
              + table
              + " BEGIN INSERT INTO p3_status_revision SELECT ch.id,1 FROM game_character ch"
              + " WHERE ch.account_id="
              + ref
              + ".account_id ON CONFLICT(character_id) DO UPDATE SET revision=revision+1; END");
    }
  }

  static void observe(Phase9Endgame phase9Endgame, int opcode, boolean success) throws Exception {
    phase9Endgame.write(
        connection ->
            exec(
                connection,
                "INSERT INTO p9_wire_statistics VALUES(?,?,?,?,?) ON CONFLICT(owner,op) DO UPDATE"
                    + " SET "
                    + "accepted=accepted+excluded.accepted,denied=denied+excluded.denied,last_at=excluded.last_at",
                phase9Endgame.who,
                opcode,
                success ? 1 : 0,
                success ? 0 : 1,
                phase9Endgame.now()));
  }

  static String text(Connection connection, String sql, Object... args) throws SQLException {
    try (var statement = connection.prepareStatement(sql)) {
      for (int i = 0; i < args.length; i++) {
        statement.setObject(i + 1, args[i]);
      }

      try (var currentRows = statement.executeQuery()) {
        require(currentRows.next());
        String currentText = currentRows.getString(1);
        require(currentText != null);
        return currentText;
      }
    }
  }

  void add(Connection connection, String addKey, int delta) throws SQLException {
    if (delta < 0) {
      require(
          exec(
                  connection,
                  "UPDATE p9_traits SET v=v+? WHERE owner=? AND k=? AND v>=?",
                  delta,
                  owner,
                  addKey,
                  -delta)
              == 1);
    } else {
      exec(
          connection,
          "INSERT INTO p9_traits VALUES(?,?,?) ON CONFLICT(owner,k) DO UPDATE SET v=v+excluded.v",
          owner,
          addKey,
          delta);
    }
  }

  private record TakenSlot(long id, String item) {}

  private static TakenSlot matchingSlot(ResultSet rows, int tab) throws SQLException {
    TakenSlot result = null;
    while (rows.next()) {
      if (tab >= 0 && rows.getInt(3) != tab) {
        continue;
      }
      require(result == null || result.item() == null);
      result = new TakenSlot(rows.getLong(1), rows.getString(2));
    }
    require(result != null && result.item() != null);
    return result;
  }

  String take(Connection connection, int slot, int tab, int n, String pattern) throws Exception {
    require(slot >= 0 && slot < 4096 && n >= 1 && n <= 9999);
    boolean hasExpireTime = TradeModels.columnExists(connection, "character_inventory", "expire_time");
    boolean useNow = hasExpireTime && now > 0L;
    String expireClause = "";
    if (hasExpireTime) {
      String nowExpr = useNow ? "julianday(?,'unixepoch')" : "julianday('now')";
      expireClause =
          " AND (trim(coalesce(expire_time,''))='' OR julianday(expire_time)>" + nowExpr + ")";
    }
    String sql =
        "SELECT id,item_id,tab FROM character_inventory WHERE character_id=? AND slot_index=?"
            + " AND equipped=0 AND stack_count>=? AND item_id GLOB ?"
            + expireClause;
    TakenSlot chosen;
    try (var statement = connection.prepareStatement(sql)) {
      statement.setLong(1, owner);
      statement.setInt(2, slot);
      statement.setInt(3, n);
      statement.setString(4, pattern);
      if (useNow) {
        statement.setLong(5, now);
      }
      try (var currentRows = statement.executeQuery()) {
        chosen = matchingSlot(currentRows, tab);
      }
    }
    long id = chosen.id();
    String item = chosen.item();
    if (exec(
            connection,
            "DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?",
            id,
            owner,
            n)
        == 0) {
      require(
          exec(
                  connection,
                  "UPDATE character_inventory SET stack_count=stack_count-? WHERE id=?"
                      + " AND character_id=? AND stack_count>?",
                  n,
                  id,
                  owner,
                  n)
              == 1);
    }

    return item;
  }

  int materials(Connection connection, List<Phase9Wire.Trace> list, String pattern)
      throws Exception {
    require(!list.isEmpty());
    int total = 0;
    for (var trace : list) {
      total = Math.addExact(total, trace.count());
      require(total <= 100);
      take(connection, trace.slot(), trace.tab(), trace.count(), pattern);
    }
    return total;
  }

  private int fishBait(Phase9Wire.Request request, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    return Phase9HomesteadActivities.startFishingWithBait(
        game, world, actor, nanos, request.list(0), request.i(1));
  }

  int execute(Phase9Wire.Request request, ServerPhysicsWorld world, int actor, long nanos)
      throws Exception {
    require(request != null && request.shape() != null);
    int op = request.shape().opcode();
    switch (op) {
      case 0x3C1B:
        return fishBait(request, world, actor, nanos);
      case 0xD652:
        var catalog = game.forces();
        validateActiveCubeRequest(request, catalog);
        return game.write(inputConnection -> activate(inputConnection, request, catalog));
      case 0x1192:
        // CLEAN_ROOM_XML：ChangeForce(0x1192) 仅包含 ForceIdHash 与 OptionIdHash，非法/零值直接拒绝。
        require(request.fields().size() == 2);
        int forceHash = request.i(0);
        int optionHash = request.i(1);
        require(forceHash != 0 && optionHash != 0);
        game.change(forceHash, optionHash, data);
        // CUSTOM：洗练后写入暂存槽（pending），尚未调用 SaveForce(0xE6AA) 前未确认生效。
        data.forceSaved = false;
        return optionHash;
      case 0x0C24:
        PlantPresentation.dismiss(game, request.i(0));
        return request.i(0);
      case 0xCCEF:
        return game.write(
            localConnection -> Phase9WirePetGarden.explore(this, localConnection, request));
      case 0x3356:
        if (request.oid(0) > 0) {
          Phase9MarketActivities.buyOnline(game, request.oid(0), request.i(1));
          return request.i(1);
        }
        break;
      case 0x4498, 0x5D37, 0xB1CA, 0x3894:
        data.market = new AuctionMarket(game).lookup(request);
        return data.market.rows().size();
      case 0x38E8:
        return claimNpcSummonReward(request);
    }
    if ("Market".equals(request.shape().system())) {
      return executeMarketTrade(request);
    }
    return game.write(
        connection2 ->
            switch (request.shape().system()) {
              case "Collection" -> collection(connection2, request);
              case "Plant" -> Phase9WirePetGarden.garden(this, connection2, request);
              case "Petition" -> Phase9WireTown.petition(this, connection2, request);
              default -> throw new IllegalArgumentException("unsupported endgame operation");
            });
  }

  private int executeMarketTrade(Phase9Wire.Request request) throws Exception {
    try {
      int result = game.write(connection2 -> Phase9WireTown.trade(this, connection2, request));
      if (request.shape().opcode() == 0x3356) {
        P12MarketAudit.clearArbitrageCache(game.db);
      }
      return result;
    } catch (P12MarketAudit.SameAccountTradeException blocked) {
      P12MarketAudit.recordAuditEvent(
          game.db, "SAME_ACCOUNT_BLOCK", blocked.channel(), blocked.refId(),
          blocked.sellerId(), blocked.buyerId(), "", 0L, 0L, 0.0, true,
          "same-account auction buyout blocked");
      throw blocked;
    } catch (P12MarketAudit.AbnormalPriceBlockedException blocked) {
      P12MarketAudit.recordAuditEvent(
          game.db, "ABNORMAL_PRICE", blocked.channel(), blocked.refId(),
          blocked.sellerId(), blocked.buyerId(), blocked.itemId(),
          blocked.unitPrice(), blocked.referencePrice(), blocked.deviationRatio(), true,
          "hard-blocked by price deviation threshold");
      throw blocked;
    }
  }

  private static void validateActiveCubeRequest(
      Phase9Wire.Request request, Phase9ForceCatalog catalog) {
    require(request.fields().size() == 3);
    int cube = request.i(0);
    int lockedSlot = request.i(1);
    int locked = request.i(2);
    int maxCubes = catalog.maxCubeCount();
    // CLEAN_ROOM_XML：CubeIndex 上限取自 PowerOfChaosInfo.xml (MaxCubeCount=5)。
    require(cube >= 0 && cube < maxCubes);
    require(locked == 0 || locked == 1);
    require(lockedSlot >= -1 && lockedSlot < maxCubes);
    // CUSTOM：启用锁定时（locked==1）禁止传入 -1 占位槽位，避免无校验放行。
    require(locked == 0 || lockedSlot >= 0);
  }

  private int activate(
      Connection connection, Phase9Wire.Request request, Phase9ForceCatalog catalog)
      throws Exception {
    int cube = request.i(0), lockedSlot = request.i(1), locked = request.i(2);
    require(one(connection, "SELECT count(*) FROM p9_force WHERE owner=?", owner) > 0);
    // CLEAN_ROOM_XML/CUSTOM：复用 Phase9ForceActivities 绑定规则，未绑定槽位自动分配首个闲置力量方块。
    Phase9ForceActivities.ensureCubeBoundInTxn(connection, owner, cube);
    if (locked != 0 && lockedSlot != cube) {
      require(
          one(connection, "SELECT count(*) FROM p9_cubes WHERE owner=? AND slot=?", owner, lockedSlot)
              == 1);
    }
    exec(
        connection,
        "INSERT INTO p9_cubes VALUES(?,?,?,1) ON CONFLICT(owner,slot) DO UPDATE SET"
            + " locked=excluded.locked",
        owner,
        cube,
        locked != 0 ? lockedSlot : -1);
    catalog.activate(connection, owner, cube, locked != 0);
    try (var findP =
        connection.prepareStatement(
            "SELECT a.slot,a.grade,coalesce(r.name,''),coalesce(r.value,0) FROM p9_cubes a LEFT"
                + " JOIN p9_cube_roll r ON r.owner=a.owner AND r.slot=a.slot WHERE a.owner=? ORDER"
                + " BY a.slot")) {
      findP.setLong(1, owner);
      try (var rows = findP.executeQuery()) {
        while (rows.next()) {
          data.cubes.add(
              new Phase9ResponseData.Cube(
                  rows.getInt(1), rows.getInt(2), rows.getString(3), rows.getFloat(4)));
        }
      }
    }
    return cube;
  }

  private int collection(Connection connection, Phase9Wire.Request request) throws Exception {
    int op = request.shape().opcode();
    long acct = one(connection, "SELECT account_id FROM game_character WHERE id=?", owner);
    return switch (op) {
      case 0x24FC, 0x3913, 0x0BA8, 0x4C4B, 0x9D6A, 0x632F, 0x4496 ->
          Phase9WireSoulInventory.soul(this, connection, request);
      case 0x2267, 0xAA10, 0x70E6, 0xB7E4, 0x5B01 ->
          Phase9WireEquipmentCollections.crest(this, connection, request);
      case 0xE292, 0x70F6, 0xE9F1, 0x31E4, 0x9631 ->
          Phase9WireEquipmentCollections.appearance(this, connection, request, acct);
      default -> Phase9WireCardCollection.cards(this, connection, request, acct);
    };
  }

  private int claimNpcSummonReward(Phase9Wire.Request request) throws Exception {
    String collectionId = request.text(1);
    require(collectionId != null && !collectionId.isBlank());
    String milestoneKey = "npc:" + collectionId;
    String legacyKey = "claim:" + milestoneKey;
    boolean granted =
        game.write(
            connection -> {
              long acct = one(connection, "SELECT account_id FROM game_character WHERE id=?", owner);
              require(
                  one(
                          connection,
                          "SELECT count(*) FROM p4_account_collection WHERE account_id=? AND"
                              + " collection_id=? AND category='NPC_SUMMON'",
                          acct,
                          collectionId)
                      == 1);
              EquipmentCollectionSupport.ensureMilestoneSchema(connection);
              if (hasLegacyNpcClaim(connection, acct, legacyKey)) {
                insertNpcClaim(connection, acct, milestoneKey);
                return false;
              }
              if (insertNpcClaim(connection, acct, milestoneKey) != 1) {
                return false;
              }
              game.credit(connection, "P9_Essence", 1);
              return true;
            });
    require(granted);
    return 1;
  }

  private static boolean hasLegacyNpcClaim(Connection connection, long acct, String legacyKey)
      throws SQLException {
    return one(
            connection,
            "SELECT count(*) FROM p9_traits t JOIN game_character c ON c.id=t.owner"
                + " WHERE c.account_id=? AND t.k=? AND t.v>0",
            acct,
            legacyKey)
        > 0;
  }

  private int insertNpcClaim(Connection connection, long acct, String milestoneKey)
      throws SQLException {
    return exec(
        connection,
        "INSERT OR IGNORE INTO p9_collection_milestone_claim("
            + "account_id,category,milestone_key,threshold_percent,"
            + "reward_item,reward_count,claimed_at)"
            + " VALUES(?,'NPC_SUMMON',?,100,'P9_Essence',1,?)",
        acct,
        milestoneKey,
        now);
  }

  String fromItem(Connection connection, String item, String key) throws SQLException {
    return text(
        connection,
        "SELECT UsableInfo_Params_value FROM ItemInfo WHERE Id=? AND UsableInfo_Params_key=?"
            + " AND coalesce(UsableInfo_Params_value,'')!='' ORDER BY rowid LIMIT 1",
        item,
        key);
  }
}
