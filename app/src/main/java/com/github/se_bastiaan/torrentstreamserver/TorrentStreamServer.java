package com.github.se_bastiaan.torrentstreamserver;

import android.util.Log;

import com.github.se_bastiaan.torrentstream.StreamStatus;
import com.github.se_bastiaan.torrentstream.Torrent;
import com.github.se_bastiaan.torrentstream.TorrentOptions;
import com.github.se_bastiaan.torrentstream.TorrentStream;
import com.github.se_bastiaan.torrentstream.listeners.TorrentListener;

import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public class TorrentStreamServer {

    private static TorrentStreamServer instance;

    private String serverHost;
    private Integer serverPort;
    private final List<TorrentServerListener> listeners = new CopyOnWriteArrayList<>();

    private TorrentOptions torrentOptions;
    private TorrentStream torrentStream;
    private TorrentStreamWebServer torrentStreamWebServer;

    private TorrentListener internalListener = new InternalTorrentServerListener();

    private TorrentStreamServer() {
        this.torrentOptions = new TorrentOptions.Builder().build();
    }

    public static TorrentStreamServer getInstance() {
        if (instance == null) {
            instance = new TorrentStreamServer();
        }
        return instance;
    }

    public TorrentOptions getOptions() {
        return torrentOptions;
    }

    public void setTorrentOptions(TorrentOptions torrentOptions) {
        this.torrentOptions = torrentOptions;
        if (this.torrentStream != null) {
            this.torrentStream.setOptions(torrentOptions);
        }
    }

    public void setServerHost(String serverHost) {
        this.serverHost = serverHost;
    }

    public void setServerPort(Integer serverPort) {
        this.serverPort = serverPort;
    }

    public boolean isStreaming() {
        if (this.torrentStream == null) {
            return false;
        }
        return this.torrentStream.isStreaming();
    }

    public void resumeSession() {
        if (torrentStream != null) {
            this.torrentStream.resumeSession();
        }
    }

    public void pauseSession() {
        if (torrentStream != null) {
            this.torrentStream.pauseSession();
        }
    }

    public String getCurrentTorrentUrl() {
        if (torrentStream == null) {
            return null;
        }
        return this.torrentStream.getCurrentTorrentUrl();
    }

    public Integer getTotalDhtNodes() {
        if (torrentStream == null) {
            return 0;
        }
        return this.torrentStream.getTotalDhtNodes();
    }

    public Torrent getCurrentTorrent() {
        if (torrentStream == null) {
            return null;
        }
        return this.torrentStream.getCurrentTorrent();
    }

    public String getCurrentStreamUrl() {
        if (this.torrentStreamWebServer == null || !this.torrentStreamWebServer.wasStarted()) {
            return null;
        }
        return this.torrentStreamWebServer.getStreamUrl();
    }

    public void addListener(TorrentServerListener listener) {
        if (listener != null && !listeners.contains(listener)) {
            listeners.add(listener);
        }
    }

    public void removeListener(TorrentServerListener listener) {
        if (listener != null) {
            listeners.remove(listener);
        }
    }

    public synchronized void startTorrentStream() {
        stopTorrentStream();
        this.torrentStream = TorrentStream.init(torrentOptions);
        this.torrentStream.addListener(internalListener);
    }

    public synchronized void stopTorrentStream() {
        stopStream();
        this.torrentStream = null;
    }

    /**
     * Start stream download for specified torrent
     *
     * @param torrentUrl {@link String} .torrent or magnet link
     */
    public void startStream(String torrentUrl) throws IOException, TorrentStreamNotInitializedException {
        startStream(torrentUrl, "", null, null);
    }

    /**
     * Start stream download for specified torrent and file
     *
     * @param torrentUrl {@link String} .torrent or magnet link
     * @param file {@link String} file in torrent
     */
    public void startStream(String torrentUrl, String file) throws IOException, TorrentStreamNotInitializedException {
        startStream(torrentUrl, file, null, null);
    }

    /**
     * Start stream download for specified torrent
     *
     * @param torrentUrl {@link String} .torrent or magnet link
     * @param file {@link String} file in torrent
     * @param srtSubtitleFile {@link File} SRT subtitle
     * @param vttSubtitleFile {@link File} VTT subtitle
     */
    public void startStream(String torrentUrl, String file, File srtSubtitleFile, File vttSubtitleFile) throws TorrentStreamNotInitializedException, IOException {
        if (this.torrentStream == null) {
            throw new TorrentStreamNotInitializedException();
        }
        Log.d("IN LIB", torrentUrl + " -- " + file);
        if (torrentStreamWebServer != null || torrentStream.isStreaming()) {
            stopStream();
        }
        TorrentStreamWebServer webServer = new TorrentStreamWebServer(serverHost, serverPort);
        webServer.setSrtSubtitleLocation(srtSubtitleFile);
        webServer.setVttSubtitleLocation(vttSubtitleFile);
        webServer.start();
        this.torrentStreamWebServer = webServer;
        try {
            this.torrentStream.startStream(torrentUrl, file);
        } catch (RuntimeException e) {
            webServer.stop();
            this.torrentStreamWebServer = null;
            throw e;
        }
    }

    /**
     * Set SRT subtitle file of active stream
     * @param file {@link File} SRT subtitle
     */
    public void setStreamSrtSubtitle(File file) {
        if (this.torrentStreamWebServer != null && this.torrentStreamWebServer.wasStarted()) {
            this.torrentStreamWebServer.setSrtSubtitleLocation(file);
        }
    }

    /**
     * Set SRT subtitle file of active stream
     * @param file {@link File} VTT subtitle
     */
    public void setStreamVttSubtitle(File file) {
        if (this.torrentStreamWebServer != null && this.torrentStreamWebServer.wasStarted()) {
            this.torrentStreamWebServer.setVttSubtitleLocation(file);
        }
    }

    /**
     * Stop current torrent stream
     */
    public synchronized void stopStream() {
        if (this.torrentStreamWebServer != null) {
            if (this.torrentStreamWebServer.wasStarted()) {
                this.torrentStreamWebServer.stop();
            }
            this.torrentStreamWebServer = null;
        }
        // TorrentStream must observe stop even during asynchronous metadata
        // startup, when isStreaming may already be claimed but no torrent exists.
        if (this.torrentStream != null) {
            this.torrentStream.stopStream();
        }
    }

    private class InternalTorrentServerListener implements TorrentServerListener {
        @Override
        public void onServerReady(String url) {
            for (TorrentServerListener listener : listeners) {
                listener.onServerReady(url);
            }
        }

        @Override
        public void onStreamPrepared(Torrent torrent) {
            for (TorrentServerListener listener : listeners) {
                listener.onStreamPrepared(torrent);
            }
        }

        @Override
        public void onStreamStarted(Torrent torrent) {
            for (TorrentServerListener listener : listeners) {
                listener.onStreamStarted(torrent);
            }
        }

        @Override
        public void onStreamError(Torrent torrent, Exception e) {
            for (TorrentServerListener listener : listeners) {
                listener.onStreamError(torrent, e);
            }
        }

        @Override
        public void onStreamReady(Torrent torrent) {
            TorrentStreamWebServer webServer = torrentStreamWebServer;
            if (webServer == null || !webServer.wasStarted()) {
                return;
            }
            webServer.setVideoTorrent(torrent);
            for (TorrentServerListener listener : listeners) {
                listener.onStreamReady(torrent);
            }
            onServerReady(webServer.getStreamUrl());
        }

        @Override
        public void onStreamProgress(Torrent torrent, StreamStatus streamStatus) {
            for (TorrentServerListener listener : listeners) {
                listener.onStreamProgress(torrent, streamStatus);
            }
        }

        @Override
        public void onStreamStopped() {
            for (TorrentServerListener listener : listeners) {
                listener.onStreamStopped();
            }
        }
    }

}
