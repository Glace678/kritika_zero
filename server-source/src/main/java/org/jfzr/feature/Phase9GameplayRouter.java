package org.jfzr.feature;

import java.time.Clock;
import java.util.Set;
import org.jfzr.game.GameContext;
import org.jfzr.physics.ServerPhysicsWorld;
import org.jfzr.protocol.*;
import org.jfzr.session.Session;

/**
 * Opt-in local service. Parse and validate the entire typed C2S message before beginning any mutation.
 */
public final class Phase9GameplayRouter {
    private static final Set<Integer> SUPPORTED = Set.of(
        0x12A6,0xE990,0x1259,0xE6AA,0x389B,0x5A69,0x1893,0x402B,0xCB98,0x848B,0x4C03,0xC84E);
    private static final boolean SAMPLE=Boolean.getBoolean("jfzr.p9.dispatchTiming");
    private static final org.slf4j.Logger LOG=org.slf4j.LoggerFactory.getLogger(Phase9GameplayRouter.class);
    private Phase9GameplayRouter() {}

    public static boolean handle(GameContext ctx, Session s, Packet p) {
        return handle(ctx,s,p,null);
    }
    public static boolean handle(GameContext ctx, Session s, Packet p,org.jfzr.admin.SqliteWriteBatchEngine lane) {
        if (!Boolean.getBoolean("jfzr.p9.endgame") || !Phase9Wire.supports(p.opcode())
                || !ctx.database().solo().enabled()) return false;
        if (!WearSync.selected(ctx,s)) return true;
        try {
            var game=new Phase9Endgame(ctx.database(),s.characterId(),ctx.config().resourceRoot(),Clock.systemUTC(),lane);
            var world=s.stageRoom()==null ? null : s.stageRoom().combat().physics();
            long started=System.nanoTime();
            Packet reply=dispatch(game,p,world,s.playerSerial(),started);
            // Disabled by default. Measure decode + business + commit + encode, no identifiers or packet bytes.
            if(SAMPLE)LOG.info("P9_DISPATCH op={} nanos={}",p.opcode(),System.nanoTime()-started);
            if (reply!=null) ctx.sendPacket(s,reply);
        } catch (IllegalArgumentException | IndexOutOfBoundsException malformed) {
            org.slf4j.LoggerFactory.getLogger(Phase9GameplayRouter.class).debug("Rejected P9 opcode {}",p.opcode());
        } catch (Exception internal) {
            org.slf4j.LoggerFactory.getLogger(Phase9GameplayRouter.class).error("P9 transaction failed",internal);
        }
        return true;
    }

    private static Packet result(int op,long... values) {
        PacketWriter w=new PacketWriter();
        for (long v:values) w.u32(v);
        return new Packet(op,w.toByteArray());
    }

    public static Packet dispatch(Phase9Endgame game, Packet p, ServerPhysicsWorld world, int actor, long nanos)
            throws Exception {
        var request=Phase9Wire.decode(p);
        if(SUPPORTED.contains(p.opcode())){
            Packet reply;
            try {
                reply=original(game,p,world,actor,nanos);
            } catch(IllegalArgumentException rejected) {
                Phase9Expansion.observe(game,p.opcode(),false);
                if(p.opcode()==0xE6AA)return null; // No response exists, including on a refused save.
                throw rejected;
            }
            boolean accepted=reply==null || reply.body()[0]==0;
            Phase9Expansion.observe(game,p.opcode(),accepted);
            return reply;
        }
        int status=0,value=0;
        var handler=new Phase9Expansion(game);
        try {
            value=handler.execute(request,world,actor,nanos);
        } catch(IllegalArgumentException rejected){status=1;}
        Phase9Expansion.observe(game,p.opcode(),status==0);
        return Phase9Replies.encode(game,request,actor,status,value,
                status==0?handler.data:new Phase9ResponseData());
    }

