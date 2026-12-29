package org.watermedia.integration.peer;
import java.net.URI;import java.io.IOException;import java.util.List;
import org.watermedia.api.platform.*;import org.watermedia.api.util.*;
public final class PeerPlatform {
 public static Platform.Resolution fetch(URI uri)throws PlatformException{try{URI resolved=PeerShare.resolve(uri);return new Platform.Resolution(null,new Platform.Source(MediaType.of(PeerShare.mime(uri)),null,null,HttpHeaders.defaults(resolved),List.of(new Platform.Quality(resolved,0,0)),null,null));}catch(IOException e){throw new PlatformException("Peer media","Peer media unavailable: "+e.getMessage(),e);}}
}
