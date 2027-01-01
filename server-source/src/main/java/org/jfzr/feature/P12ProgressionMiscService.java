/* 【模块职责】将养成、自动对战和角色操作分派给实际业务入口，保留旧波次接口。
 * 【上游入口与下游输出】P12WaveHandlers → 0x3BAC 绑定效果点账本、对战房间和其他既有业务。
 * 【线程模型与不变量】扣点升级使用同一事务；选择完成和战斗结束通知不能自行生成通关记录。
 * 【安全修改指南（供人类与轻量 AI 阅读）】先核对路由与静态配置，运行 ZenithSocialRegression。
 */

package org.jfzr.feature;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.economy.TradeModels;
import org.jfzr.protocol.P12BinaryWireCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.progression.social.AbilityLedger;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;
import org.jfzr.session.Session;
import org.jfzr.session.StageRoom;
import org.jfzr.pvp.arena.autobattle.AutoBattleRooms;

/**
 * Wave 4 progression business logic plus binary-verified push S2C builders for push-only systems.
 *
 * <p>Covers Actor, AutoBattle, Contract, DailyTodo, Quest, Servant, SpecialAttack, Title (Wave 4),
 * delegates Wave 1 to {@link P12CombatStageService} and Wave 5 to {@link P12EventSessionService},
 * and exposes server-initiated S2C emitters for AnnonceSystem, AasSystem, CustomizingSystem, and
 * SubMissionSystem.
 */
public final class P12ProgressionMiscService {
  public static final int OP_ROLL_DICE = P12CombatStageService.OP_ROLL_DICE;
  public static final int OP_TEMP_RESPONSE = P12CombatStageService.OP_TEMP_RESPONSE;
  public static final int OP_RESET_COOLDOWN = P12CombatStageService.OP_RESET_COOLDOWN;
  public static final int OP_SET_SKILL_INFINITE = P12CombatStageService.OP_SET_SKILL_INFINITE;
  public static final int OP_SELECT_CHAOS_DIFFICULTY =
      P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY;

  public static final int OP_PRESS_INTERACTIVE_NPC = 0x29DD;
  public static final int OP_EXPIRE_RETURN = 0x2DAA;
  public static final int OP_CHANGE_OVER_CRITICAL = 0x315E;
  public static final int OP_RELEASE_INTERACTIVE_NPC = 0x3366;
  public static final int OP_UPGRADE_ABILITY = 0x3BAC;
  public static final int OP_SWAP_SELECT_SLOT = 0x3E07;
  public static final int OP_OLD_SKILLS_AND_QUICK_SLOTS = 0x4009;
  public static final int OP_SUMMON_PRACTICE_NPC = 0x4306;
  public static final int OP_UPDATE_CHAIN_BY_STAGE_CLEAR = 0x7A82;
  public static final int OP_REWARD_AUTO_HUNTING = 0x7AF6;
  public static final int OP_RECOMMAND_SKILLS = 0x837F;
  public static final int OP_CHANGE_SICKNESS_RATIO = 0x8A7B;
  public static final int OP_REQUEST_LICENSES = 0xA84E;
  public static final int OP_UNSUMMON_PRACTICE_NPC = 0xAD1D;
  public static final int OP_EQUIP_ABILITIES = 0xB95D;
  public static final int OP_SET_AGGRO_TARGET = 0xCD02;
  public static final int OP_ENTER_AUTO_HUNTING = 0xDA0D;
  public static final int OP_SORT_SELECT_SLOT = 0xE411;
  public static final int OP_CHANGE_SKILL_TAB = 0xE5F2;
  public static final int OP_CANCEL_AUTO_HUNTING = 0xEDBA;

