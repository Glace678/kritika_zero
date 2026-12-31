// 【模块职责】处理师徒请求，将合法的服务结果映射为原有网络字段。
// 【上游入口与下游输出】P12FriendMentorService 已解析角色消息；本类读取参数并调用师徒业务。
// 【线程模型与不变量】奖励、申请与解除均由各自写事务提交，提交后才通知角色。
// 【安全修改指南】改业务优先查对应事务类；不要在这里复制数据库操作。
package org.jfzr.feature;

import static org.jfzr.feature.MentorApplications.ApplyOutcome;
import static org.jfzr.feature.MentorApplications.applyMentorWithDetails;
import static org.jfzr.feature.MentorApplications.registerMentor;
import static org.jfzr.feature.MentorApplications.replyMentor;
import static org.jfzr.feature.MentorBreaks.handleMentorBreak;
import static org.jfzr.feature.MentorBreaks.handleMentorBreakAgree;
import static org.jfzr.feature.MentorBreaks.handleMentorDelete;
import static org.jfzr.feature.P12FriendMentorService.MAX_BOARD_CONTENT_LENGTH;
import static org.jfzr.feature.P12FriendMentorService.MAX_MENTOR_MESSAGE_LENGTH;
import static org.jfzr.feature.P12FriendMentorService.MAX_MENTOR_TITLE_LENGTH;
import static org.jfzr.feature.P12FriendMentorService.MENTOR_APPLY_EXPIRE_SECONDS;
import static org.jfzr.feature.P12FriendMentorService.MENTOR_REGIST_EXPIRE_SECONDS;
import static org.jfzr.feature.P12FriendMentorService.MentorPushHook;
import static org.jfzr.feature.P12FriendMentorService.OP_APPLY_MENTOR;
import static org.jfzr.feature.P12FriendMentorService.OP_BREAK_MENTOR;
import static org.jfzr.feature.P12FriendMentorService.OP_BREAK_MENTOR_AGREE;
import static org.jfzr.feature.P12FriendMentorService.OP_DELETE_MENTOR;
import static org.jfzr.feature.P12FriendMentorService.OP_MENTOR_APPLY_LIST;
import static org.jfzr.feature.P12FriendMentorService.OP_MENTOR_BOARD_LIST;
import static org.jfzr.feature.P12FriendMentorService.OP_MENTOR_BOARD_POST;
import static org.jfzr.feature.P12FriendMentorService.OP_MENTOR_BOARD_REPLY;
import static org.jfzr.feature.P12FriendMentorService.OP_MENTOR_REGIST_LIST;
import static org.jfzr.feature.P12FriendMentorService.OP_REGIST_MENTOR;
import static org.jfzr.feature.P12FriendMentorService.OP_REPLY_MENTOR;
import static org.jfzr.feature.P12FriendMentorService.PageResult;
import static org.jfzr.feature.P12FriendMentorService.log;
import static org.jfzr.feature.P12FriendMentorService.nowEpochSecond;
import static org.jfzr.feature.P12FriendMentorService.postBoard;
import static org.jfzr.feature.P12FriendMentorService.toAppleMicros;

import java.util.Map;
import org.jfzr.data.dao.P12WaveStateDao;
import org.jfzr.data.dao.P12WaveStateDao.BusinessRejectionException;
import org.jfzr.feature.MentorReadModel.CharacterMentorProfile;
import org.jfzr.protocol.P12BinaryWireCodec.ContainerPayload;
import org.jfzr.protocol.Packet;
import org.jfzr.session.Session;
import org.jfzr.social.community.CommunityIdentity;
import org.jfzr.social.community.SocialBody;

final class MentorRequests {
  private MentorRequests() {}

  static volatile MentorPushHook pushHook;

  static void emitPush(
      long targetCharacterId, int s2cOpcode, Map<String, Object> fields) {
    MentorPushHook hook = pushHook;
    if (hook != null && targetCharacterId > 0) {
      hook.push(targetCharacterId, s2cOpcode, fields == null ? Map.of() : fields);
    }
  }

  private static boolean isMentorOpcode(int opcode) {
    return switch (opcode) {
      case OP_REGIST_MENTOR, OP_DELETE_MENTOR, OP_APPLY_MENTOR, OP_REPLY_MENTOR,
          OP_BREAK_MENTOR, OP_BREAK_MENTOR_AGREE, OP_MENTOR_BOARD_POST, OP_MENTOR_BOARD_REPLY,
          OP_MENTOR_REGIST_LIST, OP_MENTOR_APPLY_LIST, OP_MENTOR_BOARD_LIST -> true;
      default -> false;
    };
  }

  private static CommunityIdentity resolveMentorActor(
      P12WaveStateDao stateDao, int characterId, Session clientSession) {
    return stateDao.runAtomic(true, conn -> {
      CommunityIdentity actor = CommunityIdentity.owner(conn, clientSession);
      SocialBody.require(characterId == actor.characterId(), "character changed during operation");
      return actor;
    });
  }

