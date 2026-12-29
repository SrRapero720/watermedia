package org.watermedia.integration;
import java.net.URI;
import org.watermedia.api.player.MediaPlayer;
/** Start a delayed VOD follower at the session's current position, not at zero. */
public final class YoutubeStartPolicy {
 private YoutubeStartPolicy(){}
 static boolean enhanced(URI uri){return MediaPolicy.youtube(uri)||org.watermedia.integration.peer.PeerShare.isPeer(uri);}
 public static long target(URI uri,long original,boolean live,MediaPlayer.PlayerState state,long nowPosition,long sourceDuration){
  if(original>=0||!enhanced(uri)||live||state==null||state.live()||sourceDuration<=0||state.duration()<=0)return original;
  if(state.status()!=MediaPlayer.Status.PLAYING&&state.status()!=MediaPlayer.Status.PAUSED)return original;
  // Avoid using a pending sync packet from a different video or an unknown-duration stream.
  if(Math.abs(sourceDuration-state.duration())>5000)return original;
  long target=Math.max(0,Math.min(nowPosition,Math.min(sourceDuration,state.duration())-1));
  return target>=250?target:original;
 }
 public static long target(MediaPlayer p,long original){
  if(p==null||p.mrl()==null||!enhanced(p.mrl().uri())||p.source()==null||p.source().metadata()==null)return original;
  return target(p.mrl().uri(),original,p.live(),p.authority(),p.authorityTime(),p.source().metadata().durationMs());
 }
 public static boolean largeCorrection(MediaPlayer p,long target){
  return p!=null&&p.mrl()!=null&&largeCorrection(p.mrl().uri(),p.live(),p.authority(),p.time(),target);
 }
 public static boolean largeCorrection(URI uri,boolean live,MediaPlayer.PlayerState state,long current,long target){
  return enhanced(uri)&&!live&&state!=null&&!state.live()&&state.duration()>0&&(state.status()==MediaPlayer.Status.PLAYING||state.status()==MediaPlayer.Status.PAUSED)&&Math.abs(target-current)>500;
 }
}
