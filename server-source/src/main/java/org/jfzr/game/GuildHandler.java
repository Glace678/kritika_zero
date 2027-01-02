// 【模块职责】分发公会创建、邀请、申请和成员操作。
// 【上游入口与下游输出】GameHandler 转入 GuildCodec 已声明请求，由 GuildDao 按角色执行并同步。
// 【线程模型与不变量】当前角色不存在时消化该公会请求而不执行业务；成员权限由服务路径校验。
// 【安全修改指南（供人类与轻量 AI 阅读）】新增公会操作需核对协议字段与成员权限，不以显示名当成员凭证。

package org.jfzr.game;

import static org.jfzr.game.GuildSync.number;
import static org.jfzr.game.GuildSync.text;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.GuildDao;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.protocol.GuildCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.ProgressionSync;
import org.jfzr.pvp.GuildExpeditionService;
import org.jfzr.redteam.guards.L072_GuildSearchGuard;
import org.jfzr.session.Session;

public final class GuildHandler {
  private static final int OPCODE_SEARCH_GUILDS = 65315;
  private static final long SEARCH_COOLDOWN_NS = 500_000_000L;
  private static final int SEARCH_COOLDOWN_MAX_ENTRIES = 4096;
  private static final int SEARCH_RESPONSE_HEADER_BYTES = 12;
  private static final int PUBLIC_SUMMARY_FIXED_WIRE_BYTES = 36;
  private final GameContext ctx;
  private final GuildDao dao;
  private final GuildApplications applications;
  private final ConcurrentHashMap<Long, Long> lastSearchNsByCharacter = new ConcurrentHashMap<>();

  public GuildHandler(GameContext inputCtx) {
    this.ctx = inputCtx;
    this.dao = new GuildDao(this.ctx.database());
    this.applications = new GuildApplications(ctx, dao);
    GuildSync.registerContext(this.ctx);
  }

  public boolean handle(Session clientSession, int handleIndex, byte[] payload) {
    if (!GuildCodec.REQUESTS.contains(handleIndex)) {
      return false;
    }
    long characterId = clientSession.characterId();
    if (characterId <= 0) {
      return true;
    }
    if (handleIndex == OPCODE_SEARCH_GUILDS && isSearchThrottled(characterId)) {
      sendEmptySearchResult(clientSession);
      return true;
    }
    var request = GuildCodec.request(handleIndex, payload);
    var actor = ctx.characters().findById(characterId);
    if (actor == null) {
      return true;
    }
    if (handleIndex != OPCODE_SEARCH_GUILDS) {
      dao.reconcile(characterId);
    }
    dispatchGuildRequest(clientSession, handleIndex, request, characterId, actor);
    return true;
  }

  private void dispatchGuildRequest(
      Session clientSession,
      int opcode,
      Map<String, Object> lookup,
      long characterId,
      CharacterDao.Character actor) {
    switch (opcode) {
      case 4224 -> createGuild(clientSession, characterId, lookup, actor);
      case 5589 -> delegateGuildMaster(clientSession, characterId, lookup);
      case 5767 -> applications.inviteGuildMember(clientSession, characterId, lookup);
      case 10952 -> publishFloatingGuild(clientSession, lookup, actor);
      case 14256, 33255 -> applications.decideMembershipApplication(clientSession, characterId, lookup, opcode);
      case 16180 -> updateMemberMemo(clientSession, characterId, lookup);
      case 17947 -> updateMemberGrade(clientSession, characterId, lookup, actor);
      case 20947 -> publishGuildMemos(clientSession, characterId);
      case 25565, 28561 -> editGuildNoticeOrPromotion(clientSession, characterId, lookup, opcode);
      case 30322 -> applications.answerGuildInvitation(clientSession, characterId, lookup, actor);
      case 38596 -> applications.submitGuildApplication(clientSession, characterId, lookup);
      case 40135 -> disbandGuild(clientSession, characterId, lookup);
      case 41007 -> applications.publishGuildApplicants(clientSession, lookup);
      case 42501 -> publishGuildSnapshot(clientSession);
      case 46106 -> expelGuildMember(clientSession, characterId, lookup);
      case 49769 -> queryGuildAvailability(clientSession, characterId, lookup);
      case 54617 -> applications.cancelGuildApplication(clientSession, characterId, lookup);
      case 58391 -> leaveGuild(clientSession, characterId, lookup, actor);
      case 65315 -> searchGuilds(clientSession, characterId, lookup);
      default -> throw new IllegalStateException("Unowned guild request");
    }
  }

