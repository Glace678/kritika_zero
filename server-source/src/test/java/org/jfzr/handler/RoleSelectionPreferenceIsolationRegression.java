// 【模块职责】验证 RoleSelection 选角入场偏好恢复对含空字节选项的降级以及异常隔离不中断上线、背包恢复与装备版本发布。
// 【上游入口与下游输出】在隔离临时 SQLite 库与 EmbeddedChannel 上调用 RoleSelection.onSelectPlayer，校验入场包、社交上线回调与会话状态。
// 【线程模型与不变量】仅使用临时目录与内存通道，不修改真实存档，结束后关闭上下文、恢复社交推送钩子并清理临时文件。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改 RoleSelection.sendSessionPreferenceRestoration 或 P12EventSessionService.buildEntryPreferencePackets 后必须运行本类。

package org.jfzr.handler;

import io.netty.buffer.ByteBuf;
import io.netty.channel.ChannelFuture;
import io.netty.channel.embedded.EmbeddedChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.jfzr.config.ServerConfig;
import org.jfzr.data.Database;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.feature.P12EventSessionService;
import org.jfzr.feature.P12SessionPreferenceStore;
import org.jfzr.feature.P12SocialService;
import org.jfzr.feature.P12WaveRouter;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.FrameCodec;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

public final class RoleSelectionPreferenceIsolationRegression {
  private static final String LOGIN = "role_pref_iso_acc";
  private static final String FRIEND_LOGIN = "role_pref_iso_friend_acc";
  private static int checks;

  private RoleSelectionPreferenceIsolationRegression() {}

  public static void main(String[] args) throws Exception {
    Path workDir = Files.createTempDirectory("role-pref-isolation-");
    Path dbPath = workDir.resolve("role_pref_iso.db");
    String prevDb = System.getProperty("jfzr.db.path");
    String prevRes = System.getProperty("jfzr.resource.root");
    String prevResCamel = System.getProperty("jfzr.resourceRoot");
    String prevFrameMode = System.getProperty("jfzr.frame.mode");
    System.setProperty("jfzr.db.path", dbPath.toString());
    String resRoot = resolveResourceRoot().toString();
    System.setProperty("jfzr.resource.root", resRoot);
    System.setProperty("jfzr.resourceRoot", resRoot);
    System.setProperty("jfzr.frame.mode", "framed");
    try (GameContext ctx = openIsolatedContext(dbPath)) {
      long accountId = ctx.accounts().findOrCreate(LOGIN, "hash").id();
      long friendAccountId = ctx.accounts().findOrCreate(FRIEND_LOGIN, "hash").id();
      CharacterDao.Character hero =
          ctx.characters().create(LOGIN, 0, "PrefIsoHero", 1, 20, null, null);
      CharacterDao.Character friend =
          ctx.characters().create(FRIEND_LOGIN, 0, "OnlineFriend", 1, 20, null, null);
      require(hero != null && friend != null, "seed hero and friend characters");

      GameHandler game = new GameHandler(ctx);
      try (var conn = ctx.database().open();
          var st = conn.createStatement()) {
        st.executeUpdate(
            "INSERT OR IGNORE INTO character_progression(character_id, skill_points)"
                + " SELECT id, 0 FROM game_character");
      }
      seedMutualFriendship(ctx, (int) hero.id(), (int) friend.id());

      verifyNulOptionDegradesAndCompletesEntry(ctx, game, accountId, friendAccountId, hero, friend);
      verifyPreferenceRestorationRuntimeExceptionIsolated(
          ctx, game, accountId, friendAccountId, hero, friend);

      P12WaveRouter.flushBatchEngine(ctx.database());
      P12WaveRouter.shutdownBatchEngine(ctx.database());
      System.out.println("ROLE_SELECTION_PREFERENCE_ISOLATION_OK checks=" + checks);
    } finally {
      P12SocialService.setSocialPacketPusher(null);
      P12SocialService.setSocialPresenceLookup(null);
      restoreProp("jfzr.db.path", prevDb);
      restoreProp("jfzr.resource.root", prevRes);
      restoreProp("jfzr.resourceRoot", prevResCamel);
      restoreProp("jfzr.frame.mode", prevFrameMode);
      deleteTree(workDir);
    }
  }

