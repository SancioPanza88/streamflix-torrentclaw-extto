package com.github.se_bastiaan.torrentstream;

import org.libtorrent4j.AlertListener;
import org.libtorrent4j.alerts.Alert;
import org.libtorrent4j.alerts.AlertType;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;

class TorrentInputStream extends FilterInputStream implements AlertListener {
    private final Torrent torrent;
    private boolean stopped;
    /** Position relative to the selected file, not the whole torrent. */
    private long location;

    TorrentInputStream(Torrent torrent, InputStream inputStream) {
        super(inputStream);
        this.torrent = torrent;
    }

    @Override
    protected void finalize() throws Throwable {
        synchronized (this) {
            stopped = true;
            notifyAll();
        }
        super.finalize();
    }

    private synchronized boolean waitForPiece(long offset) {
        while (!Thread.currentThread().isInterrupted() && !stopped) {
            try {
                if (torrent.hasBytes(offset)) {
                    return true;
                }
                wait();
            } catch (InterruptedException ex) {
                Thread.currentThread().interrupt();
            }
        }
        return false;
    }

    /** Wait for every torrent piece touched by the requested file-local range. */
    private boolean waitForRange(long start, int length) {
        if (length <= 0) {
            return true;
        }
        int pieceLength = torrent.getTorrentHandle().torrentFile().pieceLength();
        if (pieceLength <= 0) {
            return false;
        }
        long end = start + (long) length - 1;
        if (end < start) { // overflow
            end = Long.MAX_VALUE;
        }
        long offset = start;
        while (offset <= end) {
            if (!waitForPiece(offset)) {
                return false;
            }
            long nextPiece = ((offset / pieceLength) + 1L) * pieceLength;
            if (nextPiece <= offset || nextPiece > end) {
                break;
            }
            offset = nextPiece;
        }
        return true;
    }

    @Override
    public synchronized int read() throws IOException {
        if (!waitForPiece(location)) {
            return -1;
        }
        int value = super.read();
        if (value != -1) {
            location++;
        }
        return value;
    }

    @Override
    public synchronized int read(byte[] buffer, int offset, int length) throws IOException {
        if (buffer == null) {
            throw new NullPointerException("buffer");
        }
        if (offset < 0 || length < 0 || length > buffer.length - offset) {
            throw new IndexOutOfBoundsException();
        }
        if (length == 0) {
            return 0;
        }
        if (!waitForRange(location, length)) {
            return -1;
        }
        int read = super.read(buffer, offset, length);
        if (read > 0) {
            location += read;
        }
        return read;
    }

    @Override
    public void close() throws IOException {
        synchronized (this) {
            stopped = true;
            notifyAll();
        }
        super.close();
    }

    @Override
    public synchronized long skip(long n) throws IOException {
        long skipped = super.skip(n);
        if (skipped > 0) {
            location += skipped;
        }
        return skipped;
    }

    @Override
    public boolean markSupported() {
        return false;
    }

    private synchronized void pieceFinished() {
        notifyAll();
    }

    @Override
    public int[] types() {
        return new int[]{AlertType.PIECE_FINISHED.swig()};
    }

    @Override
    public void alert(Alert<?> alert) {
        if (alert.type() == AlertType.PIECE_FINISHED) {
            pieceFinished();
        }
    }
}