  private void createGuild(
      Session clientSession,
      long characterId,
      Map<String, Object> lookup,
      CharacterDao.Character actor) {
    CharacterDao.Character character = actor;
    GuildDao.Change change =
        this.dao.create(characterId, text(lookup, "GuildId"), text(lookup, "Promotion"));
    GuildSync.send(ctx,
        clientSession,
        10184,
        GuildSync.m(
            "Result",
            (long) change.result(),
            "GuildId",
            text(lookup, "GuildId"),
            "BlockExpiration",
            0L,
            "MyGuild",
            GuildSync.guild(this.ctx, change.result() == 0 ? change.guild() : null)));
    if (change.changed()) {
      CharacterDao.Character currentCharacter = this.ctx.characters().findById(characterId);
      if (currentCharacter == null) {
        return;
      }

      this.ctx.sendRaw(
          clientSession,
          new Packet(
              9317,
              ProgressionSync.playerInfo(
                  currentCharacter.name(), 3, currentCharacter.gold(), character.gold(), 0)));
      GuildSync.snapshot(this.ctx, clientSession, true);
    }
  }

  private void delegateGuildMaster(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Change currentChange =
        this.dao.delegate(
            characterId,
            text(lookup, "GuildId"),
            text(lookup, "CurrentGuildMasterId"),
            text(lookup, "NewGuildMasterId"));
    GuildSync.send(ctx,
        clientSession,
        32941,
        GuildSync.m(
            "GuildId",
            text(lookup, "GuildId"),
            "CurrentMasterId",
            text(lookup, "CurrentGuildMasterId"),
            "NewMasterId",
            text(lookup, "NewGuildMasterId"),
            "Result",
            currentChange.result() == 0 ? "SUCCESS" : "NOT_HAVE_PERMISSION"));
    if (currentChange.changed()) {
      Packet packet =
          GuildSync.packet(
              15682,
              GuildSync.m(
                  "GuildId",
                  text(lookup, "GuildId"),
                  "CurrentMasterId",
                  text(lookup, "CurrentGuildMasterId"),
                  "NewMasterId",
                  text(lookup, "NewGuildMasterId"),
                  "Grade",
                  3L));

      for (Session currentClientSession : this.ctx.sessions().all()) {
        GuildDao.Guild currentGuild =
            currentClientSession.characterId() > 0
                ? this.dao.current((long) currentClientSession.characterId())
                : null;
        if (currentGuild != null && currentGuild.oid() == currentChange.guild().oid()) {
          this.ctx.sendRaw(currentClientSession, packet);
        }
      }

      GuildSync.refreshGuild(this.ctx, currentChange.guild().oid());
    }
  }

  private void publishFloatingGuild(
      Session clientSession, Map<String, Object> lookup, CharacterDao.Character actor) {
    String currentString = text(lookup, "PlayerId");
    GuildSync.floating(
        this.ctx, clientSession, List.of(currentString.isBlank() ? actor.name() : currentString));
  }

  private void updateMemberMemo(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Change change3 =
        this.dao.edit(
            characterId,
            text(lookup, "GuildId"),
            text(lookup, "TargetPlayerID"),
            "memo",
            text(lookup, "Memo"),
            "");
    GuildDao.Member currentMember =
        change3.guild() == null
            ? null
            : this.dao.members(change3.guild().oid()).stream()
                .filter(localMember -> localMember.character() == change3.target())
                .findFirst()
                .orElse(null);
    GuildSync.send(ctx,
        clientSession,
        38447,
        GuildSync.m(
            "Result",
            (long) change3.result(),
            "TargetId",
            text(lookup, "TargetPlayerID"),
            "TargetOidPlayer",
            currentMember == null ? 0L : currentMember.oidPlayer(),
            "Memo",
            change3.result() == 0 && currentMember != null ? currentMember.memo() : "",
            "BlockExpiration",
            0L));
    if (change3.changed()) {
      GuildSync.refreshGuild(this.ctx, change3.guild().oid());
    }
  }

