package org.jfzr.handler.domain;

import java.io.ByteArrayOutputStream;
import java.sql.Connection;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.InventoryCapacityDao;
import org.jfzr.game.GameContext;
import org.jfzr.handler.OpcodeDispatcher;
import org.jfzr.protocol.CreateReplyBuilder;
import org.jfzr.protocol.GameBatch;
import org.jfzr.protocol.InventoryBuilder;
import org.jfzr.protocol.LoginTailFrames;
import org.jfzr.protocol.Packet;
import org.jfzr.protocol.PacketWriter;
import org.jfzr.protocol.PlayerManagement;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.RoleListBuilder;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.session.Session;
import org.jfzr.util.Hex;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 账号频道交接、二级密码、直购商品表、角色列表/创建/删除/恢复/选角与装备热刷新领域处理器。
 */
public final class RoleLifecycleDomainHandler {
  private static final Logger log = LoggerFactory.getLogger(RoleLifecycleDomainHandler.class);
  private static final int OP_SWITCH_CHANNEL = 46725;
  private static final int OP_REQUEST_SWITCH_CHANNEL = 4761;
  private static final int OP_SECOND_PASSWORD = 48859;
  private static final int OP_CASH_PRODUCT_LIST = 30099;
  private static final int OP_LIST_PLAYERS = 58300;
  private static final int OP_CREATE_PLAYER = 52247;
  private static final int OP_DELETE_PLAYER = 14686;
  private static final int OP_RESTORE_PLAYER = 27262;
  private static final int OP_SELECT_PLAYER = 36015;
  private static final int F_CREATE_PLAYER = 1230;
  private static final int F_DELETE_PLAYER = 43570;
  private static final int F_RESTORE_PLAYER = 11629;
  private static final int CREATE_DEFAULT_LEVEL = 1;
  private static final int MAX_VISIBLE_CHARACTERS = 8;

  private final GameContext ctx;
  private final DomainPacketSupport support;
  private final StageSceneIdentityPublisher identityPublisher;
  private final EquipmentWatchSupport equipmentWatch;

  public RoleLifecycleDomainHandler(
      DomainPacketSupport support, StageSceneIdentityPublisher identityPublisher) {
    this.support = Objects.requireNonNull(support, "support");
    this.ctx = support.context();
    this.identityPublisher = Objects.requireNonNull(identityPublisher, "identityPublisher");
    this.equipmentWatch = new EquipmentWatchSupport(support);
  }

  /** 向声明式分发器注册账号与角色生命周期全部路由。 */
  public void registerRoutes(OpcodeDispatcher.Builder builder) {
    builder
        .route(OP_SWITCH_CHANNEL, this::onSwitchChannel)
        .route(OP_REQUEST_SWITCH_CHANNEL, this::onRequestSwitchChannel)
        .route(OP_SECOND_PASSWORD, this::onSecondPassword)
        .route(OP_CASH_PRODUCT_LIST, this::onCashProductList)
        .route(OP_LIST_PLAYERS, this::onListPlayers)
        .route(OP_CREATE_PLAYER, this::onCreatePlayer)
        .route(OP_DELETE_PLAYER, this::onDeletePlayer)
        .route(OP_RESTORE_PLAYER, this::onRestorePlayer)
        .route(OP_SELECT_PLAYER, this::onSelectPlayer);
  }

  private void onSwitchChannel(Session session, Packet packet) {
    log.info("[Game] Accepted channel handoff");
    ServerFrameCatalog catalog = new ServerFrameCatalog(this.ctx);
    for (int index = 1; index <= 5; index++) {
      GameBatch.Frame frame = catalog.frame(session, index);
      if (frame == null) {
        log.warn("[Game]   引导帧 #{} 缺失", index);
      } else {
        this.support.sendCapturedPacket(session, new Packet(frame.opcode(), frame.body()));
      }
    }
    log.info("[Game] 引导帧已下发（含 0xBF8A SwitchChannel 确认）");
    this.support.registerAvailableQuests(session, false);
  }