  private static void verifyNulOptionDegradesAndCompletesEntry(
      GameContext ctx,
      GameHandler game,
      long accountId,
      long friendAccountId,
      CharacterDao.Character hero,
      CharacterDao.Character friend)
      throws Exception {
    P12WaveStateDao dao =
        new P12WaveStateDao(ctx.database(), P12WaveRouter.batchEngineFor(ctx.database()));
    byte[] nulOption = new byte[] {0x78, (byte) 0x9C, 0x00, 0x41, 0x42};
    require(
        P12SessionPreferenceStore.saveRawPayload(
            dao, (int) hero.id(), P12EventSessionService.OP_UPDATE_PLAYER_OPTION, nulOption),
        "seed NUL-containing 0x5C9F");
    dao.putPreference((int) hero.id(), "custom_cut_menu", "IsoMenu|Slot1=SkillA");
    P12WaveRouter.flushBatchEngine(ctx.database());

    AtomicInteger socialOnlinePushes = new AtomicInteger();
    installHeroSocialPushCounter((int) hero.id(), socialOnlinePushes);

    EmbeddedChannel friendChannel = new EmbeddedChannel();
    Session friendSession =
        newBoundSession(ctx, "pref-iso-friend-1", friendChannel, FRIEND_LOGIN, friendAccountId);
    friendSession.selectCharacter(friend);

    EmbeddedChannel heroChannel = new EmbeddedChannel();
    Session heroSession = newBoundSession(ctx, "pref-iso-hero-1", heroChannel, LOGIN, accountId);
    try {
      heroSession.selectCharacter(hero);
      heroSession.equipmentSnapshot(ctx.equipment().snapshot(hero.id()));
      heroSession.equipmentPublishedRevision(null);
      invokeSendSelectedRoleBurst(game, heroSession, hero.accountId());
      List<Packet> emitted = drainPackets(heroChannel);

      require(
          emitted.stream().noneMatch(p -> p.opcode() == P12EventSessionService.S2C_PLAYER_OPTION),
          "NUL 0x5C9F must skip 0xB554 during RoleSelection");
      Packet cutMenuPacket =
          emitted.stream()
              .filter(p -> p.opcode() == P12EventSessionService.S2C_SYNC_CUSTOM_CUT_MENU)
              .findFirst()
              .orElse(null);
      require(cutMenuPacket != null, "valid 0xE9D9 must still be emitted during RoleSelection");
      Map<String, Object> decodedMenu =
          P12BinaryWireCodec.decodeS2c(
              P12EventSessionService.S2C_SYNC_CUSTOM_CUT_MENU, cutMenuPacket.body());
      require(
          "IsoMenu|Slot1=SkillA".equals(decodedMenu.get("CustomCutMenu")),
          "0xE9D9 payload matches stored custom_cut_menu");
      require(
          socialOnlinePushes.get() > 0,
          "SocialRuntimeBridge.onCharacterOnline executed after NUL 0x5C9F degradation");
      require(
          heroSession.pendingInventoryRestore() == hero.id(),
          "pendingInventoryRestore set after NUL 0x5C9F degradation");
      require(
          heroSession.equipmentSnapshot() != null
              && heroSession.equipmentSnapshot().revision()
                  == heroSession.equipmentPublishedRevision(),
          "equipmentPublishedRevision published after NUL 0x5C9F degradation");
    } finally {
      ctx.sessions().remove(heroSession);
      ctx.sessions().remove(friendSession);
      heroChannel.finishAndReleaseAll();
      friendChannel.finishAndReleaseAll();
    }
  }

