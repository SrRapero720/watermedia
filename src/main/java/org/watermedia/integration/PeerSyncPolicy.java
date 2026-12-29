package org.watermedia.integration;
import java.net.URI;
/** Keep original peer policy and tune non-live YouTube followers separately. */
public final class PeerSyncPolicy {
    private PeerSyncPolicy() {}
    public static boolean precise(URI uri) { return org.watermedia.integration.peer.PeerShare.isPeer(uri); }
    public static long tolerance(URI uri, boolean paused, long original) {
        if(MediaPolicy.youtube(uri))return Math.min(original,paused?50L:500L);
        return precise(uri) && paused ? Math.min(original,20L) : original;
    }
    public static boolean precise(org.watermedia.api.player.MediaPlayer p){
        if(p==null||p.mrl()==null)return false;
        if(precise(p.mrl().uri()))return true;
        var a=p.authority();return MediaPolicy.youtube(p.mrl().uri())&&!p.live()&&(p.paused()||a!=null&&a.status()==org.watermedia.api.player.MediaPlayer.Status.PAUSED);
    }
    public static float adjustedSpeed(float base,long drift){
        long d=Math.abs(drift);if(d<=50||d>350)return base;
        float correction=d>180?.03f:d>100?.02f:.01f;
        return Math.min(4f,base*(1f+(drift>0?correction:-correction)));
    }
    public static float speed(org.watermedia.api.player.MediaPlayer p,org.watermedia.api.player.MediaPlayer.PlayerState a){
        float base=a.speed();if(p.mrl()==null||!YoutubeStartPolicy.enhanced(p.mrl().uri())||a.live()||p.live()||!p.playing()||a.status()!=org.watermedia.api.player.MediaPlayer.Status.PLAYING||!p.canSpeed())return base;
        return adjustedSpeed(base,p.drift());
    }
    public static boolean useAhead(boolean paused) { return !paused; }
}
