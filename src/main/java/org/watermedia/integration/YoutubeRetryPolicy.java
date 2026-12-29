package org.watermedia.integration;
import java.util.concurrent.TimeUnit;
/** Bound retry rate even when a new player is created after each refresh. */
public final class YoutubeRetryPolicy {
 public static final long INITIAL_WAIT=TimeUnit.MILLISECONDS.toNanos(500), WINDOW=TimeUnit.MINUTES.toNanos(5), COOLDOWN=TimeUnit.SECONDS.toNanos(3);
 public static final int MAX_ATTEMPTS=3;
 public record Budget(int count,long start,long last){}
 private YoutubeRetryPolicy(){}
 public static Budget next(Budget old,long now,long since){
  if(now-since<INITIAL_WAIT)return null;
  if(old==null||now-old.start>=WINDOW)return new Budget(1,now,now);
  if(old.count>=MAX_ATTEMPTS||now-old.last<COOLDOWN)return null;
  return new Budget(old.count+1,old.start,now);
 }
}