  private static void verifyPreferenceRestorationRuntimeExceptionIsolated(
      GameContext ctx,
      GameHandler game,
      long accountId,
      long friendAccountId,
      CharacterDao.Character hero,
      CharacterDao.Character friend)
      throws Exception {
    P12WaveStateDao dao =
        new P12WaveStateDao(ctx.database(), P12WaveRouter.batchEngineFor(ctx.database()));
    dao.putPreference((int) hero.id(), "custom_cut_menu", "ThrowMenu|Slot1=SkillB");
    P12WaveRouter.flushBatchEngine(ctx.database());

    AtomicInteger socialOnlinePushes = new AtomicInteger();
    installHeroSocialPushCounter((int) hero.id(), socialOnlinePushes);

    AtomicInteger injectedFaults = new AtomicInteger();
    EmbeddedChannel heroChannel =
        new EmbeddedChannel() {
          @Override
          public io.netty.channel.ChannelFuture writeAndFlush(Object msg) {
            if (msg instanceof ByteBuf buf && buf.readableBytes() >= FrameCodec.HEADER_LEN) {
              int opcode = buf.getUnsignedShortLE(buf.readerIndex() + 4);
              if (opcode == P12EventSessionService.S2C_SYNC_CUSTOM_CUT_MENU) {
                injectedFaults.incrementAndGet();
                buf.release();
                throw new IllegalStateException("injected preference restoration failure");
              }
            }
            return super.writeAndFlush(msg);
          }
        };

    EmbeddedChannel friendChannel = new EmbeddedChannel();
    Session friendSession =
        newBoundSession(ctx, "pref-iso-friend-2", friendChannel, FRIEND_LOGIN, friendAccountId);
    friendSession.selectCharacter(friend);

    Session heroSession = newBoundSession(ctx, "pref-iso-hero-2", heroChannel, LOGIN, accountId);
    try {
      heroSession.selectCharacter(hero);
      heroSession.equipmentSnapshot(ctx.equipment().snapshot(hero.id()));
      heroSession.equipmentPublishedRevision(null);
      invokeSendSelectedRoleBurst(game, heroSession, hero.accountId());
      drainPackets(heroChannel);

      require(
          injectedFaults.get() == 1,
          "injected RuntimeException must actually fire inside sendSessionPreferenceRestoration");
      require(
          socialOnlinePushes.get() > 0,
          "SocialRuntimeBridge.onCharacterOnline still executes when preference restoration throws");
      require(
          heroSession.pendingInventoryRestore() == hero.id(),
          "pendingInventoryRestore still set when preference restoration throws");
      require(
          heroSession.equipmentSnapshot() != null
              && heroSession.equipmentSnapshot().revision()
                  == heroSession.equipmentPublishedRevision(),
          "equipmentPublishedRevision still published when preference restoration throws");
    } finally {
      ctx.sessions().remove(heroSession);
      ctx.sessions().remove(friendSession);
      heroChannel.finishAndReleaseAll();
      friendChannel.finishAndReleaseAll();
    }
  }

  private static void invokeSendSelectedRoleBurst(
      GameHandler game, Session clientSession, long observedOwner) throws Exception {
    var method =
        RoleSelection.class.getDeclaredMethod(
            "sendSelectedRoleBurst", GameHandler.class, Session.class, long.class);
    method.setAccessible(true);
    try {
      method.invoke(null, game, clientSession, observedOwner);
    } catch (java.lang.reflect.InvocationTargetException wrapped) {
      if (wrapped.getCause() instanceof RuntimeException runtime) {
        throw runtime;
      }
      throw wrapped;
    }
  }

  private static void installHeroSocialPushCounter(int heroId, AtomicInteger counter) {
    P12SocialService.setSocialPacketPusher(
        new P12SocialService.SocialPacketPusher() {
          @Override
          public void pushToCharacter(int targetCharId, int opcode, byte[] payload) {
            if (targetCharId == heroId) {
              counter.incrementAndGet();
            }
          }

          @Override
          public void pushToAccount(long targetAccountId, int opcode, byte[] payload) {}
        });
  }

  private static void seedMutualFriendship(GameContext ctx, int heroId, int friendId)
      throws Exception {
    try (var conn = ctx.database().open();
        var st = conn.createStatement()) {
      st.executeUpdate(
          "CREATE TABLE IF NOT EXISTS p12_friend_relations ("
              + "character_id INTEGER NOT NULL, "
              + "target_character_id INTEGER NOT NULL, "
              + "relation_type TEXT NOT NULL, "
              + "group_id INTEGER NOT NULL DEFAULT 0, "
              + "memo TEXT NOT NULL DEFAULT '', "
              + "updated_at_ms INTEGER NOT NULL DEFAULT 0, "
              + "PRIMARY KEY(character_id, target_character_id))");
      st.executeUpdate(
          "INSERT OR REPLACE INTO p12_friend_relations"
              + "(character_id, target_character_id, relation_type, group_id, memo, updated_at_ms) "
              + "VALUES(" + heroId + "," + friendId + ",'FRIEND',0,'',1),"
              + "(" + friendId + "," + heroId + ",'FRIEND',0,'',1)");
    }
  }