  public static final int OP_REWARD_BATTLE_PASS = 0x9ECF;
  public static final int OP_SELECT_BP_ROYAL = 0xF250;
  public static final int OP_AUTOBATTLE_SELECT_CARD = 0x034B;
  public static final int OP_AUTOBATTLE_FINISH = 0x3208;
  public static final int OP_AUTOBATTLE_ROOM_LIST = 0x4921;
  public static final int OP_AUTOBATTLE_TELEPORT_VILLAGE = 0x6FF7;
  public static final int OP_AUTOBATTLE_LEAVE = 0x8EFD;
  public static final int OP_AUTOBATTLE_READY = 0xA3D6;
  public static final int OP_AUTOBATTLE_CREATE = 0xCE20;
  public static final int OP_AUTOBATTLE_START_NEXT_ROUND = 0xD121;
  public static final int OP_AUTOBATTLE_BATTLE_COUNTDOWN_ENDED = 0xD72B;
  public static final int OP_AUTOBATTLE_END = 0xDDCD;
  public static final int OP_AUTOBATTLE_JOIN = 0xEB2A;
  public static final int OP_AUTOBATTLE_STARTING_COUNTDOWN_ENDED = 0xEB5B;

  public static final int OP_SPECIAL_ATTACK_START = 0x1B23;
  public static final int OP_SPECIAL_ATTACK_INACTIVATE = 0x421F;
  public static final int OP_SPECIAL_ATTACK_ACTIVATE = 0x6AB1;
  public static final int OP_SERVANT_RIDE = 0xA027;
  public static final int OP_TITLE_EXPIRED = 0x9484;
  public static final int OP_QUEST_EVENT_ACTIVATED = 0x1B6D;
  public static final int OP_QUEST_REGET_ACCEPT_REWARD = 0x32B1;
  public static final int OP_QUEST_REQUEST_ACCEPTING_ITEM = 0x64AD;
  public static final int OP_QUEST_TELEPORT_VILLAGE = 0x90A7;
  public static final int OP_QUEST_DAILY_PVP_REWARD = 0xB46D;

  public static final int OP_SET_ALLOW_DISPLAY_INFO =
      P12EventSessionService.OP_SET_ALLOW_DISPLAY_INFO;
  public static final int OP_SET_ANONYMITY_STATE = P12EventSessionService.OP_SET_ANONYMITY_STATE;
  public static final int OP_UPDATE_CUSTOM_CUT_MENU =
      P12EventSessionService.OP_UPDATE_CUSTOM_CUT_MENU;
  public static final int OP_CREATE_SECOND_PWD = P12EventSessionService.OP_CREATE_SECOND_PWD;
  public static final int OP_AUTH_SECOND_PWD = P12EventSessionService.OP_AUTH_SECOND_PWD;
  public static final int OP_DELETE_SECOND_PWD = P12EventSessionService.OP_DELETE_SECOND_PWD;
  public static final int OP_SCHOOL_ATTENDANCE_V2 = P12EventSessionService.OP_SCHOOL_ATTENDANCE_V2;
  public static final int OP_BINGO_DATA = P12EventSessionService.OP_BINGO_DATA;
  public static final int OP_REMOVE_TUTORIAL = P12EventSessionService.OP_REMOVE_TUTORIAL;

  public static final int S2C_ANNONCE_WORLD_NOTICE = 0x2DBC;
  public static final int S2C_AAS_NOTIFY_STATE = 0x1B4D;
  public static final int S2C_CUSTOMIZING_CHANGE = 0x66AA;
  public static final int S2C_SUBMISSION_COMPLETE = 0x85F5;
  public static final int S2C_QUEST_ACCEPTING_ITEM_FAILED = 0x0CE1;
  public static final int S2C_QUEST_REGET_ACCEPT_REWARD_FAILED = 0x1860;
  public static final int S2C_SYNC_BATTLE_PASS = BattlePassRewardService.S2C_SYNC_BATTLE_PASS;

  public static final String STATE_SKILL_TAB_INDEX = "skill_tab_index";
  public static final String STATE_EXTEND_SKILL_TAB = "extend_skill_tab";
  private static final String ENTITLEMENT_EXTEND_SKILL_TAB_PREFIX = "extend_skill_tab:%";

