// 【模块职责】无头验证扩展槽位常量契约、建角到 Session.selectCharacter 闭环及越界槽位拦截。
// 【上游入口与下游输出】使用隔离临时 SQLite 库与纯内存 Session，验证 CharacterDao.create 与 Session.selectCharacter。
// 【线程模型与不变量】单线程验证 0..15 合法槽位可绑定会话，slot < 0 或 slot >= 16 抛出 Invalid character seat，未购权益账号建角仍限 8 槽。
// 【安全修改指南（供人类与轻量 AI 阅读）】仅在临时目录运行并自动清理；调整 CharacterDao 槽位上限或 Session.selectCharacter 守卫后须复跑。

package org.jfzr.session;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.util.Comparator;
import java.util.stream.Stream;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;

public final class ExtraCharacterSlotSelectionRegression {
  private static int checks;

  private ExtraCharacterSlotSelectionRegression() {}

  private static void check(boolean condition, String reason) {
    if (!condition) {
      throw new AssertionError(reason);
    }
    checks++;
  }

  private static void expectInvalidSeat(Runnable action, String label) {
    try {
      action.run();
    } catch (IllegalArgumentException expected) {
      check(
          "Invalid character seat".equals(expected.getMessage()),
          label + ": unexpected message=" + expected.getMessage());
      return;
    }
    throw new AssertionError(label + ": expected IllegalArgumentException(Invalid character seat)");
  }

  private static CharacterDao.Character stubCharacter(long id, long accountId, int slot, String name) {
    return new CharacterDao.Character(
        id, accountId, slot, name, 1, 1, 0L, 0L, 0L, new int[7], new int[7]);
  }

  private static void testSlotConstants() {
    check(CharacterDao.MAX_ROLE_PER_ACCOUNT == 8, "MAX_ROLE_PER_ACCOUNT must remain 8");
    check(CharacterDao.MAX_EXTRA_ROLE_SLOTS == 8, "MAX_EXTRA_ROLE_SLOTS must remain 8");
    check(CharacterDao.MAX_TOTAL_ROLE_SLOTS == 16, "MAX_TOTAL_ROLE_SLOTS must equal 16");
  }

  private static void testSessionSeatBoundaries() {
    Session session = new Session("extra-slot-boundary", null, Stage.GAME);
    session.account("boundary_tester");

    CharacterDao.Character slot8 = stubCharacter(1008L, 42L, 8, "SeatEight");
    session.selectCharacter(slot8);
    check(session.characterId() == 1008, "slot=8 character must bind to session");

    CharacterDao.Character slot15 = stubCharacter(1015L, 42L, 15, "SeatFifteen");
    session.selectCharacter(slot15);
    check(session.characterId() == 1015, "slot=15 character must bind to session");

    CharacterDao.Character negativeSlot = stubCharacter(1099L, 42L, -1, "SeatNegative");
    expectInvalidSeat(() -> session.selectCharacter(negativeSlot), "slot=-1 rejected");
    check(session.characterId() == 1015, "rejected slot=-1 must not alter bound characterId");

    CharacterDao.Character overflowSlot = stubCharacter(1016L, 42L, 16, "SeatSixteen");
    expectInvalidSeat(() -> session.selectCharacter(overflowSlot), "slot=16 rejected");
    check(session.characterId() == 1015, "rejected slot=16 must not alter bound characterId");
  }

