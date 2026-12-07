package org.jfzr.feature;

import java.sql.*;
import java.util.*;
import org.jfzr.data.dao.*;
import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Local native RESET_SKILLS consumable. The spending journal is authoritative; never mint refund SP from an estimate. */
final class SkillResetSync {
  private SkillResetSync() {}
  private record Result(FeatureDb.InvRow stone,int oldSp,int newSp,Map<String,Integer> levels,Set<Integer> cleared) {}
  private static final String INPUT = """
    SELECT v.id,v.item_row_id,v.item_id,v.stack_count,v.option_choice, d.definition_xml, v.expire_time
    FROM character_inventory v JOIN ItemInfo i ON i.row_id=v.item_row_id AND i.Id=v.item_id
    JOIN inventory_tab_map m ON m.tab_value=v.tab AND m.code=i.InventoryTab
    JOIN consumable_item_definition d ON d.item_id=v.item_id
    WHERE v.character_id=? AND v.tab=? AND v.slot_index=? AND v.equipped=0 AND i.UsableInfo_UseEffect='RESET_SKILLS'
    """;
  static boolean handle(GameContext ctx,Session s,Packet packet){
    if(packet.opcode()!=0xBBC1||s.characterId()<=0)return false;
    ConsumableUseCodec.Request input;
    try { input=ConsumableUseCodec.request(packet.body()); }
    catch(IllegalArgumentException invalid){return false;}
    Result result;
    try(Connection c=ctx.database().open();PreparedStatement p=c.prepareStatement(INPUT)){
      p.setLong(1,s.characterId());p.setInt(2,input.tab());p.setInt(3,input.slot());
      try(ResultSet row=p.executeQuery()){if(!row.next())return false;}
      try(Statement tx=c.createStatement()){
        tx.execute("BEGIN IMMEDIATE");
        try {
          result=reset(c,p,s,input);tx.execute("COMMIT");
        }catch(Exception failure){tx.execute("ROLLBACK");throw failure;}
      }
    }catch(IllegalArgumentException rejected) {
      ctx.sendPacket(s,new Packet(0x3725,ConsumableUseCodec.reply(ctx,s,new ConsumableUseDao.Outcome("INVALID_DATA","",null,0,List.of(),""))));
      return true;
    }catch(Exception e){throw new IllegalStateException("Apply skill reset transaction",e);}
    FeatureDb.InvRow before=result.stone();
    ctx.sendPacket(s,new Packet(60812,ConsumableUseCodec.used(before,before.count()-1)));
    for(var e:result.levels().entrySet())ctx.sendPacket(s,new Packet(6821,ClassPromotionSync.skillLevel(e.getKey(),e.getValue(),s.playerSerial(),0)));
    for(int slot:result.cleared())ctx.sendPacket(s,new Packet(6267,QuickSlotBuilder.build(slot,"SKILL",null)));
    var role=ctx.characters().findById(s.characterId());
    ctx.sendRaw(s,new Packet(9317,ProgressionSync.playerInfo(role.name(),2,result.newSp(),result.oldSp(),0)));
    ctx.sendPacket(s,new Packet(0xFE35,new PacketWriter().u32(0).u32(0).u32(Integer.toUnsignedLong(s.playerSerial())).toByteArray()));
    byte[] response=ConsumableUseCodec.reply(ctx,s,new ConsumableUseDao.Outcome("OK","RESET_SKILLS",before,before.count()-1,List.of(),""));
    // The common item serializer owns the variable-length item. Verify the fixed zero-reward suffix prior to setting the effect.
    byte[] tail=new PacketWriter().fieldTag("UseItemOutputItems").fieldTag("array").u32(0).fieldTag("RecoveredFatigues")
         .fieldTag("associative_array").u32(0).fieldTag("BlockExpiration").u16(30425).u64(0).toByteArray();
    int pos=response.length-tail.length-4;
    if(pos<0 || !Arrays.equals(tail,0,tail.length,response,pos+4,response.length))
      throw new IllegalStateException("UseItem envelope does not match RESET_SKILLS layout");
    response[pos]=5;ctx.sendPacket(s,new Packet(0x3725,response));return true;
  }
  private static Result reset(Connection c,PreparedStatement query,Session s,ConsumableUseCodec.Request in)throws Exception{
    long cid=s.characterId();FeatureDb.InvRow stone;
    if(s.combatPlayerHp()==0 || in.slot()<0 || in.slot()>=InventoryCapacityDao.capacity(c,cid,in.tab()))throw new IllegalArgumentException("Invalid slot or actor");
    try(ResultSet rs=query.executeQuery()){
      if(!rs.next()||rs.getInt(4)<1)throw new IllegalArgumentException("Reset stone unavailable");
      stone=new FeatureDb.InvRow(rs.getLong(1),in.slot(),in.tab(),rs.getLong(2),rs.getString(3),rs.getInt(4),false,rs.getString(5));
      var use=QuestRulesDao.parse(rs.getString(6)).child("UsableInfo");
      if(!"RESET_SKILLS".equals(use.value("UseEffect")) || !use.child("Params").pairs().isEmpty() ||
         !use.child("PlayerInfoStates").empty() || !use.child("DailyUseCountLimit").empty() ||
         !(use.value("CooldownCategory").isBlank()||use.value("CooldownCategory").equals("NONE")) ||
         (s.villageEntry()&&"false".equalsIgnoreCase(use.value("CanUseInVillage"))) ||
         !use.value("LimitLevel").replace(" ","").matches("(\\(0,0\\))?") ||
         (rs.getString(7)!=null&&!rs.getString(7).isBlank()&&!Set.of("0","1900-01-01 00:00:00").contains(rs.getString(7))))
        throw new IllegalArgumentException("Unverified conditional reset item");
    }
    int before=CharacterProgressionDao.state(c,cid).skillPoints(),refund=0;long high=0;
    Map<String,Integer> levels=new LinkedHashMap<>(),previous=new HashMap<>();Set<Integer> cleared=new LinkedHashSet<>();
    try(PreparedStatement p=c.prepareStatement("""
      SELECT id,skill_id,old_level,new_level,sp_cost FROM character_skill_spending WHERE character_id=?
      AND id>coalesce((SELECT last_id FROM character_skill_reset_mark WHERE character_id=?),0) ORDER BY id
      """)){
      p.setLong(1,cid);p.setLong(2,cid);
      try(ResultSet r=p.executeQuery()){while(r.next()){
        high=r.getLong(1);String id=r.getString(2);int old=r.getInt(3),next=r.getInt(4),spent=r.getInt(5);
        if(old<0||next<=old||spent<0||previous.getOrDefault(id,old)!=old)throw new IllegalArgumentException("Ambiguous spending history");
        levels.putIfAbsent(id,old);previous.put(id,next);refund=Math.addExact(refund,spent);
      }}
    }
    if(levels.isEmpty())throw new IllegalArgumentException("No purchased levels to reset");
    for(var e:levels.entrySet()){
      String id=e.getKey();int base=e.getValue();Integer slot;
      try(PreparedStatement p=c.prepareStatement("SELECT level,slot_order FROM character_skill WHERE character_id=? AND skill_id=?")){
        p.setLong(1,cid);p.setString(2,id);
        try(ResultSet r=p.executeQuery()){if(!r.next()||r.getInt(1)!=previous.get(id))throw new IllegalArgumentException("Skill changed outside paid history");
          int n=r.getInt(2);slot=r.wasNull()?null:n;}
      }
      try(PreparedStatement p=c.prepareStatement(base>0?"UPDATE character_skill SET level=?,updated_at=CURRENT_TIMESTAMP WHERE character_id=? AND skill_id=?":
            "DELETE FROM character_skill WHERE character_id=? AND skill_id=?")){
        int i=0;if(base>0)p.setInt(++i,base);p.setLong(++i,cid);p.setString(++i,id);
        if(p.executeUpdate()!=1)throw new SQLException("Skill changed during reset");
      }
      if(base==0&&slot!=null)cleared.add(slot);
    }
    SkillGrowthDao.synchronize(c,cid);
    for(var e:levels.entrySet())try(PreparedStatement p=c.prepareStatement("SELECT level FROM character_skill WHERE character_id=? AND skill_id=?")){
      p.setLong(1,cid);p.setString(2,e.getKey());try(ResultSet r=p.executeQuery()){e.setValue(r.next()?r.getInt(1):0);}
    }
    int after=Math.addExact(before,refund);
    try(PreparedStatement p=c.prepareStatement("UPDATE character_progression SET skill_points=? WHERE character_id=?")){
      p.setInt(1,after);p.setLong(2,cid);if(p.executeUpdate()!=1)throw new SQLException("Missing progression row");
    }
    try(PreparedStatement p=c.prepareStatement("INSERT INTO character_skill_reset_mark(character_id,last_id) VALUES(?,?) ON CONFLICT(character_id) DO UPDATE SET last_id=excluded.last_id")){
      p.setLong(1,cid);p.setLong(2,high);p.executeUpdate();
    }
    try(PreparedStatement p=c.prepareStatement(stone.count()==1?"DELETE FROM character_inventory WHERE id=? AND character_id=? AND stack_count=?":
        "UPDATE character_inventory SET stack_count=stack_count-1 WHERE id=? AND character_id=? AND stack_count=?")){
      p.setLong(1,stone.id());p.setLong(2,cid);p.setInt(3,stone.count());if(p.executeUpdate()!=1)throw new SQLException("Reset stone changed during transaction");
    }
    return new Result(stone,before,after,levels,cleared);
  }
}
