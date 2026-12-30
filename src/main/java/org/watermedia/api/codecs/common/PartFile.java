package org.watermedia.api.codecs.common;

import org.watermedia.WaterMedia;
import org.watermedia.tools.DataTool;
import org.watermedia.tools.IOTool;

import java.io.BufferedOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Writes a file as {@code <file>.part} and gives it its name on {@link #commit()}, so a target only ever holds a whole file.
 * Closing it alone names nothing. It opens on the first write, so a muxer that gets nothing leaves the target untouched.
 */
public final class PartFile extends OutputStream {
    private final Path file;
    private final Path part;
    private OutputStream out;
    private boolean closed;

    /** Creates the target without touching the disk. */
    public PartFile(final Path file) {
        if (file.getFileName() == null) throw new IllegalArgumentException(DataTool.errCode(WaterMedia.ERR_PARTFILE_NAME) + "Failed to create the file, the path has no name: " + file);
        this.file = file;
        this.part = file.resolveSibling(file.getFileName() + ".part");
    }

    // PUBLIC API
    @Override public void write(final int b) throws IOException { this.open().write(b); }
    @Override public void write(final byte[] b, final int off, final int len) throws IOException { this.open().write(b, off, len); }
    @Override public void flush() throws IOException { if (this.out != null) this.out.flush(); }

    @Override
    public void close() throws IOException {
        if (this.closed) return;
        this.closed = true;
        if (this.out != null) this.out.close();
    }

    /** Closes the file and moves it over its target; does nothing when nothing was written. */
    public void commit() throws IOException {
        try {
            this.close();
            if (this.out != null) IOTool.move(this.part, this.file);
        } finally {
            if (this.out != null) Files.deleteIfExists(this.part);
        }
    }

    /** Deletes what was written and leaves the target as it was. */
    public void drop() throws IOException {
        try { this.close(); } finally { if (this.out != null) Files.deleteIfExists(this.part); }
    }

    // PRIVATE HELPERS
    private OutputStream open() throws IOException {
        if (this.closed) throw new IOException(DataTool.errCode(WaterMedia.ERR_PARTFILE_CLOSED) + "Failed to write the file, it is closed: " + this.file);
        if (this.out == null) this.out = new BufferedOutputStream(Files.newOutputStream(this.part));
        return this.out;
    }
}