  private void updateMemberGrade(
      Session clientSession,
      long characterId,
      Map<String, Object> lookup,
      CharacterDao.Character actor) {
    String text =
        switch ((int) number(lookup, "Grade")) {
          case 2 -> "MANAGER";
          case 3 -> "NORMAL";
          default -> "";
        };
    GuildDao.Change change4 =
        this.dao.edit(
            characterId,
            text(lookup, "GuildId"),
            text(lookup, "TargetPlayerId"),
            "grade",
            text,
            text(lookup, "Title"));
    GuildSync.send(ctx,
        clientSession,
        41093,
        GuildSync.m(
            "RequesterId",
            actor.name(),
            "Result",
            (long) change4.result(),
            "BlockReason",
            "",
            "BlockExpiration",
            0L));
    if (change4.changed()) {
      GuildSync.refreshGuild(this.ctx, change4.guild().oid());
    }
  }

  private void publishGuildMemos(Session clientSession, long characterId) {
    GuildDao.Guild localGuild = this.dao.current(characterId);
    GuildSync.send(ctx, clientSession, 20878, GuildSync.m("Step", 0L, "MemoList", List.of()));
    if (localGuild != null) {
      GuildSync.send(ctx,
          clientSession,
          20878,
          GuildSync.m(
              "Step",
              1L,
              "MemoList",
              this.dao.members(localGuild.oid()).stream()
                  .map(member2 -> GuildSync.m("Key", member2.oidPlayer(), "Value", member2.memo()))
                  .toList()));
    }

    GuildSync.send(ctx, clientSession, 20878, GuildSync.m("Step", 2L, "MemoList", List.of()));
  }

  private void editGuildNoticeOrPromotion(
      Session clientSession, long characterId, Map<String, Object> lookup, int handleIndex) {
    GuildDao.Change change5 =
        this.dao.edit(
            characterId,
            text(lookup, "GuildId"),
            "",
            handleIndex == 28561 ? "notice" : "promotion",
            text(lookup, handleIndex == 28561 ? "Title" : "Promotion"),
            handleIndex == 28561 ? text(lookup, "Content") : "");
    GuildSync.send(ctx,
        clientSession,
        handleIndex == 28561 ? '\ue8c4' : '\u9371',
        GuildSync.m("Result", (long) change5.result(), "BlockReason", "", "BlockExpiration", 0L));
    if (change5.changed()) {
      GuildSync.refreshGuild(this.ctx, change5.guild().oid());
    }
  }

  private void disbandGuild(Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Dissolution dissolution = this.dao.breakup(characterId, text(lookup, "GuildId"));
    GuildSync.send(ctx, clientSession, 12395, GuildSync.m("Result", (long) dissolution.result()));
    if (!dissolution.changed()) {
      return;
    }
    for (GuildDao.DissolvedMember member : dissolution.members()) {
      GuildSync.removed(this.ctx, dissolution.guild(), member.name(), member.character(), false);

      for (Session session : this.ctx.sessions().all()) {
        if ((long) session.characterId() == member.character()) {
          GuildSync.snapshot(this.ctx, session, true);
        }
      }
    }
  }

  private void publishGuildSnapshot(Session clientSession) {
    GuildSync.snapshot(this.ctx, clientSession, false);
  }

  private void expelGuildMember(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildDao.Change change9 =
        this.dao.kick(characterId, text(lookup, "GuildId"), text(lookup, "ExpelleeId"));
    GuildSync.send(ctx,
        clientSession, 3479, GuildSync.m("Result", (long) change9.result(), "BlockExpiration", 0L));
    if (change9.changed()) {
      GuildSync.removed(
          this.ctx, change9.guild(), text(lookup, "ExpelleeId"), change9.target(), true);

      for (Session clientSession5 : this.ctx.sessions().all()) {
        if ((long) clientSession5.characterId() == change9.target()) {
          GuildSync.snapshot(this.ctx, clientSession5, true);
        }
      }

      GuildSync.refreshGuild(this.ctx, change9.guild().oid());
    }
  }

