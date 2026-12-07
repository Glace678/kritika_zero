package org.jfzr.game;
import org.jfzr.data.dao.ReviveDao;
import org.jfzr.data.dao.ConsumableUseDao$Resources;
import org.jfzr.feature.GoldSender;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

public final class ReviveSync {
  public static void handle(GameContext ctx,Session s,byte[] bytes) {
    var request=ReviveCodec.read(bytes);
    if(request==null||s.characterId()<=0||s.villageEntry()||s.dungeonRunId()==null||s.playerSerial()==0||s.combatPlayerHp()!=0)return;
    var role=ctx.characters().findById(s.characterId());
    if(role==null||!role.name().equals(request.target())||request.worldBoss())return;
    var resources=ConsumableResourceSync.current(ctx,s);
    if(resources==null||!Double.isFinite(resources.maxHp())||resources.maxHp()<=0||!Double.isFinite(resources.maxMp())||resources.maxMp()<0)return;
    var receipt=new ReviveDao(ctx.database()).claim(s.characterId(),s.dungeonRunId(),s.stageRoom().metrics().deathCount());
    if(!receipt.allowed()){
      ctx.sendPacket(s,new Packet(3695,RoleListBuilder.wstr("当前没有可用的复活次数或复活石。")));return;
    }
    long remaining=(long)receipt.freeLeft()+receipt.daily()+receipt.owned();
    ctx.sendRaw(s,new Packet(ReviveCodec.RESULT,ReviveCodec.success(role.name(),role.name(),(int)Math.min(Integer.MAX_VALUE,remaining))));
    ConsumableResourceSync.publish(ctx,s,new ConsumableUseDao$Resources(resources.maxHp(),resources.maxMp(),resources.maxHp(),resources.maxMp()));
    GoldSender.sendField(ctx,s,6,receipt.daily());GoldSender.sendField(ctx,s,7,receipt.owned());
  }
  private ReviveSync(){}
}