  /** 角色技能方案页的只读状态快照，供跨边界登录投影无副作用回读。 */
  public record SkillTabState(int selectedTabIndex, boolean extendSkillTab) {}

  private static final ConcurrentHashMap<Integer, String> AUTOBATTLE_STATE =
      new ConcurrentHashMap<>();
  private static final Map<StageRoom, AggroTargetState> ROOM_AGGRO_TARGETS =
      new WeakHashMap<>();

  public record AggroTargetState(
      int playerSerial, String playerName, boolean isSet, long updatedAtMs) {}

  private P12ProgressionMiscService() {}

  /**
   * 无副作用只读查询角色当前技能页与扩展页解锁状态。
   * 未解锁或历史脏值不在 {0, 1} 内时一律安全钳制返回 selectedTabIndex = 0。
   */
  public static SkillTabState loadSkillTabState(Connection conn, int characterId)
      throws SQLException {
    if (conn == null || characterId <= 0 || !TradeModels.tableExists(conn, "p12_progression_state")) {
      return new SkillTabState(0, false);
    }
    boolean extendUnlocked = hasExtendSkillTab(conn, characterId, System.currentTimeMillis());
    if (!extendUnlocked) {
      return new SkillTabState(0, false);
    }
    int selected = querySkillTabIndex(conn, characterId);
    return new SkillTabState(selected == 1 ? 1 : 0, true);
  }

  /** 判断商城权益商品键是否属于扩展技能页商品（extend_skill_tab 或 extend_skill_tab:*）。 */
  public static boolean isExtendSkillTabProductKey(String productKey) {
    return productKey != null
        && (STATE_EXTEND_SKILL_TAB.equals(productKey)
            || productKey.startsWith(STATE_EXTEND_SKILL_TAB + ":"));
  }

