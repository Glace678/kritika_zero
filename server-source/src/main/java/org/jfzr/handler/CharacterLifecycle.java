// 【模块职责】角色创建、删除和恢复的真实事务与回包。
// 【上游入口与下游输出】游戏会话分派器调用本域；使用原有消息、服务和存储接口。
// 【线程模型与不变量】保留槽位上限、数据库事务和现有状态码。
// 【安全修改指南（供人类与轻量 AI 阅读）】修改行为前用 ZenithDispatchRegression 与对应玩家场景核对。
package org.jfzr.handler;

import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.feature.AppearanceWireCheck;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.session.Session;
import org.jfzr.session.SessionManager;
import org.jfzr.util.CharacterNamePolicy;
import org.jfzr.util.Hex;
import org.jfzr.util.TextSanitizer;
import static org.jfzr.handler.GameHandler.log;

final class CharacterLifecycle {
  private static final int MAX_CHARACTER_NAME_CODE_POINTS = 32;
  private static final int MAX_CHARACTER_NAME_UTF8_BYTES = 96;
  static final int MIN_CHARACTER_NAME_LENGTH = 2;
  static final int MAX_CHARACTER_NAME_LENGTH = 16;
  static void onCreatePlayer(GameHandler game, Session clientSession, Packet packet) {
    if (GameHandler.rejectIfSecondPasswordRequired(
        game, clientSession, OpcodeCatalog.OP_CREATE_PLAYER, packet)) {
      return;
    }
    if (clientSession.characterId() > 0) {
      log.warn(
          "[Game]   创建被拒：会话已绑定活跃角色 characterId={} account='{}'",
          clientSession.characterId(),
          clientSession.account());
      game.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return;
    }
    String loginName = clientSession.account();
    byte[] creationBytes = packet.body();
    String requestedName = PlayerManagement.readLeadingWString(creationBytes);
    int classType = PlayerManagement.parseClassType(creationBytes, requestedName);
    int playerGender = PlayerManagement.parsePlayerGender(creationBytes, requestedName);
    int[] appearance = PlayerManagement.parseAppearance(creationBytes, requestedName);
    int[] appearanceColors = PlayerManagement.parseAppearanceColors(creationBytes, requestedName);
    PlayerManagement.Customizing customizing =
        PlayerManagement.parseCustomizing(creationBytes, requestedName);
    if (!validateCreateGenderAndCustomizing(
        game, clientSession, loginName, requestedName, playerGender, customizing)) {
      return;
    }
    String classCode = classType > 0 ? game.ctx.classCodeOf(classType) : null;
    logCreationRequest(
        loginName,
        requestedName,
        classType,
        classCode,
        playerGender,
        creationBytes,
        appearance,
        appearanceColors);
    int nextFreeSlot = availableCreationSlot(game, clientSession, loginName, requestedName, classType);
    if (nextFreeSlot < 0) {
      return;
    }
    createAtFreeSlot(game,
        clientSession,
        loginName,
        nextFreeSlot,
        requestedName,
        classType,
        playerGender,
        classCode,
        appearance,
        appearanceColors,
        customizing);
  }

  private static boolean validateCreateGenderAndCustomizing(
      GameHandler game,
      Session clientSession,
      String loginName,
      String requestedName,
      int playerGender,
      PlayerManagement.Customizing customizing) {
    if (!AppearanceWireCheck.isValidCreateGender(playerGender)) {
      log.warn(
          "[Game]   创建被拒：非法性别 账号='{}' 角色名='{}' playerGender={}",
          loginName,
          requestedName,
          playerGender);
      game.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return false;
    }
    if (!AppearanceWireCheck.isValidCreateCustomizing(customizing)) {
      if (customizing == null) {
        log.warn(
            "[Game]   创建被拒：自定义外观解析失败 账号='{}' 角色名='{}'",
            loginName,
            requestedName);
      } else {
        int partCount = customizing.parts() == null ? -1 : customizing.parts().size();
        log.warn(
            "[Game]   创建被拒：非法自定义外观值域 账号='{}' 角色名='{}' parts={} skinIndex={}",
            new Object[] {loginName, requestedName, partCount, customizing.skinIndex()});
      }
      game.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return false;
    }
    return true;
  }

