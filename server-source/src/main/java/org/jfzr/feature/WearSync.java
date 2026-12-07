package org.jfzr.feature;

import org.jfzr.game.GameContext;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Publish the same typed selection frames as relog, never a fabricated BASIC-slot delta. */
public final class WearSync {
  private WearSync(){}
  public static boolean selected(GameContext c,Session s){
    if(s.characterId()<=0||s.account()==null)return false;
    var ch=c.characters().findById(s.characterId());
    if(ch==null)return false;var owned=c.characters().findByName(s.account(),ch.name());
    return owned!=null&&owned.id()==ch.id();
  }
  public static void publish(GameContext c,Session s){
    if(!selected(c,s))throw new IllegalArgumentException("No owned character");
    var ch=c.characters().findById(s.characterId());var roles=new RoleBusinessFrames(c);var snap=roles.snapshot(s.account(),ch,s.villageEntry());
    s.equipmentSnapshot(snap.equipment());for(int op:new int[]{56648,48117,16326})c.sendPacket(s,roles.byOpcode(snap,op));
    ActorEquipmentStatusSync.publish(c,s);
  }
}
