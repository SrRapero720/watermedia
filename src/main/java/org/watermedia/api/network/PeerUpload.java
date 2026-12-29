package org.watermedia.api.network;

import java.io.File;
import org.watermedia.integration.peer.PeerShare;

/** Explicit direct sharing, independent of the legacy file server. */
public final class PeerUpload {
    private PeerUpload() {}

    public static boolean available() {
        return PeerShare.canHost();
    }

    public static NetworkAPI.UploadStatus upload(File file) {
        var status = new NetworkAPI.UploadStatus(file.length());
        try {
            status.complete(PeerShare.share(file).toASCIIString());
        } catch (Exception e) {
            status.fail("Peer share: " + e.getMessage());
        }
        return status;
    }
}