  static boolean handleMentor(
      P12WaveStateDao stateDao,
      int characterId,
      Session clientSession,
      Packet packet,
      Map<String, Object> overrides) {
    int opcode = packet.opcode();
    if (!isMentorOpcode(opcode)) {
      return false;
    }
    CommunityIdentity actor = resolveMentorActor(stateDao, characterId, clientSession);
    long oid = actor.characterId();
    tryLazyAutoGraduation(stateDao, actor, overrides);
    String actorName = actor.name();
    byte[] body = packet.body() == null ? new byte[0] : packet.body();
    if (opcode == OP_REGIST_MENTOR) {
      handleMentorRegist(stateDao, oid, actorName, packet, overrides);
      return true;
    }
    if (opcode == OP_APPLY_MENTOR) {
      handleMentorApply(stateDao, oid, actorName, packet, overrides);
      return true;
    }
    if (opcode == OP_REPLY_MENTOR) {
      handleMentorReply(stateDao, oid, packet, overrides);
      return true;
    }
    if (opcode == OP_DELETE_MENTOR) {
      handleMentorDelete(stateDao, oid, packet, overrides);
      return true;
    }
    if (opcode == OP_BREAK_MENTOR) {
      handleMentorBreak(stateDao, oid, packet, overrides);
      return true;
    }
    if (opcode == OP_BREAK_MENTOR_AGREE) {
      handleMentorBreakAgree(stateDao, oid, packet, overrides);
      return true;
    }
    if (opcode == OP_MENTOR_BOARD_POST) {
      handleMentorBoardPost(stateDao, oid, packet, overrides);
      return true;
    }
    if (opcode == OP_MENTOR_BOARD_REPLY) {
      handleMentorBoardReply(stateDao, oid, packet, overrides);
      return true;
    }
    return handleMentorList(stateDao, oid, opcode, body, overrides);
  }

  private static void handleMentorRegist(
      P12WaveStateDao stateDao,
      long oid,
      String actorName,
      Packet packet,
      Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    int timeType = body.u16();
    String title = validateText(body.text(), MAX_MENTOR_TITLE_LENGTH, false, "invalid_mentor_title");
    String message =
        validateText(body.text(), MAX_MENTOR_MESSAGE_LENGTH, false, "invalid_mentor_message");
    body.done();

    long now = nowEpochSecond();
    long registId = registerMentor(stateDao, oid, actorName, timeType, title, message);
    CharacterMentorProfile profile =
        stateDao.runAtomic(false, conn -> MentorReadModel.queryCharacterProfile(conn, oid));
    overrides.put("OidRegist", registId);
    overrides.put("OidPlayer", oid);
    overrides.put("ClassType", profile.classType());
    overrides.put("CharacterName", actorName);
    overrides.put("Title", title);
    overrides.put("Message", message);
    overrides.put("Level", profile.level());
    overrides.put("TimeType", timeType);
    overrides.put("VillageDps", profile.villageDps());
    overrides.put("IsOverCome", profile.isOvercome());
    overrides.put("ExpiredTime", toAppleMicros(now + MENTOR_REGIST_EXPIRE_SECONDS));
  }

  private static void handleMentorApply(
      P12WaveStateDao stateDao,
      long oid,
      String actorName,
      Packet packet,
      Map<String, Object> overrides) {
    byte[] raw = packet.body() == null ? new byte[0] : packet.body();
    SocialBody.require(raw.length >= 16, "mentor_apply_short_body");
    SocialBody body = new SocialBody(packet);
    long targetRegist = readNonNegativeLong(body, "invalid_mentor_regist_id");
    long targetMentor = body.oid();
    int timeType = 0;
    String title = "";
    String message = "";
    if (raw.length > 16) {
      timeType = body.u16();
      title = validateText(body.text(), MAX_MENTOR_TITLE_LENGTH, false, "invalid_mentor_title");
      message =
          validateText(body.text(), MAX_MENTOR_MESSAGE_LENGTH, false, "invalid_mentor_message");
    }
    body.done();
    SocialBody.require(
        targetRegist >= 0 && targetMentor > 0 && targetMentor != oid, "invalid_mentor_target");

    CharacterMentorProfile profile =
        stateDao.runAtomic(false, conn -> MentorReadModel.queryCharacterProfile(conn, oid));
    SocialBody.require(
        profile.level() < MentorGraduation.GRADUATION_LEVEL, "apprentice_already_graduated_level");

    long now = nowEpochSecond();
    ApplyOutcome outcome =
        applyMentorWithDetails(stateDao, targetRegist, targetMentor, oid, timeType, title, message);
    overrides.put("OidApply", outcome.applyId());
    overrides.put("OidRegist", outcome.registId());
    overrides.put("OidPlayer", oid);
    overrides.put("ClassType", profile.classType());
    overrides.put("CharacterName", actorName);
    overrides.put("Title", title);
    overrides.put("Message", message);
    overrides.put("Level", profile.level());
    overrides.put("TimeType", timeType);
    overrides.put("VillageDps", profile.villageDps());
    overrides.put("IsOverCome", profile.isOvercome());
    overrides.put("ExpiredTime", toAppleMicros(now + MENTOR_APPLY_EXPIRE_SECONDS));
  }