  private static Path resolveResourceRoot() {
    for (Path candidate :
        List.of(Path.of("../resource-minimal"), Path.of("resource-minimal"), Path.of("."))) {
      if (Files.isDirectory(candidate)) {
        return candidate.toAbsolutePath().normalize();
      }
    }
    return Path.of(".").toAbsolutePath().normalize();
  }

  private static GameContext openIsolatedContext(Path dbPath) throws Exception {
    ServerConfig config = ServerConfig.load();
    Database db = new Database(dbPath.toString(), config.soloBalance());
    try {
      db.applySchema();
      try (var input = Database.class.getResourceAsStream("/gameplay_defaults.sql");
          var conn = db.open();
          var st = conn.createStatement()) {
        require(input != null, "missing /gameplay_defaults.sql");
        st.executeUpdate(new String(input.readAllBytes(), StandardCharsets.UTF_8));
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS ClassInfo("
                + "row_id INTEGER PRIMARY KEY, Id TEXT, ClassType TEXT,"
                + " IsCreateableClass TEXT, BaseStatusId TEXT,"
                + " ActionListId TEXT, StageDefaultActionId TEXT,"
                + " VillageDefaultActionId TEXT, DefaultCustomizing_SelectedSkinColorIndex INTEGER,"
                + " DefaultQuest TEXT)");
        st.executeUpdate(
            "INSERT OR IGNORE INTO ClassInfo(row_id, Id, ClassType, IsCreateableClass, BaseStatusId,"
                + " ActionListId, StageDefaultActionId, VillageDefaultActionId,"
                + " DefaultCustomizing_SelectedSkinColorIndex)"
                + " VALUES(1, 'WARRIOR', '1', 'true', 'Strength', 'WARRIOR_ACT', 'STAND', 'STAND', 0)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS DefaultStatusData("
                + "row_id INTEGER PRIMARY KEY, Key TEXT, StatusType TEXT, Range TEXT)");
        st.executeUpdate(
            "INSERT OR IGNORE INTO DefaultStatusData(row_id, Key, StatusType, Range)"
                + " VALUES(1, 'AttackPower', 'FLOAT', ''),(2, 'CriticalRating', 'FLOAT', '')");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS vip_effect_status("
                + "vip_step TEXT NOT NULL, step_level INTEGER NOT NULL,"
                + "source_min_point INTEGER NOT NULL, status_key TEXT NOT NULL,"
                + "status_value REAL NOT NULL, source TEXT NOT NULL,"
                + "PRIMARY KEY(vip_step, step_level, status_key))");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_quest_permanent_stat("
                + "character_id INTEGER NOT NULL, status_key TEXT NOT NULL,"
                + "value INTEGER NOT NULL DEFAULT 0,"
                + "PRIMARY KEY(character_id, status_key))");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS p4_selected_title("
                + "character_id INTEGER NOT NULL, slot INTEGER NOT NULL, oid INTEGER NOT NULL,"
                + "PRIMARY KEY(character_id, slot))");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS quest_title_definition("
                + "title_id TEXT PRIMARY KEY, definition_xml TEXT NOT NULL)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_quest_title("
                + "oid INTEGER PRIMARY KEY AUTOINCREMENT, character_id INTEGER NOT NULL,"
                + "title_id TEXT NOT NULL, source_quest TEXT NOT NULL,"
                + "UNIQUE(character_id, title_id))");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_quest_equip_unlock("
                + "character_id INTEGER NOT NULL, equip_part TEXT NOT NULL,"
                + " source_quest TEXT NOT NULL, PRIMARY KEY(character_id, equip_part))");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS quest_equip_part_enum("
                + "name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS Quest("
                + "row_id INTEGER PRIMARY KEY, Id TEXT, Category TEXT, src_file TEXT)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_quest("
                + "character_id INTEGER NOT NULL, quest_id TEXT NOT NULL,"
                + " state TEXT NOT NULL, on_notice INTEGER NOT NULL DEFAULT 0,"
                + " notice_order INTEGER, PRIMARY KEY(character_id, quest_id))");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_quest_history("
                + "character_id INTEGER NOT NULL, quest_id TEXT NOT NULL,"
                + " completed_at TEXT, submitted_at TEXT, archived_at TEXT,"
                + " PRIMARY KEY(character_id, quest_id))");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS quest_rule_definition("
                + "quest_id TEXT PRIMARY KEY, category TEXT, definition_xml TEXT)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS StageInfo("
                + "row_id INTEGER PRIMARY KEY, Id TEXT, StageType TEXT,"
                + " MinimumLevelToGetLicense TEXT, OpenAllDifficultiesByLevelUp TEXT)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS stage_difficulty_rule("
                + "stage_id TEXT NOT NULL, difficulty TEXT NOT NULL)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS stage_difficulty_enum("
                + "name TEXT PRIMARY KEY, wire_value INTEGER NOT NULL)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_stage_license("
                + "character_id INTEGER NOT NULL, stage_id TEXT NOT NULL,"
                + " difficulty TEXT NOT NULL, source TEXT NOT NULL DEFAULT '',"
                + " PRIMARY KEY(character_id, stage_id, difficulty))");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS Sector(row_id INTEGER PRIMARY KEY, Id TEXT,"
                + " _parent_table TEXT, _parent_row_id TEXT, _ordinal INTEGER)");
        st.executeUpdate("INSERT OR IGNORE INTO StageInfo(row_id, Id) VALUES(1, 'S1')");
        st.executeUpdate(
            "INSERT OR IGNORE INTO Sector(row_id, Id, _parent_table, _parent_row_id, _ordinal)"
                + " VALUES(1, 'Sec1', 'StageInfo', '1', 0)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS Skill("
                + "row_id INTEGER PRIMARY KEY, Id TEXT, IsCatalapisSkill TEXT,"
                + " OwnerClassType TEXT, UsableClassTypeList TEXT,"
                + " SkillDetailInfo_MinLevelToLearn INTEGER)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS promotion_default_quick_slot("
                + "class_id TEXT NOT NULL, slot INTEGER NOT NULL, skill_id TEXT NOT NULL,"
                + " PRIMARY KEY(class_id, slot))");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_item_quick_slot("
                + "character_id INTEGER NOT NULL, skill_tab INTEGER NOT NULL DEFAULT 0,"
                + " slot INTEGER NOT NULL, item_id TEXT NOT NULL,"
                + " PRIMARY KEY(character_id, skill_tab, slot))");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS equipment_slot_map("
                + "slot TEXT PRIMARY KEY, equip_tab TEXT, tab_index INTEGER, slot_index INTEGER)");
        st.executeUpdate("CREATE TABLE IF NOT EXISTS game_guild(id INTEGER PRIMARY KEY)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS guild_member("
                + "guild_id INTEGER, character_id INTEGER, grade TEXT)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_novice_guild("
                + "character_id INTEGER PRIMARY KEY, state TEXT)");
        st.executeUpdate("CREATE TABLE IF NOT EXISTS guild_rule(key TEXT PRIMARY KEY, value TEXT)");
        st.executeUpdate(
            "INSERT OR IGNORE INTO guild_rule(key, value) VALUES"
                + "('novice_leave_level','999'),('novice_join_level','999')");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_inventory_expansion("
                + "character_id INTEGER PRIMARY KEY, paid_expand_level INTEGER NOT NULL DEFAULT 0)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS inventory_tab_map("
                + "tab_value INTEGER PRIMARY KEY, code TEXT NOT NULL, scope TEXT NOT NULL)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS InventoryExtendLevelInfo("
                + "ExpandLevel INTEGER, SlotSize INTEGER, CashInventoryNumber INTEGER, src_file TEXT)");
        st.executeUpdate(
            "INSERT OR IGNORE INTO InventoryExtendLevelInfo VALUES(1, 48, 0, 'GeneralInfo_CN.xml')");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS fatigue_rule("
                + "id INTEGER PRIMARY KEY, base_max INTEGER NOT NULL DEFAULT 70)");
        st.executeUpdate("INSERT OR IGNORE INTO fatigue_rule(id, base_max) VALUES(1, 70)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_fatigue("
                + "character_id INTEGER PRIMARY KEY, business_day TEXT NOT NULL DEFAULT '',"
                + " base_spent INTEGER NOT NULL DEFAULT 0,"
                + " membership_spent INTEGER NOT NULL DEFAULT 0,"
                + " updated_at TEXT NOT NULL DEFAULT CURRENT_TIMESTAMP)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS character_progression("
                + "character_id INTEGER PRIMARY KEY, skill_points INTEGER NOT NULL DEFAULT 0)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS p4_avatar_visibility("
                + "character_id INTEGER, tab INTEGER, slot INTEGER, visible INTEGER)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS p3_worn("
                + "character_id INTEGER, tab INTEGER, slot INTEGER, instance INTEGER, visible INTEGER)");
        st.executeUpdate(
            "CREATE TABLE IF NOT EXISTS p4_hidden_equipment("
                + "character_id INTEGER, selector INTEGER, hidden INTEGER)");
        st.executeUpdate("ALTER TABLE character_progress ADD COLUMN tutorial_end_at TEXT");
        st.executeUpdate("ALTER TABLE account ADD COLUMN bound_cash_point INTEGER NOT NULL DEFAULT 0");
        st.executeUpdate("ALTER TABLE game_character ADD COLUMN revive_stone INTEGER NOT NULL DEFAULT 0");
        st.executeUpdate("ALTER TABLE game_character ADD COLUMN revive_stone_daily INTEGER NOT NULL DEFAULT 0");
        st.executeUpdate("ALTER TABLE game_character ADD COLUMN revive_stone_pccafe INTEGER NOT NULL DEFAULT 0");
        st.executeUpdate("ALTER TABLE game_character ADD COLUMN daily_time TEXT");
      }
      org.jfzr.data.EquipmentMigration.apply(db, config.resourceRoot());
      org.jfzr.data.RoleProtocolMigration.apply(db, config.resourceRoot());
      var ctor = GameContext.class.getDeclaredConstructor(ServerConfig.class, Database.class);
      ctor.setAccessible(true);
      return ctor.newInstance(config, db);
    } catch (Exception failure) {
      db.close();
      throw failure;
    }
  }