  private void onRequestSwitchChannel(Session session, Packet packet) {
    String channelId = PlayerManagement.readLeadingWString(packet.body());
    log.info(
        "[Game] ★RequestSwitchChannel(开始游戏) channelId='{}' body={} → 回 0xBF8A 切频道确认",
        channelId,
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 60)));
    GameBatch.Frame frame = new ServerFrameCatalog(this.ctx).frame(session, 4);
    if (frame == null) {
      log.warn("[Game]   引导帧 #4 (0xBF8A) 缺失，无法应答");
      return;
    }
    this.support.sendCapturedPacket(session, new Packet(frame.opcode(), frame.body()));
    log.info("[Game]   已回 0xBF8A SwitchChannel ({}B) —— 客户端应解除 Lock 并进入频道", frame.body().length);
    if (session.enter151Pending()) {
      log.info("[Game]   ★检测到 SDB 就绪（0x1299）⇒ 放行挂账的 #151 JoinVillage");
      this.identityPublisher.sendEnter151IfPending(session);
    }
  }

  private void onSecondPassword(Session session, Packet packet) {
    log.info("[Game] RequestSecondPasswordState → 回 #6 0xEF98");
    GameBatch.Frame frame = new ServerFrameCatalog(this.ctx).frame(session, 6);
    if (frame != null) {
      this.support.sendCapturedPacket(session, new Packet(frame.opcode(), frame.body()));
    }
  }

  private void onCashProductList(Session session, Packet packet) {
    log.info("[Game] RequestDirectPurchaseProductInfoList(0x7593) → 回 0xB775 商品表 + 0xAF3A 账号变更");
    ServerFrameCatalog catalog = new ServerFrameCatalog(this.ctx);
    GameBatch.Frame productFrame = catalog.frame(session, 7);
    if (productFrame == null) {
      log.warn("[Game]   帧库 #7 (0xB775) 缺失，无法应答");
      return;
    }
    this.ctx.sendPacket(session, new Packet(productFrame.opcode(), productFrame.body()));
    log.info("[Game]   已回 0xB775 ({}B)", productFrame.body().length);
    if (!session.vipFrameSent()) {
      session.vipFrameSent(true);
      GameBatch.Frame vipFrame = catalog.frame(session, 156);
      if (vipFrame != null) {
        this.support.sendCapturedPacket(session, new Packet(vipFrame.opcode(), vipFrame.body()));
        log.info("[Game]   已回 0xAF3A OnAccountChangeInfos ({}B) —— VIP/账号变更", vipFrame.body().length);
      } else {
        log.warn("[Game]   帧库 #156 (0xAF3A) 缺失");
      }
    }
  }

  private void onListPlayers(Session session, Packet packet) {
    session.characterId(-1);
    session.equipmentSnapshot(null);
    session.equipmentPublishedRevision(null);
    session.actorStatusPublishedRevision(null);
    session.actorStatusValues(Map.of());
    session.identityFrameSent(false);
    String account = session.account();
    log.info(
        "[Game] ★ListPlayers 收到 account='{}' body={} → 本地构造角色列表",
        account,
        Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 40)));
    this.pushRoleList(session, account);
  }

  private void pushRoleList(Session session, String account) {
    session.equipmentListRevisions().clear();
    List<CharacterDao.Character> allChars = account.isEmpty() ? List.of() : this.ctx.characters().listByLogin(account);
    List<CharacterDao.Character> visibleChars =
        allChars.stream().filter(ch -> !this.ctx.characters().isDeleteExpired(account, ch.name())).toList();
    log.info("[Game] 库中角色 {} 个: {}", visibleChars.size(), visibleChars.stream().map(CharacterDao.Character::name).toList());
    int maxLimit = Integer.getInteger("jfzr.roleListMax", 0);
    if (maxLimit > 0 && visibleChars.size() > maxLimit) {
      log.info("[Game]   ★角色列表按 jfzr.roleListMax={} 截断：{} → {}", maxLimit, visibleChars.size(), maxLimit);
      visibleChars = visibleChars.stream().limit(maxLimit).toList();
    }

    ServerFrameCatalog catalog = new ServerFrameCatalog(this.ctx);
    for (int index = 8; index <= 12; index++) {
      GameBatch.Frame frame = catalog.frame(session, index);
      if (frame != null) {
        this.support.sendCapturedPacket(session, new Packet(frame.opcode(), frame.body()));
      }
    }

    GameBatch.Frame accountFrame = catalog.frame(session, 13);
    if (accountFrame != null) {
      this.support.sendCapturedPacket(session, new Packet(accountFrame.opcode(), RoleListBuilder.wstr(account)));
    }

    RoleBusinessFrames roleFrames = new RoleBusinessFrames(this.ctx);
    for (CharacterDao.Character character : visibleChars) {
      RoleBusinessFrames.Snapshot snap = roleFrames.listSnapshot(account, character, true);
      session.equipmentSnapshot(snap.equipment());
      List<Packet> five = roleFrames.listFive(snap);
      for (int opcode : new int[] {15240, 15724, 56648, 16326, 48117}) {
        Packet match = five.stream().filter(p -> p.opcode() == opcode).findFirst().orElseThrow();
        this.ctx.sendPacket(session, match);
      }
      session.equipmentListRevisions().put(character.id(), snap.equipment().revision());
    }

    for (int index = 29; index <= 30; index++) {
      GameBatch.Frame frame = catalog.frame(session, index);
      if (frame != null) {
        this.support.sendCapturedPacket(session, new Packet(frame.opcode(), frame.body()));
      }
    }

    log.info("[Game] 角色列表本地构造完成（角色 {} 个）", visibleChars.size());
    List<LoginTailFrames.Item> tailItems = LoginTailFrames.build(this.ctx, session);
    for (LoginTailFrames.Item item : tailItems) {
      this.support.sendCapturedPacket(session, new Packet(item.opcode(), item.body()));
    }
    log.info("[Game] business login tail sent: {}", tailItems.size());
    CharacterDao.Character activeChar = this.support.charOf(session);
    session.equipmentSnapshot(activeChar == null ? null : this.ctx.equipment().snapshot(activeChar.id()));
    this.equipmentWatch.startEquipmentWatch(session);
  }

  private void onCreatePlayer(Session session, Packet packet) {
    String account = session.account();
    byte[] body = packet.body();
    String name = PlayerManagement.readLeadingWString(body);
    int classType = PlayerManagement.parseClassType(body, name);
    int gender = PlayerManagement.parsePlayerGender(body, name);
    int[] appearance = PlayerManagement.parseAppearance(body, name);
    int[] colors = PlayerManagement.parseAppearanceColors(body, name);
    PlayerManagement.Customizing customizing = PlayerManagement.parseCustomizing(body, name);
    if (customizing == null) {
      this.ctx.sendPacket(session, new Packet(F_CREATE_PLAYER, CreateReplyBuilder.buildNg(6)));
      return;
    }
    String classCode = classType > 0 ? this.ctx.classCodeOf(classType) : null;
    log.info(
        "[Game] ★CreatePlayer 账号='{}' 角色名='{}' ClassType={} ({}) 性别={} bodyLen={} body={}",
        account, name, classType, classCode,
        gender == 1 ? "男" : (gender == 2 ? "女" : "?"),
        body.length, Hex.toHex(body, 0, Math.min(body.length, 96)));
    if (appearance != null) {
      log.info("[Game]   外观部件 hash={}", Arrays.toString(appearance));
    }
    if (colors != null) {
      log.info("[Game]   配色(c1,c2)={}", Arrays.toString(colors));
    }
    if (name == null || name.isBlank()) {
      log.warn("[Game]   创建被拒：请求里解析不出角色名");
      this.ctx.sendPacket(session, new Packet(F_CREATE_PLAYER, CreateReplyBuilder.buildNg(6)));
      return;
    }
    if (this.ctx.characters().nameExists(account, name)) {
      log.warn("[Game]   创建被拒：角色名 '{}' 已存在", name);
      this.ctx.sendPacket(session, new Packet(F_CREATE_PLAYER, CreateReplyBuilder.buildNg(6)));
      return;
    }
    if (this.ctx.characters().countVisible(account) >= MAX_VISIBLE_CHARACTERS) {
      log.warn("[Game]   创建被拒：角色数已达上限 {}", MAX_VISIBLE_CHARACTERS);
      this.ctx.sendPacket(session, new Packet(F_CREATE_PLAYER, CreateReplyBuilder.buildNg(6)));
      return;
    }
    if (classType <= 0) {
      log.warn("[Game]   创建被拒：ClassType 解析失败");
      this.ctx.sendPacket(session, new Packet(F_CREATE_PLAYER, CreateReplyBuilder.buildNg(6)));
      return;
    }
    int freeSlot = this.ctx.characters().nextFreeSlot(account);
    if (freeSlot < 0) {
      log.warn("[Game]   创建被拒：无空闲槽位");
      this.ctx.sendPacket(session, new Packet(F_CREATE_PLAYER, CreateReplyBuilder.buildNg(6)));
      return;
    }
    CharacterDao.Character created =
        this.ctx.characters().create(account, freeSlot, name, classType, CREATE_DEFAULT_LEVEL, appearance, colors);
    if (created == null) {
      log.error("[Game]   创建落库失败：账号='{}' 角色名='{}'", account, name);
      this.ctx.sendPacket(session, new Packet(F_CREATE_PLAYER, CreateReplyBuilder.buildNg(6)));
      return;
    }
    if (gender > 0) {
      this.ctx.characters().updateGender(created.id(), gender);
    }
    this.ctx.equipment().ensureDefaults(created.id(), classType);
    this.ctx.classSkills().ensureInitialSkills(created.id(), classCode);
    new RoleBusinessFrames(this.ctx).saveCustomizing(created.id(), customizing);
    byte[] reply = CreateReplyBuilder.buildOk(this.ctx, account, created);
    if (reply == null) {
      log.error("[Game]   0x04CE 模板不可用（{}）—— 退化为失败短应答", CreateReplyBuilder.source());
      reply = CreateReplyBuilder.buildNg(6);
    }
    this.ctx.sendPacket(session, new Packet(F_CREATE_PLAYER, reply));
    log.info("[Game] ✔ 角色已创建 slot={} id={} 名字='{}' ClassType={} 等级={} 应答={}B",
        freeSlot, created.id(), name, classType, CREATE_DEFAULT_LEVEL, reply.length);
    this.pushRoleList(session, account);
  }

  private void onDeletePlayer(Session session, Packet packet) {
    String account = session.account();
    String name = PlayerManagement.readLeadingWString(packet.body());
    log.info("[Game] ★DeletePlayer 账号='{}' 角色名='{}' body={}",
        account, name, Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 80)));
    CharacterDao.Character existing = name != null && !name.isBlank() ? this.ctx.characters().findByName(account, name) : null;
    if (existing == null) {
      log.warn("[Game]   删除失败：角色不存在或解析不出名字");
      this.replyDelete(session, false, null);
      return;
    }
    boolean alreadyPending = this.ctx.characters().isDeletePending(account, name);
    boolean ok = alreadyPending || this.ctx.characters().markDeleted(account, name);
    log.info("[Game] ✔ 角色 '{}' {}", name, alreadyPending ? "已在删除冷静期内（幂等）" : "进入删除冷静期 72h");
    this.replyDelete(session, ok, existing);
    if (ok) {
      this.pushRoleList(session, account);
    }
  }

  private void replyDelete(Session session, boolean ok, CharacterDao.Character character) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(32);
    DomainPacketSupport.writeU32(out, ok ? 0 : 1);
    out.writeBytes(new PacketWriter().fieldTag("BlockExpiration").fieldTag("Apple::DateTime").u64(0L).toByteArray());
    if (ok && character != null && character.name() != null) {
      out.writeBytes(RoleListBuilder.wstr(character.name()));
    }
    byte[] body = out.toByteArray();
    this.ctx.sendPacket(session, new Packet(F_DELETE_PLAYER, body));
    log.info("[Game]   下发 DeletePlayer 应答 result={} op=0xAA32 bodyLen={}", ok ? "OK" : "NG", body.length);
  }

  private void onRestorePlayer(Session session, Packet packet) {
    String account = session.account();
    String name = PlayerManagement.readLeadingWString(packet.body());
    log.info("[Game] ★RestorePlayer(撤销删除) 账号='{}' 角色名='{}'", account, name);
    CharacterDao.Character existing = name != null && !name.isBlank() ? this.ctx.characters().findByName(account, name) : null;
    if (existing == null) {
      log.warn("[Game]   撤销失败：角色不存在");
      this.replyRestore(session, false, name);
      return;
    }
    boolean restored = this.ctx.characters().restore(account, name);
    log.info("[Game] ✔ 撤销删除 '{}' {}", name, restored ? "成功，角色恢复正常" : "（本就不在冷静期，幂等 OK）");
    this.replyRestore(session, true, name);
    this.pushRoleList(session, account);
  }

  private void replyRestore(Session session, boolean ok, String name) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(32);
    DomainPacketSupport.writeU32(out, ok ? 0 : 1);
    out.writeBytes(RoleListBuilder.wstr(name == null ? "" : name));
    byte[] body = out.toByteArray();
    this.ctx.sendPacket(session, new Packet(F_RESTORE_PLAYER, body));
    log.info("[Game]   下发 RestorePlayer 应答 result={} op=0x2D6D bodyLen={}", ok ? "OK" : "NG", body.length);
  }

  private void onSelectPlayer(Session session, Packet packet) {
    String roleName = DomainPacketSupport.firstWString(packet.body());
    log.info("[Game] ★SelectPlayer 收到 len={} 角色名='{}' body={}",
        packet.bodyLength(), roleName, Hex.toHex(packet.body(), 0, Math.min(packet.bodyLength(), 80)));
    if (roleName.isEmpty() || session.account().isEmpty()) {
      return;
    }
    CharacterDao.Character character = this.ctx.characters().findByLoginAndName(session.account(), roleName);
    if (character == null) {
      log.warn("[Game] ⚠ 身份未闭环：库中没有角色 name='{}'（账号={}）", roleName, session.account());
      return;
    }
    session.characterId((int) character.id());
    session.characterName(character.name());
    this.ctx.classSkills().ensureInitialSkills(character.id(), this.ctx.classCodeOf(character.classId()));
    session.equipmentSnapshot(this.ctx.equipment().snapshot(character.id()));
    session.equipmentPublishedRevision(null);
    session.actorStatusPublishedRevision(null);
    session.actorStatusValues(Map.of());
    this.equipmentWatch.startEquipmentWatch(session);
    log.info("[Game] ✓ 身份闭环：库中角色 id={} name='{}' classId={} level={}",
        character.id(), character.name(), character.classId(), character.level());

    if (session.characterId() > 0) {
      ServerFrameCatalog catalog = new ServerFrameCatalog(this.ctx).readOnlyBurst(session);
      for (int index = 59; index <= 147; index++) {
        if (index == 146) {
          continue;
        }
        if (index == 62) {
          CharacterDao.Character activeChar = this.ctx.characters().findById((long) session.characterId());
          try (Connection connection = this.ctx.database().open()) {
            for (int tab = 0; tab < 13; tab++) {
              int capacity = InventoryCapacityDao.capacity(connection, activeChar.id(), tab);
              this.ctx.sendPacket(
                  session, new Packet(63012, InventoryBuilder.build(session.account(), activeChar.name(), tab, List.of(), capacity)));
            }
          } catch (Exception ex) {
            throw new IllegalStateException("Unable to snapshot inventory capacities", ex);
          }
        }
        GameBatch.Frame frame = catalog.frame(session, index);
        if (frame != null) {
          this.support.sendCapturedPacket(session, new Packet(frame.opcode(), frame.body()));
        }
      }
      session.pendingInventoryRestore(session.characterId());
      if (session.equipmentSnapshot() != null) {
        session.equipmentPublishedRevision(session.equipmentSnapshot().revision());
      }
    }
  }
}
