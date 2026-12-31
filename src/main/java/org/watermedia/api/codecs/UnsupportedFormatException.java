package org.watermedia.api.codecs;

/**
 * Thrown when a source is valid but cannot be read or written here: its first bytes match no known format, it uses a feature
 * nobody implements (a JPEG coding process, a PAM tuple type, a WebP bitstream version), or no decoder, encoder or muxer
 * takes its codec or format. A malformed source is a plain {@link CodecException} instead.
 */
public final class UnsupportedFormatException extends CodecException {
    public UnsupportedFormatException(final String message) { super(message); }
    public UnsupportedFormatException(final String message, final Throwable cause) { super(message, cause); }
}
