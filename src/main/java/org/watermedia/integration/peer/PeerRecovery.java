package org.watermedia.integration.peer;
import java.util.WeakHashMap;
import java.util.concurrent.TimeUnit;
import org.watermedia.api.player.MediaPlayer;
/** Watch actual progress, including a frozen clock with full queues and paused seeks. */
public final class PeerRecovery {
    private record Sample(long pos,long since){}
    private static final WeakHashMap<MediaPlayer,Sample> WATCH=new WeakHashMap<>();
    private static final long LIMIT=TimeUnit.SECONDS.toNanos(8);
    private PeerRecovery(){}
    public static boolean remote(MediaPlayer p){
        return p!=null&&p.mrl()!=null&&PeerShare.isPeer(p.mrl().uri())&&p.source()!=null&&p.source().qualities().values().stream().anyMatch(PeerShare::isProxy);
    }
    public static synchronized boolean stalled(MediaPlayer p){
        if(!remote(p))return false;
        var a=p.authority();
        if(a==null){WATCH.remove(p);return false;}
        boolean playing=a.status()==MediaPlayer.Status.PLAYING;
        boolean paused=a.status()==MediaPlayer.Status.PAUSED||a.status()==MediaPlayer.Status.BUFFERING;
        boolean pending=p.buffering()||p.loading();
        boolean wrong=Math.abs(p.drift())>1000;
        // A paused, settled frame or an intentional stop must never trigger recovery.
        if(!(playing&&(pending||p.playing()&&wrong)||paused&&pending)) {WATCH.remove(p);return false;}
        long now=System.nanoTime(),pos=p.time();Sample previous=WATCH.get(p);
        if(previous==null||Math.abs(pos-previous.pos())>=100){WATCH.put(p,new Sample(pos,now));return false;}
        if(now-previous.since()<LIMIT)return false;
        WATCH.put(p,new Sample(pos,now));
        System.getLogger("WaterPeer").log(System.Logger.Level.WARNING,"Remote peer clock stalled for 8 seconds; requesting local recovery");
        return true;
    }
}
