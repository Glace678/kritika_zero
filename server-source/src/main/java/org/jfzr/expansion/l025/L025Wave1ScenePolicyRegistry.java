/* 【模块职责】维护 P12 Wave 1 操作码细粒度场景白名单（ANY 与 DUNGEON_ONLY），默认未列入操作码 Fail-Closed。
 * 【上游入口与下游输出】供 P12WaveRouter.isSceneAllowed 与 OpcodeCatalog.scenePolicyForP12Binary 委派查询；返回场景策略或放行判定。
 * 【线程模型与不变量】无状态不可变纯静态注册表，线程安全；ANY 与 DUNGEON_ONLY 严格互斥，且严禁包含作弊帧 0x3BCE。
 * 【安全修改指南（供人类与轻量 AI 阅读）】增删 Wave 1 操作码策略后运行 server-source/build.py 并执行 org.jfzr.expansion.L025Wave1ScenePolicyRegistryTest。
 */

package org.jfzr.expansion.l025;

import java.util.Objects;
import java.util.Set;
import org.jfzr.feature.P12CombatStageService;

/**
 * Single source of truth for P12 Wave 1 opcode scene policies.
 *
 * <p>Separates town/lobby-safe Wave 1 protocols (such as Chaos Tower difficulty selection {@code
 * 0x2438}, village DPS updates {@code 0x140C}, ranking queries, and graded reward claims) from
 * dungeon-only combat protocols. Unlisted or unknown opcodes fail closed to {@link
 * ScenePolicy#DUNGEON_ONLY}.
 */
public final class L025Wave1ScenePolicyRegistry {
  /** Forbidden cheat opcode (ChangeParallelMazePointByCheat) that must never be whitelisted. */
  public static final int FORBIDDEN_CHEAT_OPCODE = 0x3BCE;

  public enum ScenePolicy {
    ANY,
    DUNGEON_ONLY;

    public boolean allows(boolean inTown) {
      return switch (this) {
        case ANY -> true;
        case DUNGEON_ONLY -> !inTown;
      };
    }
  }

  private static final Set<Integer> ANY_SCENE_OPCODES =
      Set.of(
          P12CombatStageService.OP_SELECT_CHAOS_DIFFICULTY, // 0x2438 SelectChaosTowerDifficulty
          P12CombatStageService.OP_CHANGE_VILLAGE_DPS, // 0x140C ChangeVillageDps
          P12CombatStageService.OP_AVAILABLE_START_STAGE, // 0x1825 RequestAvailableStartStage
          P12CombatStageService.OP_REQUEST_ARENA_INFO, // 0x282D RequestArenaInfo
          P12CombatStageService.OP_REQUEST_ARENA_CLEAR_COUNT, // 0x8212 RequestArenaClearCount
          P12CombatStageService.OP_REQUEST_GRADED_REWARD, // 0x7408 RequestGradedReward
          P12CombatStageService.OP_SEARCH_ARENA_RANK, // 0x17F1 SearchPlayerFromArenaRank
          P12CombatStageService.OP_REQUEST_ARENA_RANK, // 0xF27F RequestArenaRankList
          P12CombatStageService.OP_MONSTER_WAVE_RANK, // 0xC215 RequestMonsterWaveRankList
          P12CombatStageService.OP_SEARCH_MONSTER_WAVE_RANK, // 0xE252 SearchPlayerFromMonsterWaveRank
          P12CombatStageService.OP_LIST_ACCOUNT_STAGE_LIMIT, // 0xD9DC ListAccountStageLimit
          P12CombatStageService.OP_START_EVENT_STAGE, // 0x81A0 StartEventStage
          P12CombatStageService.OP_WATCH_STAGE, // 0xB88A WatchStage
          P12CombatStageService.OP_ROLE_COMBAT_SELECT, // 0x4D2F RequestRoleCombatStageSelect
          P12CombatStageService.OP_ROLE_COMBAT_CANCEL, // 0x6516 RequestRoleCombatStageCancel
          P12CombatStageService.OP_ROLE_CHANGE_READY, // 0x1B9D RequestRoleChangeReady
          P12CombatStageService.OP_REQUEST_ROLE_SELECT // 0x749E RequestRoleSelect
          );