  /** 事务内幂等授予角色扩展技能页权益，供上游商城或消耗品核销模块统一调用。 */
  public static void grantExtendSkillTab(Connection connection, int characterId, long nowMillis)
      throws SQLException {
    SocialBody.require(connection != null && characterId > 0, "invalid extend skill tab target");
    String upsertSql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, 'UNLOCKED', 1, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, level_value = 1, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
      statement.setInt(1, characterId);
      statement.setString(2, STATE_EXTEND_SKILL_TAB);
      statement.setLong(3, nowMillis);
      statement.executeUpdate();
    }
  }

  public static AggroTargetState currentAggroTarget(StageRoom room) {
    if (room == null) {
      return null;
    }
    synchronized (ROOM_AGGRO_TARGETS) {
      return ROOM_AGGRO_TARGETS.get(room);
    }
  }
  public static String currentAutoBattleState(int characterId) {
    return AUTOBATTLE_STATE.getOrDefault(characterId, "IDLE");
  }

  public static void clearAutoBattleState(int characterId) {
    AUTOBATTLE_STATE.remove(characterId);
  }

  public static boolean clearSpecialAttackSession(P12WaveStateDao stateDao, int characterId) {
    if (stateDao == null || characterId <= 0) {
      return false;
    }
    return SpecialAttackStateService.resetActiveSession(
        stateDao, characterId, System.currentTimeMillis());
  }

  public static void handleWave1(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    P12CombatStageService.handleWave1(
        stateDao, characterId, clientSession, systemName, packet, overrides);
  }

  public static void handleWave4(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    if ("AutoBattleSystem".equals(systemName)) {
      handleAutoBattle(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("ActorSystem".equals(systemName)) {
      try {
        handleActor(stateDao, characterId, clientSession, packet, overrides);
      } catch (BusinessRejectionException rejected) {
        SocialBody.reject(packet, overrides);
      }
      return;
    }
    if ("DailyTodoSystem".equals(systemName)) {
      try {
        handleDailyTodo(stateDao, characterId, clientSession, packet, overrides);
      } catch (BusinessRejectionException rejected) {
        SocialBody.reject(packet, overrides);
      }
      return;
    }
    try {
      handleWave4AuxiliarySystems(stateDao, characterId, clientSession, systemName, packet, overrides);
    } catch (BusinessRejectionException rejected) {
      SocialBody.reject(packet, overrides);
    }
  }

  public static void handleWave5(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    P12EventSessionService.handleWave5(
        stateDao, characterId, clientSession, systemName, packet, overrides);
  }

  private static void handleAutoBattle(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    try {
      Packet decoded = SocialBody.businessPacket(clientSession, packet);
      // 兼容旧诊断查询；所有可变状态与判定只读取当前 DAO 的事务快照。
      Map<Integer, String> changes =
          AutoBattleRooms.apply(stateDao, characterId, clientSession, decoded, overrides);
      for (Map.Entry<Integer, String> entry : changes.entrySet()) {
        if ("LEFT".equals(entry.getValue())) {
          clearAutoBattleState(entry.getKey());
        } else {
          AUTOBATTLE_STATE.put(entry.getKey(), entry.getValue());
        }
      }
    } catch (BusinessRejectionException rejected) {
      SocialBody.reject(packet, overrides);
    }
  }

  private static void handleActor(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_SET_AGGRO_TARGET
        || opcode == OP_UPGRADE_ABILITY
        || opcode == OP_EQUIP_ABILITIES
        || opcode == OP_CHANGE_SKILL_TAB
        || opcode == OP_EXPIRE_RETURN) {
      packet = SocialBody.businessPacket(clientSession, packet);
    }
    if (opcode == OP_SET_AGGRO_TARGET) {
      handleSetAggroTarget(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_UPGRADE_ABILITY) {
      AbilityLedger.upgrade(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_EQUIP_ABILITIES) {
      AbilityLedger.equip(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_CHANGE_SKILL_TAB) {
      changeSkillTab(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    handleActorInteractiveAndAutoHunt(stateDao, characterId, clientSession, opcode, packet, overrides);
  }

  private static void changeSkillTab(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    int tabIndex = body.u16();
    body.done();
    SocialBody.require(
        characterId > 0
            && clientSession != null
            && characterId == clientSession.characterId()
            && clientSession.accountId() > 0,
        "unbound skill tab session");
    SocialBody.require(tabIndex == 0 || tabIndex == 1, "unsupported skill tab");
    SocialBody.require(isSkillTabSwitchSafe(clientSession), "skill tab switch forbidden in combat");
    long ownerAccountId = clientSession.accountId();
    P12StockSaveBridge.SkillTabSync tabSync =
        stateDao.runAtomic(
            true,
            connection -> {
              verifyCharacterOwner(connection, characterId, ownerAccountId);
              long nowMillis = System.currentTimeMillis();
              if (tabIndex == 1) {
                SocialBody.require(
                    hasExtendSkillTab(connection, characterId, nowMillis),
                    "extend skill tab not unlocked");
              }
              int currentTab = querySkillTabIndex(connection, characterId) == 1 ? 1 : 0;
              P12StockSaveBridge.SkillTabSync syncPayload = null;
              if (currentTab != tabIndex) {
                P12StockSyncSender.ActiveSkillSnapshot before =
                    P12StockSyncSender.readActiveSkillSnapshot(connection, characterId);
                SkillTabSnapshotStore.swapOnTabChange(
                    connection, characterId, currentTab, tabIndex);
                P12StockSyncSender.ActiveSkillSnapshot after =
                    P12StockSyncSender.readActiveSkillSnapshot(connection, characterId);
                syncPayload = P12StockSyncSender.buildSkillTabSync(tabIndex, before, after);
              }
              upsertSkillTabIndex(connection, characterId, tabIndex, nowMillis);
              return syncPayload;
            });
    if (tabSync != null && overrides != null) {
      overrides.put(P12StockSaveBridge.SKILL_TAB_SYNC_KEY, tabSync);
    }
  }

  private static boolean isSkillTabSwitchSafe(Session clientSession) {
    String runId = clientSession.dungeonRunId();
    if (runId != null && !runId.isBlank()) {
      return false;
    }
    StageRoom room = clientSession.stageRoom();
    if (room == null || room.combat() == null) {
      return true;
    }
    return room.combat().playerSerial() <= 0 && room.combat().monsterSerials().isEmpty();
  }

  private static void verifyCharacterOwner(Connection connection, int characterId, long accountId)
      throws SQLException {
    String available = "SELECT 1 FROM sqlite_schema WHERE type='table' AND name='game_character'";
    try (PreparedStatement statement = connection.prepareStatement(available);
        ResultSet rows = statement.executeQuery()) {
      SocialBody.require(rows.next(), "missing character directory");
    }
    String ownerSql = "SELECT 1 FROM game_character WHERE id=? AND account_id=? AND delete_at IS NULL";
    try (PreparedStatement statement = connection.prepareStatement(ownerSql)) {
      statement.setInt(1, characterId);
      statement.setLong(2, accountId);
      try (ResultSet rows = statement.executeQuery()) {
        SocialBody.require(rows.next(), "character not owned by session");
      }
    }
  }

  private static boolean hasExtendSkillTab(
      Connection connection, int characterId, long nowMillis) throws SQLException {
    String stateSql =
        "SELECT 1 FROM p12_progression_state "
            + "WHERE character_id = ? AND state_key = ? "
            + "AND typeof(level_value) = 'integer' AND level_value > 0 LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(stateSql)) {
      statement.setInt(1, characterId);
      statement.setString(2, STATE_EXTEND_SKILL_TAB);
      try (ResultSet rows = statement.executeQuery()) {
        if (rows.next()) {
          return true;
        }
      }
    }
    return hasExtendSkillTabEntitlement(connection, characterId, nowMillis);
  }

  private static boolean hasExtendSkillTabEntitlement(
      Connection connection, int characterId, long nowMillis) throws SQLException {
    if (!TradeModels.tableExists(connection, "p12_cashshop_entitlement")) {
      return false;
    }
    String entitlementSql =
        "SELECT 1 FROM p12_cashshop_entitlement "
            + "WHERE character_id = ? AND (product_key = ? OR product_key LIKE ?) "
            + "AND quantity > 0 AND (expires_at = 0 OR expires_at > ?) LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(entitlementSql)) {
      statement.setInt(1, characterId);
      statement.setString(2, STATE_EXTEND_SKILL_TAB);
      statement.setString(3, ENTITLEMENT_EXTEND_SKILL_TAB_PREFIX);
      statement.setLong(4, nowMillis);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next();
      }
    }
  }

  private static int querySkillTabIndex(Connection connection, int characterId) throws SQLException {
    String sql =
        "SELECT level_value FROM p12_progression_state "
            + "WHERE character_id = ? AND state_key = ? "
            + "AND typeof(level_value) = 'integer' LIMIT 1";
    try (PreparedStatement statement = connection.prepareStatement(sql)) {
      statement.setInt(1, characterId);
      statement.setString(2, STATE_SKILL_TAB_INDEX);
      try (ResultSet rows = statement.executeQuery()) {
        return rows.next() ? rows.getInt(1) : 0;
      }
    }
  }

  private static void upsertSkillTabIndex(
      Connection connection, int characterId, int tabIndex, long nowMillis) throws SQLException {
    String upsertSql =
        "INSERT INTO p12_progression_state "
            + "(character_id, state_key, state_value, level_value, updated_at) "
            + "VALUES (?, ?, 'TAB', ?, ?) "
            + "ON CONFLICT(character_id, state_key) DO UPDATE SET "
            + "state_value = excluded.state_value, level_value = excluded.level_value, "
            + "updated_at = excluded.updated_at";
    try (PreparedStatement statement = connection.prepareStatement(upsertSql)) {
      statement.setInt(1, characterId);
      statement.setString(2, STATE_SKILL_TAB_INDEX);
      statement.setInt(3, tabIndex);
      statement.setLong(4, nowMillis);
      statement.executeUpdate();
    }
  }

  private static void handleSetAggroTarget(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    String target = body.id();
    boolean isSet = body.bit();
    body.done();
    StageRoom room = clientSession.stageRoom();
    SocialBody.require(room != null, "missing stage room");
    var combat = room.combat();
    SocialBody.require(clientSession.playerSerial() > 0, "no player in scene");
    SocialBody.require(combat.playerSerial() == clientSession.playerSerial(), "outside bound room");
    CommunityIdentity actor =
        stateDao.runAtomic(true, connection -> CommunityIdentity.owner(connection, clientSession));
    SocialBody.require(
        actor.characterId() == characterId && actor.name().equals(target), "unbound player");
    AggroTargetState nextState =
        new AggroTargetState(
            clientSession.playerSerial(), actor.name(), isSet, System.currentTimeMillis());
    synchronized (ROOM_AGGRO_TARGETS) {
      ROOM_AGGRO_TARGETS.put(room, nextState);
    }
    overrides.put("PlayerId", actor.name());
    overrides.put("IsSet", isSet);
  }
  private static void handleActorInteractiveAndAutoHunt(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    if (opcode == OP_PRESS_INTERACTIVE_NPC || opcode == OP_RELEASE_INTERACTIVE_NPC) {
      InteractiveNpcService.handle(stateDao, characterId, clientSession, opcode, packet, overrides);
      return;
    }
    if (opcode == OP_ENTER_AUTO_HUNTING) {
      AutoHuntingService.enter(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_REWARD_AUTO_HUNTING) {
      AutoHuntingService.reward(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_CANCEL_AUTO_HUNTING) {
      AutoHuntingService.cancel(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if (opcode == OP_EXPIRE_RETURN) {
      BattlePassRoyalAndReturnService.handleExpireReturn(stateDao, characterId, packet, overrides);
      return;
    }
    handleActorExtendedRoutes(stateDao, characterId, clientSession, opcode, packet, overrides);
  }

  private static void handleActorExtendedRoutes(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      int opcode,
      Packet packet,
      Map<String, Object> overrides) {
    switch (opcode) {
      case OP_SWAP_SELECT_SLOT -> ActorSelectSlotService.swap(stateDao, clientSession, packet, overrides);
      case OP_SORT_SELECT_SLOT -> ActorSelectSlotService.sort(stateDao, clientSession, packet, overrides);
      case OP_REQUEST_LICENSES -> ActorQueryRoutesService.requestLicenses(
          stateDao, characterId, clientSession, packet, overrides);
      case OP_OLD_SKILLS_AND_QUICK_SLOTS -> ActorQueryRoutesService.oldSkillsAndQuickSlots(
          stateDao, characterId, clientSession, packet, overrides);
      case OP_RECOMMAND_SKILLS -> ActorQueryRoutesService.recommandSkills(
          stateDao, characterId, clientSession, packet, overrides);
      case OP_SUMMON_PRACTICE_NPC -> ActorPracticeAndCombatService.summonPracticeNpc(
          stateDao, characterId, clientSession, packet, overrides);
      case OP_UNSUMMON_PRACTICE_NPC -> ActorPracticeAndCombatService.unsummonPracticeNpc(
          stateDao, characterId, clientSession, packet);
      case OP_CHANGE_OVER_CRITICAL -> ActorPracticeAndCombatService.changeOverCritical(
          characterId, clientSession, packet);
      case OP_CHANGE_SICKNESS_RATIO -> ActorPracticeAndCombatService.changeSicknessRatio(
          characterId, clientSession, packet);
      case OP_UPDATE_CHAIN_BY_STAGE_CLEAR -> ActorPracticeAndCombatService.updateChainByStageClear(
          stateDao, characterId, clientSession, packet);
      default -> throw new BusinessRejectionException(
          "unsupported actor opcode: 0x" + Integer.toHexString(opcode));
    }
  }

  private static void handleDailyTodo(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (opcode == OP_REWARD_BATTLE_PASS) {
      BattlePassRewardService.handleRewardRequest(stateDao, characterId, packet, overrides);
      return;
    }
    if (opcode == OP_SELECT_BP_ROYAL) {
      BattlePassRoyalAndReturnService.handleSelectBattlePassRoyal(
          stateDao, characterId, clientSession, overrides);
    }
  }

  private static void handleWave4AuxiliarySystems(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      String systemName,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if ("SpecialAttackSystem".equals(systemName)) {
      SpecialAttackStateService.handle(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("ContractSystem".equals(systemName)) {
      stateDao.upsertProgressionState(
          characterId, "contract_state", Integer.toHexString(opcode), 0);
      return;
    }
    if ("QuestSystem".equals(systemName)) {
      QuestWave4AuxiliaryService.handle(stateDao, characterId, clientSession, packet, overrides);
      return;
    }
    if ("ServantSystem".equals(systemName)) {
      stateDao.upsertProgressionState(characterId, "servant_riding", "RIDING", 1);
      return;
    }
    if ("TitleSystem".equals(systemName)) {
      stateDao.upsertProgressionState(characterId, "title_expired_checked", "CHECKED", 1);
      return;
    }
    throw new BusinessRejectionException(
        "unsupported wave4 auxiliary system: " + systemName + " op=0x" + Integer.toHexString(opcode));
  }

  public static Packet buildAnnoncePush(String playerName, int level, String itemName) {
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("Type", 1);
    values.put("PlayerID", playerName == null ? "" : playerName);
    values.put("Level", (long) Math.max(1, level));
    values.put("TargetItemName", itemName == null ? "" : itemName);
    values.put("Result", 0);
    return P12BinaryWireCodec.encodeS2c(S2C_ANNONCE_WORLD_NOTICE, values);
  }

  public static Packet buildAasNoticePush(int aasState, long playingSeconds) {
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("AasState", aasState);
    values.put("PlayingSeconds", Math.max(0L, playingSeconds));
    return P12BinaryWireCodec.encodeS2c(S2C_AAS_NOTIFY_STATE, values);
  }

  public static Packet buildCustomizingSyncPush(String playerName) {
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("PlayerId", playerName == null ? "" : playerName);
    return P12BinaryWireCodec.encodeS2c(S2C_CUSTOMIZING_CHANGE, values);
  }

  public static Packet buildSubMissionCompletePush(long totalPoint, String missionId) {
    LinkedHashMap<String, Object> values = new LinkedHashMap<>();
    values.put("TotalPoint", Math.max(0L, totalPoint));
    values.put("CompleteMissionId", missionId == null ? "" : missionId);
    return P12BinaryWireCodec.encodeS2c(S2C_SUBMISSION_COMPLETE, values);
  }

  public static Packet buildRequestQuestAcceptingItemFailedPush(int resultType) {
    return QuestWave4AuxiliaryService.buildRequestQuestAcceptingItemFailedPush(resultType);
  }

  public static Packet buildRegetAcceptRewardFailedPush() {
    return QuestWave4AuxiliaryService.buildRegetAcceptRewardFailedPush();
  }

  public static Packet buildSyncBattlePassPush(P12WaveStateDao stateDao, long characterId) {
    return BattlePassRewardService.buildSyncBattlePassPush(stateDao, characterId);
  }

  public static Packet buildSyncBattlePassPush(
      P12WaveStateDao stateDao,
      long characterId,
      BattlePassRewardService.SeasonConfig season,
      int bpPoints) {
    return BattlePassRewardService.buildSyncBattlePassPush(stateDao, characterId, season, bpPoints);
  }
}