    private static Packet original(Phase9Endgame game,Packet p,ServerPhysicsWorld world,int actor,long nanos)
            throws Exception {
        PacketReader r=new PacketReader(NativeRequestEnvelope.payload(p,0,4200));
        switch (p.opcode()) {
            case 0x12A6: {
                String name=QuestCodec.readString(r);
                int enabled=r.u8();
                Phase9Endgame.require(r.remaining()==0 && enabled<=1);
                try {
                    game.bookmark(name,enabled!=0);
                    return bookmark(0,enabled,name);
                } catch (IllegalArgumentException rejected) { return bookmark(1,enabled,name); }
            }
            case 0xE990: {
                String name=QuestCodec.readString(r);
                QuestCodec.readString(r);
                QuestCodec.readString(r);
                QuestCodec.readString(r);
                int tab=(int)r.u32(),slot=(int)r.u32();
                Phase9Endgame.require(r.remaining()==0 && tab>=0 && slot>=0);
                // Server checks the complete collection independently of the proposed replacement and slot.
                try { game.collect(name); return result(0x39E2,0,0,OpcodeHash.hash(name)); }
                catch (IllegalArgumentException rejected) { return result(0x39E2,1,0,OpcodeHash.hash(name)); }
            }
            case 0x1259: case 0xE6AA: case 0x389B: case 0x4C03: case 0xC84E: {
                int param=(int)r.u32();
                Phase9Endgame.require(r.remaining()==0);
                return number(game,p.opcode(),param);
            }
            case 0x848B: {
                String name=QuestCodec.readString(r);
                Phase9Endgame.require(r.remaining()==0);
                try { game.sow(name); return result(0x9EDB,0,0); }
                catch (IllegalArgumentException rejected) { return result(0x9EDB,1,0); }
            }
            default: {
                Phase9Endgame.require(r.remaining()==0);
                return fish(game,p.opcode(),world,actor,nanos);
            }
        }
    }

    private static Packet bookmark(int status,int enabled,String id) {
        return new Packet(0x16D2,new PacketWriter().u32(status).u8(enabled).u32(OpcodeHash.hash(id)).toByteArray());
    }

    private static Packet number(Phase9Endgame game,int opcode,int v) throws Exception {
        try {
            switch (opcode) {
                case 0x1259: game.unlock(v); return result(0xA342,0,v);
                case 0xE6AA: game.save(v); return null;
                case 0x389B: return result(0xAE3A,0,v,game.enhance(v));
                case 0x4C03: game.harvest(v); return harvest(0,v);
                case 0xC84E: game.uproot(v); return result(0x4D7B,0,v);
                default: throw new IllegalArgumentException();
            }
        } catch (IllegalArgumentException rejected) {
            return switch (opcode) {
                case 0x1259 -> result(0xA342,1,v);
                case 0x389B -> result(0xAE3A,1,v,0);
                case 0x4C03 -> harvest(1,v);
                case 0xC84E -> result(0x4D7B,1,v);
                default -> throw rejected;
            };
        }
    }

    private static Packet harvest(int status,int slot) {
        return new Packet(0x044B,new PacketWriter().u32(status).u8(0).u32(slot).toByteArray());
    }

    private static Packet fish(Phase9Endgame game,int op,ServerPhysicsWorld world,int actor,long nanos) throws Exception {
        if (op==0x402B || op==0xCB98) {
            game.cancel();
            return result(op==0x402B?0x4F35:0x5D21,0);
        }
        if (op==0x5A69) {
            try { game.prepare(world,actor,nanos); return result(0x99D6,0,3); }
            catch (IllegalArgumentException invalid) { return result(0x99D6,1,0); }
        }
        int gold=0;
        try { gold=game.catchFish(world,actor,nanos); }
        catch (IllegalArgumentException invalid) { /* No reward, well-formed negative result below. */ }
        // Layout is known, field semantics unlabelled in the source schema. No invented item reference.
        return new Packet(0x92AD,new PacketWriter().u32(gold>0?0:1).u32(0).u16(1).u16(0).u8(0).u32(gold).toByteArray());
    }
}
