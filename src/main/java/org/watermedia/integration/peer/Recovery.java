package org.watermedia.integration.peer;
import org.watermedia.api.player.MediaPlayer;
public final class Recovery {public static boolean stalled(MediaPlayer p){return p!=null&&(PeerRecovery.stalled(p)||org.watermedia.integration.YoutubeRecovery.stalled(p));}}