  private static Session newBoundSession(
      GameContext ctx, String id, EmbeddedChannel channel, String login, long accountId) {
    Session session = new Session(id, channel, Stage.GAME);
    session.account(login);
    session.accountId(accountId);
    ctx.sessions().add(session);
    ctx.sessions().claimAccountOwnership(session);
    return session;
  }

  private static List<Packet> drainPackets(EmbeddedChannel channel) {
    List<Packet> packets = new ArrayList<>();
    channel.runPendingTasks();
    for (Object msg = channel.readOutbound(); msg != null; msg = channel.readOutbound()) {
      if (msg instanceof ByteBuf buf) {
        try {
          if (buf.readableBytes() >= FrameCodec.HEADER_LEN) {
            int totalLen = buf.readUnsignedShortLE();
            buf.readUnsignedShortLE();
            int opcode = buf.readUnsignedShortLE();
            int bodyLen =
                Math.min(Math.max(0, totalLen - FrameCodec.HEADER_LEN), buf.readableBytes());
            byte[] body = new byte[bodyLen];
            buf.readBytes(body);
            packets.add(new Packet(opcode, body));
          }
        } finally {
          buf.release();
        }
      }
    }
    return packets;
  }

  private static void require(boolean condition, String label) {
    checks++;
    if (!condition) {
      throw new AssertionError("RoleSelectionPreferenceIsolationRegression failed: " + label);
    }
  }

  private static void restoreProp(String key, String previous) {
    if (previous == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, previous);
    }
  }

  private static void deleteTree(Path root) throws Exception {
    if (!Files.exists(root)) {
      return;
    }
    try (var stream = Files.walk(root)) {
      for (Path path : stream.sorted((a, b) -> b.compareTo(a)).toList()) {
        Files.deleteIfExists(path);
      }
    }
  }
}