  private void queryGuildAvailability(
      Session clientSession, long characterId, Map<String, Object> lookup) {
    GuildSync.send(ctx,
        clientSession,
        1135,
        GuildSync.m(
            "Result", (long) this.dao.available(characterId, text(lookup, "TargetGuildID"))));
  }

  private void leaveGuild(
      Session clientSession,
      long characterId,
      Map<String, Object> lookup,
      CharacterDao.Character actor) {
    GuildDao.Change change10 = this.dao.leave(characterId, text(lookup, "GuildId"));
    GuildSync.send(ctx,
        clientSession,
        10664,
        GuildSync.m(
            "GuildId",
            text(lookup, "GuildId"),
            "Result",
            (long) change10.result(),
            "BlockExpiration",
            0L,
            "IsNoviceGuild",
            change10.guild() != null && change10.guild().novice() ? 1L : 0L));
    if (change10.changed()) {
      GuildSync.removed(this.ctx, change10.guild(), actor.name(), characterId, false);
      GuildSync.snapshot(this.ctx, clientSession, true);
      GuildSync.refreshGuild(this.ctx, change10.guild().oid());
    }
  }

  private void searchGuilds(Session clientSession, long characterId, Map<String, Object> lookup) {
    if (!tryAcquireSearchSlot(characterId)) {
      sendEmptySearchResult(clientSession);
      return;
    }
    String sanitizedWord = L072_GuildSearchGuard.sanitizeSearchTerm(text(lookup, "SearchWord"));
    var matches =
        this.dao.searchPublicSummaries(
            sanitizedWord,
            (int) number(lookup, "SearchType"),
            (int) number(lookup, "MinimumLevel"),
            (int) number(lookup, "MaximumLevel"),
            (int) number(lookup, "AlignType"),
            L072_GuildSearchGuard.DEFAULT_SEARCH_LIMIT);
    int rowBudget = L072_GuildSearchGuard.SAFE_FRAME_BODY_BUDGET - SEARCH_RESPONSE_HEADER_BYTES;
    var capped =
        L072_GuildSearchGuard.capGuildRowsForFrame(
            matches, GuildHandler::estimatePublicSummaryWireBytes, rowBudget);
    GuildSync.send(
        ctx,
        clientSession,
        24556,
        GuildSync.m(
            "Result",
            0L,
            "GuildList",
            capped.stream()
                .map(summary -> GuildSync.m("Value", GuildSync.publicData(summary)))
                .toList()));
  }

  private boolean isSearchThrottled(long characterId) {
    Long previousNs = this.lastSearchNsByCharacter.get(characterId);
    return previousNs != null && (System.nanoTime() - previousNs) < SEARCH_COOLDOWN_NS;
  }

  private boolean tryAcquireSearchSlot(long characterId) {
    long nowNs = System.nanoTime();
    pruneSearchCooldowns(nowNs);
    boolean[] allowed = new boolean[1];
    this.lastSearchNsByCharacter.compute(
        characterId,
        (key, previousNs) -> {
          if (previousNs == null || (nowNs - previousNs) >= SEARCH_COOLDOWN_NS) {
            allowed[0] = true;
            return nowNs;
          }
          return previousNs;
        });
    return allowed[0];
  }

  private void pruneSearchCooldowns(long nowNs) {
    if (this.lastSearchNsByCharacter.size() < SEARCH_COOLDOWN_MAX_ENTRIES) {
      return;
    }
    this.lastSearchNsByCharacter
        .entrySet()
        .removeIf(entry -> (nowNs - entry.getValue()) >= SEARCH_COOLDOWN_NS);
    if (this.lastSearchNsByCharacter.size() >= SEARCH_COOLDOWN_MAX_ENTRIES) {
      this.lastSearchNsByCharacter.clear();
    }
  }

  private void sendEmptySearchResult(Session clientSession) {
    GuildSync.send(ctx, clientSession, 24556, GuildSync.m("Result", 0L, "GuildList", List.of()));
  }