  private static final Set<Integer> DUNGEON_ONLY_OPCODES =
      Set.of(
          // ActionSystem
          P12CombatStageService.OP_VERIFY_EVENT_OPTION, // 0x2765 RequestVerifyEventOption
          P12CombatStageService.OP_ROLL_DICE, // 0x4214 RollDice
          P12CombatStageService.OP_TEMP_RESPONSE, // 0x5847 TempResponse
          P12CombatStageService.OP_RESET_COOLDOWN, // 0x834B ResetCoolDown
          P12CombatStageService.OP_REDUCE_COOLDOWNS, // 0x961B ReduceCooldowns
          P12CombatStageService.OP_SET_SKILL_INFINITE, // 0xCFF3 SetSkillInfiniteMode
          P12CombatStageService.OP_IGNORE_COOLDOWN, // 0xE0FB IgnoreCoolDown
          // BuffSystem
          P12CombatStageService.OP_BUFF_IMMUNE, // 0xABEE Immune
          P12CombatStageService.OP_BUFF_ADD, // 0xBB4E AddBuff
          // StageSystem (in-dungeon / test / practice / intrusion)
          P12CombatStageService.OP_TELEPORT_GUIDE_POPUP, // 0x23BE RequestTeleportByGuidePopup
          P12CombatStageService.OP_INTRUSION_NPC_POP, // 0x2997 RequestIntrusionNpcPop
          P12CombatStageService.OP_STAGE_RESTART_READY, // 0x2A96 RequestStageRestartReady
          P12CombatStageService.OP_RENEW_NPC_SUMMON, // 0x3B4C RenewNpcSummonStage
          P12CombatStageService.OP_JOIN_TEST_VILLAGE, // 0x584E JoinTestVillage
          P12CombatStageService.OP_ADD_ACTION_COMMAND, // 0x87C3 AddActionCommand
          P12CombatStageService.OP_JOIN_TEST_STAGE, // 0xACDF JoinTestStage
          P12CombatStageService.OP_REQUEST_RECHALLENGE, // 0xBDD4 RequestRechallenge
          P12CombatStageService.OP_TRANSFORM_MONSTER, // 0xD509 RequestTransformMonster
          P12CombatStageService.OP_RENEW_PRACTICE, // 0xDBCD RenewPractice
          P12CombatStageService.OP_NPC_HUNTING_END, // 0xEB76 NpcHuntingEnd
          // StatusSystem (in-dungeon / practice)
          P12CombatStageService.OP_APPLY_PRACTICE_STATUS, // 0x92D2 ApplyPracticeStatus
          P12CombatStageService.OP_REQUEST_CHANGE_MP // 0xEE0B RequestChangeMp
          );

  static {
    verifyRegistryInvariants();
  }

  private L025Wave1ScenePolicyRegistry() {}

  /**
   * Resolves the scene policy for a Wave 1 opcode. Any opcode not explicitly in the town/all-scene
   * whitelist fails closed to {@link ScenePolicy#DUNGEON_ONLY}.
   */
  public static ScenePolicy policyForWave1Opcode(int opcode) {
    if (ANY_SCENE_OPCODES.contains(opcode)) {
      return ScenePolicy.ANY;
    }
    return ScenePolicy.DUNGEON_ONLY;
  }

  /**
   * Evaluates whether a Wave 1 opcode is allowed in the current scene. Intended as a 1-line
   * delegation target for {@code P12WaveRouter.isSceneAllowed}.
   */
  public static boolean isWave1SceneAllowed(int opcode, boolean inTown) {
    return policyForWave1Opcode(opcode).allows(inTown);
  }

  /** Returns {@code true} only when the Wave 1 opcode is explicitly whitelisted for town/lobby. */
  public static boolean isWave1TownAllowed(int opcode) {
    return ANY_SCENE_OPCODES.contains(opcode);
  }

  /**
   * Maps the Wave 1 scene policy into a caller-defined policy type (e.g. package-private {@code
   * OpcodeCatalog.ScenePolicy}) in a single call.
   */
  public static <T> T selectWave1Policy(int opcode, T anyPolicy, T dungeonOnlyPolicy) {
    Objects.requireNonNull(anyPolicy, "anyPolicy");
    Objects.requireNonNull(dungeonOnlyPolicy, "dungeonOnlyPolicy");
    if (ANY_SCENE_OPCODES.contains(opcode)) {
      return anyPolicy;
    }
    return dungeonOnlyPolicy;
  }

  /** Returns the immutable set of Wave 1 opcodes allowed in both town and dungeon scenes. */
  public static Set<Integer> anySceneOpcodes() {
    return ANY_SCENE_OPCODES;
  }

  /** Returns the immutable set of explicitly classified dungeon-only Wave 1 opcodes. */
  public static Set<Integer> dungeonOnlyOpcodes() {
    return DUNGEON_ONLY_OPCODES;
  }

  private static void verifyRegistryInvariants() {
    if (ANY_SCENE_OPCODES.contains(FORBIDDEN_CHEAT_OPCODE)
        || DUNGEON_ONLY_OPCODES.contains(FORBIDDEN_CHEAT_OPCODE)) {
      throw new IllegalStateException("Forbidden cheat opcode 0x3BCE must never be registered");
    }
    for (Integer op : ANY_SCENE_OPCODES) {
      if (DUNGEON_ONLY_OPCODES.contains(op)) {
        throw new IllegalStateException(
            "Overlapping Wave 1 scene policy for opcode 0x" + Integer.toHexString(op));
      }
    }
  }
}