  static void logCreationRequest(
      String loginName,
      String requestedName,
      int classType,
      String classCode,
      int playerGender,
      byte[] creationBytes,
      int[] appearance,
      int[] appearanceColors) {
    String genderLabel;
    if (playerGender == 1) {
      genderLabel = "\u7537";
    } else {
      if (playerGender == 2) {
        genderLabel = "\u5973";
      } else {
        genderLabel = "?";
      }
    }
    log.info(
        "[Game] ★CreatePlayer 账号='{}' 角色名='{}' ClassType={} ({}) 性别={} bodyLen={} body={}",
        new Object[] {
          loginName,
          sanitizeForLog(requestedName),
          classType,
          classCode,
          genderLabel,
          creationBytes.length,
          Hex.toHex(creationBytes, 0, Math.min(creationBytes.length, 96))
        });
    if (appearance != null) {
      log.info("[Game]   \u5916\u89c2\u90e8\u4ef6 hash={}", Arrays.toString(appearance));
    }

    if (appearanceColors != null) {
      log.info("[Game]   \u914d\u8272(c1,c2)={}", Arrays.toString(appearanceColors));
    }
  }

  static void createAtFreeSlot(GameHandler game,
      Session clientSession,
      String loginName,
      int nextFreeSlot,
      String requestedName,
      int classType,
      int playerGender,
      String classCode,
      int[] appearance,
      int[] appearanceColors,
      PlayerManagement.Customizing customizing) {
    CharacterDao.Character currentCharacter =
        game.ctx
            .characters()
            .create(
                loginName, nextFreeSlot, requestedName, classType, 1, appearance, appearanceColors);
    if (currentCharacter == null) {
      log.error(
          "[Game]   \u521b\u5efa\u843d\u5e93\u5931\u8d25\uff1a\u8d26\u53f7='{}'"
              + " \u89d2\u8272\u540d='{}'",
          loginName,
          requestedName);
      game.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return;
    }
    if (playerGender > 0) {
      game.ctx.characters().updateGender(currentCharacter.id(), playerGender);
    }

    game.ctx.equipment().ensureDefaults(currentCharacter.id(), classType);
    game.ctx.classSkills().ensureInitialSkills(currentCharacter.id(), classCode);
    new RoleBusinessFrames(game.ctx).saveCustomizing(currentCharacter.id(), customizing);
    byte[] payload = CreateReplyBuilder.buildOk(game.ctx, loginName, currentCharacter);
    if (payload == null) {
      log.error("[Game]   0x04CE 模板不可用（{}）—— 退化为失败短应答，避免客户端读穿崩溃", CreateReplyBuilder.source());
      payload = CreateReplyBuilder.buildNg(6);
    }

    game.ctx.sendPacket(clientSession, new Packet(1230, payload));
    log.info(
        "[Game] ✔ 角色已创建 slot={} id={} 名字='{}' ClassType={} 等级={} 应答={}B",
        new Object[] {
          nextFreeSlot, currentCharacter.id(), requestedName, classType, 1, payload.length
        });
    SessionGatewayRouter.pushRoleList(game, clientSession, loginName);
  }

  static int availableCreationSlot(GameHandler game,
      Session clientSession, String loginName, String requestedName, int classType) {
    if (requestedName == null
        || requestedName.isBlank()
        || !TextSanitizer.isValidText(
            requestedName, MAX_CHARACTER_NAME_CODE_POINTS, MAX_CHARACTER_NAME_UTF8_BYTES)
        || !isValidCharacterName(requestedName)) {
      log.warn(
          "[Game]   创建被拒：角色名非法 '{}'",
          sanitizeForLog(requestedName));
      game.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return -1;
    }
    if (isNpcNameRejected(game, requestedName)) {
      game.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return -1;
    }
    game.ctx.characters().purgeExpiredByLogin(loginName);
    if (game.ctx.characters().nameExists(loginName, requestedName)) {
      log.warn(
          "[Game]   \u521b\u5efa\u88ab\u62d2\uff1a\u89d2\u8272\u540d '{}' \u5df2\u5b58\u5728",
          sanitizeForLog(requestedName));
      game.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return -1;
    }
    int maxCharacters = game.ctx.characters().maxCharacterSlots(loginName);
    if (maxCharacters > 0 && game.ctx.characters().countVisible(loginName) >= maxCharacters) {
      log.warn(
          "[Game]   \u521b\u5efa\u88ab\u62d2\uff1a\u89d2\u8272\u6570\u5df2\u8fbe\u4e0a\u9650"
              + " {}",
          maxCharacters);
      game.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return -1;
    }
    if (classType <= 0) {
      log.warn("[Game]   \u521b\u5efa\u88ab\u62d2\uff1aClassType \u89e3\u6790\u5931\u8d25");
      game.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return -1;
    }
    String classCode = game.ctx.classCodeOf(classType);
    if (!isCreatableBaseClass(game, classType, classCode)) {
      log.warn(
          "[Game]   创建被拒：非法或不可初始创建的职业 ClassType={} ({})",
          classType,
          classCode);
      game.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return -1;
    }
    int nextFreeSlot = game.ctx.characters().nextFreeSlot(loginName);
    if (nextFreeSlot < 0) {
      log.warn("[Game]   \u521b\u5efa\u88ab\u62d2\uff1a\u65e0\u7a7a\u95f2\u69fd\u4f4d");
      game.ctx.sendPacket(clientSession, new Packet(1230, CreateReplyBuilder.buildNg(6)));
      return -1;
    }
    return nextFreeSlot;
  }

