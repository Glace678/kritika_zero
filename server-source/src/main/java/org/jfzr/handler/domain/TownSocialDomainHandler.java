package org.jfzr.handler.domain;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.StageLicenseDao;
import org.jfzr.economy.ChatSync;
import org.jfzr.economy.EconomyPacketRouter;
import org.jfzr.economy.MailSync;
import org.jfzr.feature.FeatureHandler;
import org.jfzr.game.EnhanceSync;
import org.jfzr.game.GameContext;
import org.jfzr.game.GuildHandler;
import org.jfzr.game.MailInboxSync;
import org.jfzr.game.QuestSync;
import org.jfzr.game.SessionSelectionSync;
import org.jfzr.game.TownShopSync;
import org.jfzr.game.TownTravelSync;
import org.jfzr.game.VillageReturnSync;
import org.jfzr.handler.OpcodeDispatcher;
import org.jfzr.protocol.NativeStructuredCodec;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PopStageInfoBuilder;
import org.jfzr.session.Session;

/**
 * 城镇、商店、公会、邮件、社交与任务业务域处理器。
 * <p>聚合城镇铁匠强化、NPC 商店交易、经济系统路由、邮件收发、城镇传送、公会协议、
 * 聊天广播、任务接取/交付/放弃以及点券商城上行请求。
 */
public final class TownSocialDomainHandler {
  private static final int OP_QUEST_ACCEPT = 1202;
  private static final int OP_QUEST_COMPLETE = 312;
  private static final int OP_QUEST_COMPLETE_BATCH = 51026;
  private static final int OP_QUEST_GIVE_UP = 141;
  private static final int OP_QUEST_UPDATE_NOTICE = 61406;
  private static final int OP_QUEST_COMPLETED_LIST = 13090;
  private static final int OP_QUEST_COMPLETED_FOR_NPC = 48017;
  private static final int OP_VILLAGE_ENTER_GATE = 30122;
  private static final int OP_CHAT_OR_POP_STAGE = 26069;
  private static final int OP_AVAILABLE_START_STAGE = 6181;
  private static final int OP_LOCATION_CONDITION = 54906;
  private static final int OP_CHAT_BROADCAST_DOWNLINK = 49107;
  private static final int OP_SET_POP_STAGE_INFOS = 40319;

  private static final int[] FEATURE_UPLINK_OPCODES = {
    5827, 16273, 17583, 23526, 25353, 32119, 38279,
    39909, 47580, 49569, 49933, 60597, 60853
  };

  private final GameContext context;
  private final FeatureHandler features;
  private final QuestSync questSync;
  private final GuildHandler guildHandler;

  /** 构造城镇与社交领域处理器。 */
  public TownSocialDomainHandler(GameContext context, FeatureHandler features, QuestSync questSync) {
    this.context = Objects.requireNonNull(context, "context");
    this.features = Objects.requireNonNull(features, "features");
    this.questSync = Objects.requireNonNull(questSync, "questSync");
    this.guildHandler = new GuildHandler(context);
  }

  /** 将城镇经济拦截链与任务/社交/商城操作码注册至声明式分发器。 */
  public void register(OpcodeDispatcher.Builder builder) {
    builder
        .addDomainInterceptor(this::tryIntercept)
        .route(OP_QUEST_ACCEPT, (session, packet) -> this.questSync.accept(session, packet.body()))
        .route(OP_QUEST_COMPLETE, (session, packet) -> this.questSync.complete(session, packet.body()))
        .route(OP_QUEST_COMPLETE_BATCH, (session, packet) -> this.questSync.completeBatch(session, packet.body()))
        .route(OP_QUEST_GIVE_UP, (session, packet) -> this.questSync.giveUp(session, packet.body()))
        .route(OP_QUEST_UPDATE_NOTICE, (session, packet) -> this.questSync.updateNotice(session, packet.body()))
        .route(OP_QUEST_COMPLETED_LIST, (session, ignored) -> this.questSync.completedList(session))
        .route(OP_QUEST_COMPLETED_FOR_NPC, (session, packet) -> this.questSync.completedForNpc(session, packet.body()))
        .route(OP_VILLAGE_ENTER_GATE, (session, ignored) -> VillageReturnSync.enterGate(session))
        .route(OP_CHAT_OR_POP_STAGE, this::onChatOrPopStage)
        .route(OP_AVAILABLE_START_STAGE, (session, ignored) -> this.onAvailableStartStage(session))
        .route(OP_LOCATION_CONDITION, (ignoredSession, ignoredPacket) -> {
          // 未经服务端校验的客户端坐标条件声明不得直接自动满足任务目标。
        })
        .routes(this.features::onUplink, FEATURE_UPLINK_OPCODES);
  }

  private boolean tryIntercept(GameContext activeContext, Session session, Packet packet) {
    return EnhanceSync.handle(activeContext, session, packet)
        || TownShopSync.handle(activeContext, session, packet)
        || EconomyPacketRouter.tryHandle(activeContext, session, packet)
        || MailSync.handle(activeContext, session, packet)
        || SessionSelectionSync.onPacket(activeContext, session, packet)
        || MailInboxSync.onPacket(activeContext, session, packet)
        || TownTravelSync.onPacket(activeContext, session, packet)
        || this.guildHandler.handle(session, packet.opcode(), packet.body());
  }

  private void onChatOrPopStage(Session session, Packet packet) {
    try {
      String messageText = DomainPacketSupport.readLeadingWString(packet.body());
      if (!messageText.isEmpty()) {
        ChatSync.broadcast(this.context, session, messageText, (recipient, senderName, content) -> {
          Map<String, Object> chatState = NativeStructuredCodec.absentState(OP_CHAT_BROADCAST_DOWNLINK);
          chatState.put("SenderId", senderName);
          chatState.put("Message", content);
          this.context.sendPacket(
              recipient,
              new Packet(OP_CHAT_BROADCAST_DOWNLINK, NativeStructuredCodec.encode(OP_CHAT_BROADCAST_DOWNLINK, chatState)));
        });
      }
    } catch (RuntimeException ignored) {
    }
  }

  private void onAvailableStartStage(Session session) {
    CharacterDao.Character character = DomainPacketSupport.findSelectedCharacter(this.context, session);
    if (character == null) {
      return;
    }
    List<String> unlockedStageIds = this.context.stageLicenses().refresh(character.id()).stream()
        .map(StageLicenseDao.License::stageId)
        .distinct()
        .toList();
    this.context.sendPacket(session, new Packet(OP_SET_POP_STAGE_INFOS, PopStageInfoBuilder.buildSetPopStageInfos(unlockedStageIds)));
  }
}
