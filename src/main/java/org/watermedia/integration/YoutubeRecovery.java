package org.watermedia.integration;
import java.net.URI;
import java.util.*;
import org.watermedia.api.player.MediaPlayer;
public final class YoutubeRecovery {
 private static final Map<URI,YoutubeRetryPolicy.Budget> LIMITS=new LinkedHashMap<>(32,.75f,true){protected boolean removeEldestEntry(Map.Entry<URI,YoutubeRetryPolicy.Budget> e){return size()>128;}};
 private static final WeakHashMap<MediaPlayer,Long> SINCE=new WeakHashMap<>();
 private YoutubeRecovery(){}
 public static synchronized boolean stalled(MediaPlayer p){
  if(p==null||p.mrl()==null||!MediaPolicy.youtube(p.mrl().uri()))return false;
  var state=p.authority();var source=p.source();
  boolean active=state!=null&&(state.status()==MediaPlayer.Status.PLAYING||state.status()==MediaPlayer.Status.PAUSED);
  boolean noAudio=(p.playing()||p.paused()||p.buffering()&&p.duration()>0)&&p.audio()&&p.audioTrack()==null&&source!=null&&!source.audioTracks().isEmpty();
  if(!active||!noAudio){SINCE.remove(p);return false;}
  long now=System.nanoTime();long start=SINCE.computeIfAbsent(p,k->now);
  URI uri=p.mrl().uri();var a=YoutubeRetryPolicy.next(LIMITS.get(uri),now,start);
  if(a==null)return false;LIMITS.put(uri,a);SINCE.put(p,now);
  System.getLogger("WaterMedia").log(System.Logger.Level.WARNING,"YouTube audio missing; refreshing local media resolution (attempt "+a.count()+"/"+YoutubeRetryPolicy.MAX_ATTEMPTS+")");return true;
 }
}