  private static int estimatePublicSummaryWireBytes(GuildDao.PublicSummary summary) {
    if (summary == null) {
      return PUBLIC_SUMMARY_FIXED_WIRE_BYTES;
    }
    int guildIdChars = summary.id() == null ? 0 : summary.id().length();
    int promotionChars = summary.promotion() == null ? 0 : summary.promotion().length();
    int masterChars = summary.masterName() == null ? 0 : summary.masterName().length();
    return PUBLIC_SUMMARY_FIXED_WIRE_BYTES + 2 * (guildIdChars + promotionChars + masterChars);
  }

  public GuildExpeditionService.ExpeditionActionResult enterExpeditionStage(
      Session clientSession, int stageHash, long bossMaxHp) {
    long characterId = clientSession == null ? 0L : clientSession.characterId();
    if (characterId <= 0L) {
      return new GuildExpeditionService.ExpeditionActionResult(
          GuildExpeditionService.RESULT_INVALID_STATE, 0L, 0L, null, "No active character");
    }
    P12WaveStateDao p12Dao = new P12WaveStateDao(this.ctx.database());
    var result = GuildExpeditionService.enterExpeditionStage(
        p12Dao, Math.toIntExact(characterId), stageHash, bossMaxHp);
    if (result.ok()) {
      GuildDao.Guild guild = this.dao.current(characterId);
      if (guild != null) {
        GuildSync.syncExpeditionState(this.ctx, guild.oid());
      }
    }
    return result;
  }

  public GuildExpeditionService.ExpeditionActionResult reportExpeditionDamage(
      Session clientSession, long runId, long damage) {
    long characterId = clientSession == null ? 0L : clientSession.characterId();
    if (characterId <= 0L) {
      return new GuildExpeditionService.ExpeditionActionResult(
          GuildExpeditionService.RESULT_INVALID_STATE, runId, -1L, null, "No active character");
    }
    var actor = this.ctx.characters().findById(characterId);
    if (actor == null) {
      return new GuildExpeditionService.ExpeditionActionResult(
          GuildExpeditionService.RESULT_INVALID_STATE, runId, -1L, null, "Character not found");
    }
    P12WaveStateDao p12Dao = new P12WaveStateDao(this.ctx.database());
    var result = GuildExpeditionService.reportExpeditionDamage(
        p12Dao, runId, Math.toIntExact(characterId), actor.name(), damage);
    if (result.ok() && result.remainingHp() == 0L) {
      GuildDao.Guild guild = this.dao.current(characterId);
      if (guild != null) {
        GuildSync.syncExpeditionState(this.ctx, guild.oid());
      }
    }
    return result;
  }

  public GuildExpeditionService.ExpeditionActionResult settleExpedition(
      Session clientSession, long runId, long diamondPool) {
    long characterId = clientSession == null ? 0L : clientSession.characterId();
    if (characterId <= 0L) {
      return new GuildExpeditionService.ExpeditionActionResult(
          GuildExpeditionService.RESULT_INVALID_STATE, runId, -1L, null, "No active character");
    }
    P12WaveStateDao p12Dao = new P12WaveStateDao(this.ctx.database());
    var result = GuildExpeditionService.settleExpeditionByOfficer(
        p12Dao, runId, diamondPool, Math.toIntExact(characterId));
    if (result.ok()) {
      GuildDao.Guild guild = this.dao.current(characterId);
      if (guild != null) {
        GuildSync.syncExpeditionState(this.ctx, guild.oid());
      }
    }
    return result;
  }

  public GuildExpeditionService.CombatSettlementReceipt settleExpeditionCombat(
      Session clientSession, String settlementId, long runId, long diamondPool,
      String stageId, long clearDurationMs, String players, long treasuryDiaBonus) {
    long characterId = clientSession == null ? 0L : clientSession.characterId();
    if (characterId <= 0L) {
      return new GuildExpeditionService.CombatSettlementReceipt(
          false, false, settlementId == null ? "" : settlementId, "GUILD_EXPEDITION",
          0, 0, 0L, "No active character");
    }
    P12WaveStateDao p12Dao = new P12WaveStateDao(this.ctx.database());
    var receipt = GuildExpeditionService.settleExpeditionCombat(
        p12Dao, settlementId, runId, Math.toIntExact(characterId), diamondPool,
        stageId, clearDurationMs, players, treasuryDiaBonus, System.currentTimeMillis());
    if (receipt.ok() && !receipt.duplicate() && receipt.guildId() > 0) {
      GuildSync.syncExpeditionState(this.ctx, receipt.guildId());
    }
    return receipt;
  }