  private static void seedSchema(Database db) throws Exception {
    try (Connection conn = db.open(); Statement st = conn.createStatement()) {
      st.execute("CREATE TABLE account(id INTEGER PRIMARY KEY AUTOINCREMENT, login TEXT UNIQUE NOT NULL)");
      st.execute(
          "CREATE TABLE game_character("
              + "id INTEGER PRIMARY KEY AUTOINCREMENT, account_id INTEGER NOT NULL, "
              + "name TEXT UNIQUE NOT NULL, class_id INTEGER NOT NULL DEFAULT 1, "
              + "level INTEGER NOT NULL DEFAULT 1, exp INTEGER NOT NULL DEFAULT 0, "
              + "gold INTEGER NOT NULL DEFAULT 0, dia INTEGER NOT NULL DEFAULT 0, "
              + "slot_index INTEGER NOT NULL DEFAULT 0, delete_at TEXT, "
              + "part_head INTEGER NOT NULL DEFAULT 0, part_upper INTEGER NOT NULL DEFAULT 0, "
              + "part_lower INTEGER NOT NULL DEFAULT 0, part_hand INTEGER NOT NULL DEFAULT 0, "
              + "part_foot INTEGER NOT NULL DEFAULT 0, part_face INTEGER NOT NULL DEFAULT 0, "
              + "part_eye INTEGER NOT NULL DEFAULT 0, color_head INTEGER NOT NULL DEFAULT 0, "
              + "color_upper INTEGER NOT NULL DEFAULT 0, color_lower INTEGER NOT NULL DEFAULT 0, "
              + "color_hand INTEGER NOT NULL DEFAULT 0, color_foot INTEGER NOT NULL DEFAULT 0, "
              + "color_face INTEGER NOT NULL DEFAULT 0, color_eye INTEGER NOT NULL DEFAULT 0, "
              + "created_at TEXT DEFAULT CURRENT_TIMESTAMP, updated_at TEXT DEFAULT CURRENT_TIMESTAMP)");
      st.execute(
          "CREATE TABLE p12_cashshop_entitlement("
              + "character_id INTEGER NOT NULL, product_key TEXT NOT NULL, "
              + "quantity INTEGER NOT NULL DEFAULT 0, expires_at INTEGER NOT NULL DEFAULT 0, "
              + "updated_at INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(character_id, product_key))");
      st.execute("INSERT INTO account(id, login) VALUES(1, 'premium_tester'), (2, 'basic_tester')");
    }
  }

  private static void testCreateToSelectEndToEnd() throws Exception {
    Path tempDir = Files.createTempDirectory("extra-slot-select-");
    try (Database db = new Database(tempDir.resolve("test.db").toString())) {
      seedSchema(db);
      CharacterDao dao = new CharacterDao(db);

      CharacterDao.Character baseHero = dao.create(1L, 0, "PremiumBase", 1);
      check(baseHero != null && baseHero.slot() == 0, "base hero created in slot 0");

      try (Connection conn = db.open(); Statement st = conn.createStatement()) {
        st.execute(
            "INSERT INTO p12_cashshop_entitlement(character_id, product_key, quantity)"
                + " VALUES(" + baseHero.id() + ", 'premium_player_slot', 2)");
      }
      check(dao.maxCharacterSlots("premium_tester") == 10, "premium_tester maxCharacterSlots == 10");

      CharacterDao.Character slot8Hero = dao.create(1L, 8, "PremiumSlot8", 1);
      check(slot8Hero != null && slot8Hero.slot() == 8, "premium_tester creates character in slot 8");

      CharacterDao.Character persisted = dao.findByLoginAndName("premium_tester", "PremiumSlot8");
      check(persisted != null && persisted.id() == slot8Hero.id(), "findByLoginAndName locates slot 8");

      Session session = new Session("extra-slot-e2e", null, Stage.GAME);
      session.account("premium_tester");
      session.selectCharacter(persisted);
      check(session.characterId() == slot8Hero.id(), "Session.selectCharacter binds slot 8 character");

      CharacterDao.Character rejectedBasic = dao.create(2L, 8, "BasicSlot8", 1);
      check(rejectedBasic == null, "unentitled account cannot create character in slot 8");
    } finally {
      deleteTempDir(tempDir);
    }
  }

  private static void deleteTempDir(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      for (Path path : walk.sorted(Comparator.reverseOrder()).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }

  public static void main(String[] args) throws Exception {
    testSlotConstants();
    testSessionSeatBoundaries();
    testCreateToSelectEndToEnd();
    System.out.println("PASS ExtraCharacterSlotSelectionRegression checks=" + checks);
  }
}
