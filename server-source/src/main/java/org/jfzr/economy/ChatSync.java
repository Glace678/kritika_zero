package org.jfzr.economy;

import java.time.Duration;
import java.util.*;
import org.jfzr.game.GameContext;
import org.jfzr.session.Session;
import org.jfzr.session.Stage;

/** Scope and flood control for ordinary chat. No global, cross-room, whisper or impersonation path. */
public final class ChatSync {
    public interface Delivery {void send(Session peer,String senderName,String safePlainText);}
    private record ScopeKey(boolean town,String area,Object room){}
    private static final long WINDOW=Duration.ofSeconds(5).toNanos();
    private static final Map<GameContext,Map<Integer,ArrayDeque<Long>>> BUCKETS=new WeakHashMap<>();
    static ScopeKey scope(Session s){
        if(s==null||s.stage()!=Stage.GAME||s.playerSerial()==0||s.account().isEmpty()||s.characterId()<=0||s.currentStage()==null||s.currentStage().isBlank()||!s.channel().isActive())return null;
        return s.villageEntry()?new ScopeKey(true,s.currentStage(),null):new ScopeKey(false,s.currentStage(),s.stageRoom());
    }
    public static String plain(String text){
        if(text==null||text.length()>480)throw new IllegalArgumentException("Chat is too long");
        String value=text.strip();int n=value.codePointCount(0,value.length());
        if(n==0||n>120||value.codePoints().anyMatch(c->Character.isISOControl(c)||Character.getType(c)==Character.FORMAT||Character.getType(c)==Character.SURROGATE||c==0x2028||c==0x2029))throw new IllegalArgumentException("Invalid chat text");
        // A GFx rich-text receiver must never interpret player-provided markup.
        return value.replace("&","&amp;").replace("<","&lt;").replace(">","&gt;");
    }
    private static synchronized boolean allow(GameContext ctx,int role,long now){
        var map=BUCKETS.computeIfAbsent(ctx,k->new HashMap<>());var q=map.get(role);
        if(q==null){if(map.size()>=512)map.values().removeIf(a->a.isEmpty()||now-a.peekLast()>=WINDOW);if(map.size()>=512)return false;q=new ArrayDeque<>();map.put(role,q);}
        while(!q.isEmpty()&&now-q.peekFirst()>=WINDOW)q.removeFirst();if(q.size()>=4)return false;q.addLast(now);return true;
    }
    public static int broadcast(GameContext ctx,Session sender,String raw,Delivery out){
        Objects.requireNonNull(out);ScopeKey expected=scope(sender);if(expected==null)return 0;
        String message=plain(raw);int owner=sender.characterId();if(!allow(ctx,owner,System.nanoTime()))return 0;
        var selected=ctx.characters().findById(owner);
        var role=selected==null?null:ctx.characters().findByLoginAndName(sender.account(),selected.name());
        if(role==null||role.id()!=owner)return 0;
        String display=plain(role.name());int scheduled=0;
        for(var peer:ctx.sessions().byStage(Stage.GAME)){
            if(!expected.equals(scope(peer)))continue;
            int recipient=peer.characterId();scheduled++;
            Runnable deliver=()->{if(sender.characterId()==owner&&peer.characterId()==recipient&&expected.equals(scope(sender))&&expected.equals(scope(peer)))out.send(peer,display,message);};
            if(peer.channel().eventLoop().inEventLoop())deliver.run();else peer.channel().eventLoop().execute(deliver);
        }
        return scheduled;
    }
    private ChatSync(){}
}
