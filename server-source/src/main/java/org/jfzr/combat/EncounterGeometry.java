package org.jfzr.combat;
import java.sql.*;
import java.util.*;
import org.jfzr.data.Database;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/** Verified room-local floor-plane poses. Unknown or stale transforms never earn the back bonus. */
public final class EncounterGeometry {
    public record Pose(double x,double z,double dx,double dz){
        boolean valid(){return Double.isFinite(x+z+dx+dz)&&Math.hypot(dx,dz)>.01;}
    }
    private final Map<Integer,Pose> enemies=new HashMap<>();
    private List<SdbSectorReader.Pop> base;private Pose player;private long tick,accepted;private double credit;
    private double playerHeight=Double.NaN;
    private boolean useVerticalTravel;
    public void useVerticalTravel(boolean enabled){useVerticalTravel=enabled;}
    public void reset(){playerHeight=Double.NaN;enemies.clear();base=null;player=null;tick=0;accepted=0;credit=0;}
    public void npc(int serial,Pose p){if(p.valid())enemies.put(serial,p);}
    public void base(Database db,Session s,int serial,int ordinal){
        if(db==null||ordinal<0)return;
        if(base==null)try(Connection c=db.open()){
            base=SdbSectorReader.popInfos(c,SdbSectorReader.sectorRowId(c,s.currentStage(),s.combatSector()));
        }catch(SQLException e){return;}
        if(ordinal>=base.size())return;
        var info=base.get(ordinal);var xy=SdbSectorReader.parseVec(info.position());var dir=SdbSectorReader.parseVec(info.direction());
        if(xy!=null&&xy.length==2&&dir!=null&&dir.length==3)npc(serial,new Pose(xy[0],xy[1],dir[0],dir[2]));
    }
    public void observe(Session s,Packet packet,long now){
        if(s.villageEntry()||!s.identityFrameSent()||s.playerSerial()==0||!LootPositionCodec.supports(packet.opcode()))return;
        try{
            for(var pt:LootPositionCodec.read(packet.opcode(),packet.body())){
                if(pt.serial()!=s.playerSerial())continue;
                if(player==null){float[] pos=s.scenePosition(),dir=s.sceneDirection();
                    if(pos==null||dir==null)return;player=new Pose(pos[0],pos[2],dir[0],dir[2]);playerHeight=pos[1];credit=100;tick=now;}
                credit=Math.min(600,credit+Math.max(0,now-tick)*1e-9*1200);tick=now;
                double dx=pt.x()-player.x,dz=pt.z()-player.z,n=Math.hypot(dx,dz);double spent=useVerticalTravel ? HitFeedbackValidator.travel(dx,pt.y()-playerHeight,dz) : n;
                if(!Double.isFinite(spent)||spent>credit)continue;
                credit-=spent;playerHeight=pt.y();accepted=now;player=new Pose(pt.x(),pt.z(),n>.5?dx/n:player.dx,n>.5?dz/n:player.dz);
            }
        }catch(IllegalArgumentException ignored){/* no authoritative position update */}
    }
    public org.jfzr.physics.Vec acceptedPosition(long now) {
        return player!=null && accepted==now ? new org.jfzr.physics.Vec(player.x,playerHeight,player.z) : null;
    }
    public boolean behind(int serial,long now){return accepted!=0&&now-accepted<2_000_000_000L&&behind(player,enemies.get(serial));}
    public static boolean behind(Pose a,Pose d){
        return HitFeedbackValidator.behind(a,d,Math.nextDown(600d),-.5);
    }
}
