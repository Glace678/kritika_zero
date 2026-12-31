/* 【模块职责】核对已领取的真实日常积分在正常角色局部快照内的实际编码。
 * 【上下游】新建私有零玩家静态库、普通 GameContext/RoleBusinessFrames 和原角色编解码器。
 * 【不变量】日周积分使用同一已登记日切与上限，只读显示不写账、无其它隔离角色泄漏。
 * 【修改指南】未实施的周奖励/刷新字段保持原默认，不把合成角色或编解码当原版客户端。
 */
package org.jfzr.protocol;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.game.GameContext;

public final class DailyAchievementSnapshotRegression {
  private static void require(boolean valid, String message) {
    if (!valid) {
      throw new AssertionError(message);
    }
  }

  private static int count(Database db, String query) throws Exception {
    try (var connection = db.open();
        var sql = connection.createStatement();
        var rows = sql.executeQuery(query)) {
      require(rows.next(), "missing ledger count");
      return rows.getInt(1);
    }
  }

  private static void seed(Database db, long owner, String mission, Instant stamp, int points,
      boolean claimed) throws Exception {
    try (var connection = db.open();
        var insert = connection.prepareStatement(
            "INSERT INTO p4_daily_mission(owner,mission,period,accepted_at,claimed_at,points) VALUES(?,?,?,?,?,?)")) {
      insert.setLong(1, owner);
      insert.setString(2, mission);
      insert.setString(3, "OWNED_FIXTURE");
      insert.setLong(4, stamp.getEpochSecond());
      if (claimed) {
        insert.setLong(5, stamp.getEpochSecond());
      } else {
        insert.setNull(5, java.sql.Types.BIGINT);
      }
      insert.setInt(6, points);
      require(insert.executeUpdate() == 1, "fixture row missing");
    }
  }

  private static RoleBusinessFrames.Snapshot identity(CharacterDao.Character role) {
    // Only the ordinary partial achievement fields require this already-existing role identity.
    return new RoleBusinessFrames.Snapshot("DailyOwnedFixture", role, null,
        "Fixture", "", "", role.id(), Map.of(), Map.of(), Map.of(), Map.of(),
        List.of(), List.of(), Map.of(), null);
  }

  private static boolean frame(RoleBusinessFrames frames, CharacterDao.Character role, int day, int week) {
    var snapshot = identity(role);
    var packet = frames.byOpcode(snapshot, 16947);
    Map<String, Object> expected = Map.of("AccountId", snapshot.account(), "PlayerId", role.name(),
        "DailyTodoAchievement", Map.of("DayPoint", (long) day, "WeekPoint", (long) week, "WeekReward", 0L,
            "UserResetCount", 0L, "IsWeeklyRewardReceived", 0L));
    boolean equal = packet.opcode() == 16947 &&
        Arrays.equals(packet.body(), RolePartialNativeCodec.encode(16947, expected));
    var decoded = RolePartialNativeCodec.decode(16947, packet.body());
    System.out.println("ordinary role fixture expected=" + day + "/" + week
        + " exact=" + equal + " decoded=" + decoded.values().get("DailyTodoAchievement"));
    return equal;
  }

  private static void verify(GameContext game, boolean enabled) throws Exception {
    var account = game.accounts().findOrCreate("DailyOwnedFixture", "");
    var first = game.characters().create(account.id(), 0, "DailyOwnedA", 27);
    var second = game.characters().create(account.id(), 1, "DailyOwnedB", 27);
    require(first != null && second != null, "ordinary fixture roles absent");
    var frames = new RoleBusinessFrames(game);
    require(frame(frames, first, 0, 0) && frame(frames, second, 0, 0), "new role default changed");
    Instant observed = Instant.now();
    var db = game.database();
    seed(db, first.id(), "TodayA", observed.minusSeconds(2), 3, true);
    seed(db, first.id(), "TodayB", observed.minusSeconds(1), 6, true);
    seed(db, first.id(), "Future", observed.plusSeconds(2 * 86400), 70, true);
    seed(db, first.id(), "Old", observed.minusSeconds(8 * 86400), 70, true);
    seed(db, first.id(), "Unclaimed", observed, 80, false);
    seed(db, second.id(), "Other", observed.minusSeconds(1), 2, true);
    int rows = count(db, "SELECT count(*) FROM p4_daily_mission");
    int sum = count(db, "SELECT sum(points) FROM p4_daily_mission");
    int firstDay = enabled ? 5 : 0;
    int firstWeek = enabled ? 7 : 0;
    int secondPoints = enabled ? 2 : 0;
    boolean match1 = frame(frames, first, firstDay, firstWeek);
    boolean match2 = frame(frames, second, secondPoints, secondPoints);
    require(rows == count(db, "SELECT count(*) FROM p4_daily_mission"), "display mutated ledger length");
    require(sum == count(db, "SELECT sum(points) FROM p4_daily_mission"), "display mutated ledger amount");
    require(match1 && match2, "daily achievement snapshot not derived from persisted role points");
  }

  public static void main(String[] args) throws Exception {
    Path file = Path.of(args[0]);
    Path source = Path.of(args[1]);
    boolean enabled = Boolean.parseBoolean(args[2]);
    require(file.getFileName().toString().equals("static-only.db")
        && file.getParent().getFileName().toString().startsWith("daily-achievement-private-")
        && Files.isRegularFile(file) && !file.startsWith(source), "not the private fixture");
    try (var db = new Database(file.toString())) {
      require(count(db, "SELECT count(*) FROM account") == 0
          && count(db, "SELECT count(*) FROM game_character") == 0, "private source not zero player");
    }
    System.setProperty("jfzr.db.path", file.toString());
    System.setProperty("jfzr.resource.root", source.toString());
    System.setProperty("jfzr.resourceRoot", source.toString());
    System.setProperty("singleplayer.rebalance.enabled", Boolean.toString(enabled));
    ServerConfig config = ServerConfig.load();
    require(Path.of(config.databasePath()).toRealPath().equals(file.toRealPath()), "wrong private DB");
    try (var game = GameContext.create(config)) {
      verify(game, enabled);
    }
    System.out.println("PASS ordinary persisted daily achievement snapshot enabled=" + enabled);
  }
}