  private static void handleMentorReply(
      P12WaveStateDao stateDao, long oid, Packet packet, Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    long applyId = body.oid();
    boolean accept = body.bit();
    body.done();
    if (!replyMentor(stateDao, oid, applyId, accept)) {
      throw new BusinessRejectionException("mentor_reply_unmatched");
    }
  }

  private static void handleMentorBoardPost(
      P12WaveStateDao stateDao, long oid, Packet packet, Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    String title =
        validateText(body.text(), MAX_MENTOR_TITLE_LENGTH, true, "invalid_mentor_board_title");
    String content =
        validateText(body.text(), MAX_BOARD_CONTENT_LENGTH, true, "invalid_mentor_board_content");
    body.done();
    postBoard(stateDao, oid, 0L, title, content);
    overrides.put("BlockReason", "");
    overrides.put("BlockExpiration", 0L);
  }

  private static void handleMentorBoardReply(
      P12WaveStateDao stateDao, long oid, Packet packet, Map<String, Object> overrides) {
    SocialBody body = new SocialBody(packet);
    long parentId = body.oid();
    String content =
        validateText(body.text(), MAX_BOARD_CONTENT_LENGTH, true, "invalid_mentor_board_content");
    body.done();
    postBoard(stateDao, oid, parentId, "", content);
  }

  private static boolean handleMentorList(
      P12WaveStateDao stateDao, long oid, int opcode, byte[] body, Map<String, Object> overrides) {
    int page = body.length >= 2 ? Math.max(1, (body[0] & 0xFF) | ((body[1] & 0xFF) << 8)) : 1;
    int pageSize =
        body.length >= 4 ? Math.max(1, Math.min(50, (body[2] & 0xFF) | ((body[3] & 0xFF) << 8))) : 10;
    if (opcode == OP_MENTOR_REGIST_LIST) {
      var res = MentorReadModel.listRegistrationsPage(stateDao, page, pageSize);
      fillListOverrides(overrides, res, "RegistLists", MentorReadModel.encodeRegistList(res.items()));
      return true;
    }
    if (opcode == OP_MENTOR_APPLY_LIST) {
      var res = MentorReadModel.listAppliesPage(stateDao, oid, page, pageSize);
      fillListOverrides(overrides, res, "ApplyInfos", MentorReadModel.encodeApplyList(res.items()));
      return true;
    }
    if (opcode == OP_MENTOR_BOARD_LIST) {
      var res = MentorReadModel.listBoardPage(stateDao, page, pageSize);
      fillListOverrides(overrides, res, "BoardList", MentorReadModel.encodeBoardList(res.items()));
      return true;
    }
    return false;
  }

  static long readNonNegativeLong(SocialBody body, String reason) {
    long lo = Integer.toUnsignedLong(body.number());
    long hi = Integer.toUnsignedLong(body.number());
    long value = lo | (hi << 32);
    SocialBody.require(value >= 0L, reason);
    return value;
  }

  private static String validateText(
      String raw, int maxLen, boolean requireNonBlank, String reason) {
    SocialBody.require(raw != null && raw.length() <= maxLen, reason);
    SocialBody.require(raw.chars().noneMatch(Character::isISOControl), reason);
    if (requireNonBlank) {
      SocialBody.require(!raw.isBlank(), reason);
    }
    return raw;
  }

  private static void tryLazyAutoGraduation(
      P12WaveStateDao stateDao, CommunityIdentity actor, Map<String, Object> overrides) {
    if (actor.level() < MentorGraduation.GRADUATION_LEVEL) {
      return;
    }
    try {
      if (MentorGraduation.checkAutoGraduation(stateDao, actor.characterId())) {
        overrides.put(P12StockSaveBridge.STOCK_GOLD_SYNC_KEY, Boolean.TRUE);
      }
    } catch (BusinessRejectionException rejected) {
      log.warn(
          "[mentor] lazy auto-graduation deferred char={} level={} reason={}",
          actor.characterId(),
          actor.level(),
          rejected.getMessage());
    }
  }

  private static void fillListOverrides(
      Map<String, Object> overrides,
      PageResult<?> page,
      String listField,
      ContainerPayload payload) {
    overrides.put("Page", page.page());
    overrides.put("PageSize", page.pageSize());
    overrides.put("TotalPageCount", page.totalPages());
    overrides.put(listField, payload);
  }

  private static void fillPageOverrides(Map<String, Object> overrides, PageResult<Long> page) {
    overrides.put("Page", page.page());
    overrides.put("PageSize", page.pageSize());
    overrides.put("TotalPageCount", page.totalPages());
    overrides.put("TotalCount", page.totalCount());
    overrides.put("ResultIds", page.items());
  }
}