  public GuildExpeditionService.CombatSettlementReceipt settleGuildBossBattle(
      Session clientSession, String battleId, long damage,
      long treasuryDiaBonus, long weeklyWarPointDelta) {
    long characterId = clientSession == null ? 0L : clientSession.characterId();
    GuildDao.Guild guild = characterId > 0L ? this.dao.current(characterId) : null;
    if (guild == null) {
      return new GuildExpeditionService.CombatSettlementReceipt(
          false, false, battleId == null ? "" : battleId, "GUILD_BOSS",
          0, (int) Math.max(0L, characterId), 0L, "Character is not in a guild");
    }
    P12WaveStateDao p12Dao = new P12WaveStateDao(this.ctx.database());
    var receipt = GuildExpeditionService.settleGuildBossBattle(
        p12Dao, battleId, Math.toIntExact(guild.oid()), Math.toIntExact(characterId),
        damage, treasuryDiaBonus, weeklyWarPointDelta, System.currentTimeMillis());
    if (receipt.ok() && !receipt.duplicate()) {
      GuildSync.refreshGuild(this.ctx, guild.oid());
    }
    return receipt;
  }

  public GuildExpeditionService.CombatSettlementReceipt settleSiegeZoneBattle(
      Session clientSession, String battleId, int zoneId, boolean isAttackWin,
      List<Integer> attendeeCharacterIds, long treasuryDiaReward, long memberWarPointDelta) {
    long characterId = clientSession == null ? 0L : clientSession.characterId();
    GuildDao.Guild guild = characterId > 0L ? this.dao.current(characterId) : null;
    if (guild == null) {
      return new GuildExpeditionService.CombatSettlementReceipt(
          false, false, battleId == null ? "" : battleId, "GUILD_SIEGE",
          0, (int) Math.max(0L, characterId), 0L, "Character is not in a guild");
    }
    P12WaveStateDao p12Dao = new P12WaveStateDao(this.ctx.database());
    var receipt = GuildExpeditionService.settleSiegeZoneBattle(
        p12Dao, battleId, Math.toIntExact(guild.oid()), zoneId, isAttackWin,
        attendeeCharacterIds, treasuryDiaReward, memberWarPointDelta, System.currentTimeMillis());
    if (receipt.ok() && !receipt.duplicate()) {
      GuildSync.refreshGuild(this.ctx, guild.oid());
    }
    return receipt;
  }

  public GuildExpeditionService.CombatSettlementReceipt settleCompetitionRound(
      Session clientSession, String roundId, String seasonKey, long opponentGuildId,
      int roundNo, String stageId, long clearTimeMs, int myScore, int opponentScore,
      int resultCode, String victoryGuild, int ratingDelta, int warPointDelta, String players) {
    long characterId = clientSession == null ? 0L : clientSession.characterId();
    GuildDao.Guild guild = characterId > 0L ? this.dao.current(characterId) : null;
    if (guild == null) {
      return new GuildExpeditionService.CombatSettlementReceipt(
          false, false, roundId == null ? "" : roundId, "GUILD_COMPETITION",
          0, (int) Math.max(0L, characterId), 0L, "Character is not in a guild");
    }
    P12WaveStateDao p12Dao = new P12WaveStateDao(this.ctx.database());
    var receipt = GuildExpeditionService.settleCompetitionRound(
        p12Dao, roundId, seasonKey, guild.oid(), opponentGuildId, roundNo, stageId,
        clearTimeMs, myScore, opponentScore, resultCode, victoryGuild, ratingDelta,
        warPointDelta, Math.toIntExact(characterId), players, System.currentTimeMillis());
    if (receipt.ok() && !receipt.duplicate()) {
      GuildSync.refreshGuild(this.ctx, guild.oid());
    }
    return receipt;
  }

}
