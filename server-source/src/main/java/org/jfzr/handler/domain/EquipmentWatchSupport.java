package org.jfzr.handler.domain;

import io.netty.util.concurrent.ScheduledFuture;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import org.jfzr.data.dao.CharacterDao;
import org.jfzr.data.dao.EquipmentSnapshot;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.ActorEquipmentStatusSync;
import org.jfzr.protocol.RoleBusinessFrames;
import org.jfzr.protocol.ServerFrameCatalog;
import org.jfzr.session.Session;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 角色装备快照周期性热变更监听器（负责选角列表与进图后装备及属性同步推送）。
 */
public final class EquipmentWatchSupport {
  private static final Logger log = LoggerFactory.getLogger(EquipmentWatchSupport.class);

  private final GameContext ctx;
  private final DomainPacketSupport support;

  public EquipmentWatchSupport(DomainPacketSupport support) {
    this.support = Objects.requireNonNull(support, "support");
    this.ctx = support.context();
  }

  /** 启动当前会话每秒一次的装备快照变更监听并在断线时自动取消。 */
  public void startEquipmentWatch(Session session) {
    if (session.equipmentWatchStarted()) {
      return;
    }
    session.equipmentWatchStarted(true);
    ScheduledFuture<?> task =
        session
            .channel()
            .eventLoop()
            .scheduleWithFixedDelay(
                () -> {
                  if (!session.channel().isActive() || session.gate().isOpen()) {
                    return;
                  }
                  try {
                    if (session.characterId() <= 0) {
                      this.refreshListEquipment(session);
                      return;
                    }
                    CharacterDao.Character character = this.support.charOf(session);
                    if (character == null) {
                      return;
                    }
                    EquipmentSnapshot latest = this.ctx.equipment().snapshot(character.id());
                    EquipmentSnapshot previous = session.equipmentSnapshot();
                    if (latest.revision().equals(session.equipmentPublishedRevision())) {
                      if (session.identityFrameSent()) {
                        ActorEquipmentStatusSync.publish(this.ctx, session);
                      }
                      return;
                    }
                    session.equipmentSnapshot(latest);
                    try {
                      RoleBusinessFrames roleFrames = new RoleBusinessFrames(this.ctx);
                      RoleBusinessFrames.Snapshot snap =
                          roleFrames.snapshot(session.account(), character, session.villageEntry());
                      this.ctx.sendPacket(session, roleFrames.byOpcode(snap, 48117));
                      this.ctx.sendPacket(session, roleFrames.byOpcode(snap, 56648));
                      if (session.identityFrameSent() && session.playerSerial() != 0) {
                        this.ctx.sendPacket(session, new ServerFrameCatalog(this.ctx).equipment(session, character));
                      }
                      session.equipmentPublishedRevision(latest.revision());
                      log.info("[Equipment] refreshed character={} revision={}", character.id(), latest.revision());
                    } catch (RuntimeException ex) {
                      session.equipmentSnapshot(previous);
                      throw ex;
                    }
                  } catch (RuntimeException ex) {
                    log.error("[Equipment] refresh failed for character {}: {}", session.characterId(), ex.getMessage());
                  }
                },
                1L,
                1L,
                TimeUnit.SECONDS);
    session.channel().closeFuture().addListener(ignored -> task.cancel(false));
  }

  private void refreshListEquipment(Session session) {
    for (CharacterDao.Character character : this.ctx.characters().listByLogin(session.account())) {
      String published = session.equipmentListRevisions().get(character.id());
      if (published == null) {
        continue;
      }
      EquipmentSnapshot latest = this.ctx.equipment().snapshot(character.id());
      if (!published.equals(latest.revision())) {
        session.equipmentSnapshot(latest);
        try {
          RoleBusinessFrames roleFrames = new RoleBusinessFrames(this.ctx);
          RoleBusinessFrames.Snapshot snap = roleFrames.snapshot(session.account(), character, true);
          this.ctx.sendPacket(session, roleFrames.byOpcode(snap, 48117));
          this.ctx.sendPacket(session, roleFrames.byOpcode(snap, 56648));
          session.equipmentListRevisions().put(character.id(), latest.revision());
          log.info("[Equipment] list refreshed character={} revision={}", character.id(), latest.revision());
        } finally {
          session.equipmentSnapshot(null);
        }
      }
    }
  }
}