  public static boolean isValidCharacterName(String name) {
    if (name == null || name.isEmpty() || !name.equals(name.trim())) {
      return false;
    }
    int codePoints = name.codePointCount(0, name.length());
    if (codePoints < MIN_CHARACTER_NAME_LENGTH || codePoints > MAX_CHARACTER_NAME_LENGTH) {
      return false;
    }
    for (int i = 0; i < name.length(); ) {
      int cp = name.codePointAt(i);
      if (!isAllowedCharacterNameCodePoint(cp)) {
        return false;
      }
      i += Character.charCount(cp);
    }
    return !CharacterNamePolicy.containsBadWord(name);
  }

  private static boolean isNpcNameRejected(GameHandler game, String requestedName) {
    try (var connection = game.ctx.database().open()) {
      if (CharacterNamePolicy.matchesNpcName(connection, requestedName)) {
        log.warn(
            "[Game]   创建被拒：角色名与 NPC 重名 '{}'",
            sanitizeForLog(requestedName));
        return true;
      }
      return false;
    } catch (java.sql.SQLException failure) {
      log.warn(
          "[Game]   创建被拒：校验 NPC 名称失败 '{}' ({})",
          sanitizeForLog(requestedName),
          failure.getMessage());
      return true;
    }
  }

  private static boolean isAllowedCharacterNameCodePoint(int cp) {
    if (Character.isISOControl(cp)) {
      return false;
    }
    if (cp == '_' || cp == '-') {
      return true;
    }
    int type = Character.getType(cp);
    if (type == Character.FORMAT
        || type == Character.SURROGATE
        || type == Character.PRIVATE_USE
        || type == Character.UNASSIGNED) {
      return false;
    }
    return Character.isLetter(cp) || type == Character.DECIMAL_DIGIT_NUMBER;
  }

  static String sanitizeForLog(String value) {
    if (value == null) {
      return null;
    }
    StringBuilder out = new StringBuilder(value.length());
    for (int i = 0; i < value.length(); ) {
      int cp = value.codePointAt(i);
      if (Character.isISOControl(cp) || Character.getType(cp) == Character.FORMAT) {
        out.append(String.format("\\u%04X", cp));
      } else {
        out.appendCodePoint(cp);
      }
      i += Character.charCount(cp);
    }
    return out.toString();
  }

  private static boolean isCreatableBaseClass(
      GameHandler game, int classType, String classCode) {
    if (classCode == null || classCode.isBlank() || "UNKNOWN".equals(classCode)) {
      return false;
    }
    String sql =
        "SELECT 1 FROM ClassInfo WHERE CAST(ClassType AS INTEGER) = ? AND Id = ?"
            + " AND lower(trim(COALESCE(IsCreateableClass, ''))) IN ('true', '1') LIMIT 1";
    try (var connection = game.ctx.database().open();
        var query = connection.prepareStatement(sql)) {
      query.setInt(1, classType);
      query.setString(2, classCode);
      try (var rows = query.executeQuery()) {
        return rows.next();
      }
    } catch (Exception failure) {
      log.warn(
          "[Game]   创建被拒：校验 ClassInfo 可创建职业失败 ClassType={} ({}): {}",
          classType,
          classCode,
          failure.toString());
      return false;
    }
  }

