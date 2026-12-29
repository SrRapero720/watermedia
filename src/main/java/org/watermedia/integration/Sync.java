package org.watermedia.integration;
import org.watermedia.api.player.MediaPlayer;
import java.util.WeakHashMap;
public final class Sync {
 static boolean enhanced(MediaPlayer p){return p.mrl()!=null&&!p.live()&&YoutubeStartPolicy.enhanced(p.mrl().uri());}
 public static long frameTolerance(float fps){return Float.isFinite(fps)&&fps>=10&&fps<=240?Math.max(20,Math.min(100,(long)Math.ceil(1000.0/fps))):50;}
 public static long tolerance(MediaPlayer p){if(!enhanced(p))return p.tolerance();var a=p.authority();return Math.min(p.tolerance(),a!=null&&a.status()==MediaPlayer.Status.PAUSED?frameTolerance(p.fps()):a!=null&&a.speed()!=1f?Math.max(350L,(long)(250*a.speed())):350L);}
 public static long cooldown(MediaPlayer p){return enhanced(p)&&Math.abs(p.drift())>1000?250_000_000L:1_000_000_000L;}
 private static final WeakHashMap<MediaPlayer,Rate> rates=new WeakHashMap<>();
 private static final class Rate {float base,value;long at;}
 public static float correction(float base,long drift,float previous){if(!Float.isFinite(base)||base<=0||base>4)return base;long d=Math.abs(drift);if(d>350||d<35||base!=1f)return base; if(d<70&&previous==base)return base;float delta=d>=150?.03f:d>=100?.02f:.01f;return Math.min(4f,base*(1+(drift>0?delta:-delta)));}
 public static synchronized float speed(MediaPlayer.PlayerState s,MediaPlayer p){float base=s.speed();if(!enhanced(p)||s.live()||!p.playing()||s.status()!=MediaPlayer.Status.PLAYING||!p.canSpeed()){rates.remove(p);return base;}long now=System.nanoTime();Rate r=rates.get(p);if(r==null||r.base!=base){r=new Rate();r.base=base;r.value=base;r.at=now;rates.put(p,r);return base;}if(now-r.at<750_000_000L)return r.value;r.at=now;r.value=correction(base,p.drift(),r.value);return r.value;}
 public static boolean precise(MediaPlayer p,long t){return PeerSyncPolicy.precise(p)||YoutubeStartPolicy.largeCorrection(p,t);}
}
