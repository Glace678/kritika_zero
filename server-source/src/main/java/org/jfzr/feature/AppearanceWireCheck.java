package org.jfzr.feature;

import java.nio.file.*;
import java.util.*;
import org.jfzr.protocol.*;

/** Tests only: independently consume complete native TCP bodies saved by the loopback client. */
public final class AppearanceWireCheck {
  private static void check(boolean ok,String message){if(!ok)throw new AssertionError(message);}
  @SuppressWarnings("unchecked") private static Map<String,Object> m(Object o){return (Map<String,Object>)o;}
  private static List<?> list(Map<String,Object> m,String key){return (List<?>)m.get(key);}
  private static long integer(Object n){return ((Number)n).longValue();}
  public static void main(String[] args)throws Exception{
    Path dir=Path.of(args[0]);int slot=Integer.parseInt(args[1]),expectedHash=ItemHash.of(args[2]);
    var groups=RolePartialNativeCodec.decode(48117,Files.readAllBytes(dir.resolve("groups.bin"))).values();
    var avatar=m(m(list(m(list(groups,"EquipItems").get(1)),"Value").get(slot)).get("Item"));
    check(integer(avatar.get("ItemHash"))==Integer.toUnsignedLong(expectedHash),"selection item hash");
    var tint=list(avatar,"DyePartColors");check(tint.size()==1&&integer(m(tint.get(0)).get("Key"))==0&&integer(m(tint.get(0)).get("Value"))==1,"persistent native selection dye");
    var pet=m(m(list(m(list(groups,"EquipItems").get(3)),"Value").get(0)).get("Item"));
    check(integer(pet.get("ItemHash"))==Integer.toUnsignedLong(ItemHash.of(args[3])),"selection pet item hash");
    var scene=RoleScenePlayerNativeCodec.decode(Files.readAllBytes(dir.resolve("scene.bin"))).values();
    boolean av=false,pt=false;for(Object e:list(scene,"MinimumEquipRenderInfos")){
      var pair=m(e);var key=m(pair.get("Key"));var v=m(pair.get("Value"));
      if(integer(key.get("Tab"))==1 && integer(key.get("Slot"))==slot){
        check(args[2].equals(v.get("ItemId"))&&integer(v.get("IsVisible"))==1,"scene visible avatar");
        var c=m(list(v,"ChannelColors").get(0));String[] rgba={"R","G","B","A"};
        for(int i=0;i<4;i++)check(Float.compare(((Number)c.get(rgba[i])).floatValue(),Float.parseFloat(args[6+i]))==0,"scene dye "+rgba[i]);av=true;
      }
      if(integer(key.get("Tab"))==3&&integer(key.get("Slot"))==0){check(args[3].equals(v.get("ItemId"))&&args[4].equals(v.get("PetInfoId")),"scene pet definition");pt=true;}
    }
    check(av&&pt,"both native render entries");
    var gd=m(GuildCodec.decode(21060,Files.readAllBytes(dir.resolve("guild.bin"))).values().get("MyGuild"));
    var skills=list(gd,"Skills");check(!skills.isEmpty(),"guild skill list");var sk=m(m(skills.get(0)).get("Value"));
    check(args[5].equals(sk.get("Id"))&&integer(sk.get("Level"))>0&&integer(gd.get("UsedSp"))>0,"guild passive rank and SP");
    System.out.println("AppearanceWireCheck: selection hashes and dye, scene visibility/color/pet, guild native rank and spent SP");
  }
}