  static void onDeletePlayer(GameHandler game, Session clientSession, Packet packet) {
    if (GameHandler.rejectIfSecondPasswordRequired(
        game, clientSession, OpcodeCatalog.OP_DELETE_PLAYER, packet)) {
      return;
    }
    String currentAccount = clientSession.account();
    String leadingWString = PlayerManagement.readLeadingWString(packet.body());
    log.info(
        "[Game] \u2605DeletePlayer \u8d26\u53f7='{}' \u89d2\u8272\u540d='{}' body={}",
        new Object[] {
          currentAccount,
          leadingWString,
          Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 80))
        });
    CharacterDao.Character currentCharacter =
        leadingWString != null && !leadingWString.isBlank()
            ? game.ctx.characters().findByName(currentAccount, leadingWString)
            : null;
    if (currentCharacter == null) {
      log.warn("[Game]   删除失败：角色不存在或解析不出名字");
      replyDelete(game, clientSession, false, (CharacterDao.Character) null);
      return;
    }
    if (clientSession.characterId() > 0 && clientSession.characterId() != currentCharacter.id()) {
      log.warn(
          "[Game]   删除失败：会话已绑定其他活跃角色 activeCharacterId={} targetId={} target='{}' account='{}'",
          clientSession.characterId(),
          currentCharacter.id(),
          leadingWString,
          currentAccount);
      replyDelete(game, clientSession, false, (CharacterDao.Character) null);
      return;
    }
    if (game.ctx.characters().isDeleteExpiredById(currentCharacter.id())) {
      log.warn(
          "[Game]   删除失败：角色 '{}'（账号={}）已超过删除冷静期",
          leadingWString,
          currentAccount);
      replyDelete(game, clientSession, false, (CharacterDao.Character) null);
      return;
    }
    boolean isDeletePending =
        game.ctx.characters().isDeletePendingById(currentCharacter.id());
    boolean enabled =
        isDeletePending || game.ctx.characters().markDeletedById(currentCharacter.id());
    if (enabled) {
      log.info(
          "[Game] \u2714 \u89d2\u8272 '{}' {}",
          leadingWString,
          isDeletePending
              ? "已在删除冷静期内（幂等，不刷新截止时刻）"
              : "\u8fdb\u5165\u5220\u9664\u51b7\u9759\u671f 72h");
    } else {
      log.warn(
          "[Game]   删除被拒：角色 '{}'（账号={}）存在在途托管或未满足软删条件",
          leadingWString,
          currentAccount);
    }
    replyDelete(game, clientSession, enabled, currentCharacter);
    if (enabled) {
      cleanupDeletedCharacterSessions(game, clientSession, currentAccount, currentCharacter.id());
      SessionGatewayRouter.pushRoleList(game, clientSession, currentAccount);
    }
  }

  private static void cleanupDeletedCharacterSessions(
      GameHandler game, Session clientSession, String currentAccount, long deletedCharacterId) {
    if (clientSession.characterId() == deletedCharacterId) {
      SessionGatewayRouter.unbindActiveCharacter(game, clientSession);
    }
    String accountKey = SessionManager.accountKey(currentAccount);
    for (Session other : game.ctx.sessions().all()) {
      if (other != clientSession
          && !accountKey.isEmpty()
          && accountKey.equals(SessionManager.accountKey(other.account()))
          && other.characterId() == deletedCharacterId) {
        evictDeletedCharacterSession(game, other, deletedCharacterId);
      }
    }
  }

  private static void evictDeletedCharacterSession(
      GameHandler game, Session other, long deletedCharacterId) {
    other.revoke();
    Runnable evict =
        () -> {
          if (other.characterId() == deletedCharacterId) {
            SessionGatewayRouter.unbindActiveCharacter(game, other);
          }
          GameHandler.closeChannelQuietly(other);
        };
    var channel = other.channel();
    if (channel == null || !channel.isRegistered() || channel.eventLoop() == null) {
      evict.run();
      return;
    }
    var loop = channel.eventLoop();
    if (loop.inEventLoop()) {
      evict.run();
      return;
    }
    try {
      loop.execute(evict);
    } catch (java.util.concurrent.RejectedExecutionException closing) {
      evict.run();
    }
  }

  static void replyDelete(GameHandler game,
      Session clientSession, boolean enabled, CharacterDao.Character inputCharacter) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(32);
    writeU32(payloadStream, enabled ? 0 : 1);
    payloadStream.writeBytes(
        new PacketWriter()
            .fieldTag("BlockExpiration")
            .fieldTag("Apple::DateTime")
            .u64(0L)
            .toByteArray());
    if (enabled && inputCharacter != null && inputCharacter.name() != null) {
      payloadStream.writeBytes(RoleListBuilder.wstr(inputCharacter.name()));
    }

    byte[] toByteArray = payloadStream.toByteArray();
    game.ctx.sendPacket(clientSession, new Packet(43570, toByteArray));
    log.info(
        "[Game]   \u4e0b\u53d1 DeletePlayer \u5e94\u7b54 result={} op=0xAA32 bodyLen={}",
        enabled ? "OK" : "NG",
        toByteArray.length);
  }

  static void onRestorePlayer(GameHandler game, Session clientSession, Packet packet) {
    if (GameHandler.rejectIfSecondPasswordRequired(
        game, clientSession, OpcodeCatalog.OP_RESTORE_PLAYER, packet)) {
      return;
    }
    String currentAccount = clientSession.account();
    String leadingWString = PlayerManagement.readLeadingWString(packet.body());
    if (clientSession.characterId() > 0) {
      log.warn(
          "[Game]   撤销失败：会话已绑定活跃角色 characterId={} account='{}' target='{}'",
          clientSession.characterId(),
          currentAccount,
          leadingWString);
      replyRestore(game, clientSession, false, leadingWString);
      return;
    }
    log.info(
        "[Game] \u2605RestorePlayer(\u64a4\u9500\u5220\u9664) \u8d26\u53f7='{}'"
            + " \u89d2\u8272\u540d='{}'",
        currentAccount,
        leadingWString);
    if (leadingWString == null || leadingWString.isBlank()) {
      log.warn("[Game]   \u64a4\u9500\u5931\u8d25\uff1a\u89d2\u8272\u4e0d\u5b58\u5728");
      replyRestore(game, clientSession, false, leadingWString);
      return;
    }
    CharacterDao.Character pendingCharacter =
        game.ctx.characters().findPendingDeletedByLoginAndName(currentAccount, leadingWString);
    if (pendingCharacter == null) {
      handleRestoreWithoutPending(game, clientSession, currentAccount, leadingWString);
      return;
    }
    if (game.ctx.characters().isDeleteExpiredById(pendingCharacter.id())) {
      log.warn(
          "[Game]   撤销失败：角色 '{}'（账号={}）已超过删除冷静期",
          leadingWString,
          currentAccount);
      replyRestore(game, clientSession, false, leadingWString);
      return;
    }
    if (!game.ctx.characters().isDeletePendingById(pendingCharacter.id())) {
      log.info(
          "[Game] \u2714 \u64a4\u9500\u5220\u9664 '{}' \uff08\u672c\u5c31\u4e0d\u5728\u51b7\u9759\u671f\uff0c\u5e42\u7b49 OK\uff09",
          leadingWString);
      replyRestore(game, clientSession, true, leadingWString);
      SessionGatewayRouter.pushRoleList(game, clientSession, currentAccount);
      return;
    }
    boolean restored = game.ctx.characters().restoreById(pendingCharacter.id());
    if (!restored) {
      log.warn(
          "[Game]   撤销失败：角色 '{}'（账号={}）已超过删除冷静期或角色名已被占用",
          leadingWString,
          currentAccount);
      replyRestore(game, clientSession, false, leadingWString);
      return;
    }
    log.info("[Game] \u2714 \u64a4\u9500\u5220\u9664 '{}' \u6210\u529f\uff0c\u89d2\u8272\u6062\u590d\u6b63\u5e38", leadingWString);
    replyRestore(game, clientSession, true, leadingWString);
    SessionGatewayRouter.pushRoleList(game, clientSession, currentAccount);
  }

  private static void handleRestoreWithoutPending(
      GameHandler game, Session clientSession, String currentAccount, String characterName) {
    CharacterDao.Character activeCharacter =
        game.ctx.characters().findByName(currentAccount, characterName);
    if (activeCharacter == null) {
      log.warn("[Game]   \u64a4\u9500\u5931\u8d25\uff1a\u89d2\u8272\u4e0d\u5b58\u5728");
      replyRestore(game, clientSession, false, characterName);
      return;
    }
    log.info(
        "[Game] \u2714 \u64a4\u9500\u5220\u9664 '{}' \uff08\u672c\u5c31\u4e0d\u5728\u51b7\u9759\u671f\uff0c\u5e42\u7b49 OK\uff09",
        characterName);
    replyRestore(game, clientSession, true, characterName);
    SessionGatewayRouter.pushRoleList(game, clientSession, currentAccount);
  }

  static void replyRestore(GameHandler game, Session clientSession, boolean enabled, String characterName) {
    ByteArrayOutputStream payloadStream = new ByteArrayOutputStream(32);
    writeU32(payloadStream, enabled ? 0 : 1);
    payloadStream.writeBytes(RoleListBuilder.wstr(characterName == null ? "" : characterName));
    byte[] toByteArray = payloadStream.toByteArray();
    game.ctx.sendPacket(clientSession, new Packet(11629, toByteArray));
    log.info(
        "[Game]   \u4e0b\u53d1 RestorePlayer \u5e94\u7b54 result={} op=0x2D6D bodyLen={}",
        enabled ? "OK" : "NG",
        toByteArray.length);
  }

  static void writeU32(ByteArrayOutputStream payloadStream, int offset) {
    payloadStream.write(offset & 0xFF);
    payloadStream.write(offset >>> 8 & 0xFF);
    payloadStream.write(offset >>> 16 & 0xFF);
    payloadStream.write(offset >>> 24 & 0xFF);
  }
}
