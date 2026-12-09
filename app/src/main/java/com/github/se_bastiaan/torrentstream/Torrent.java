/*
 * Copyright (C) 2015-2018 Sébastiaan (github.com/se-bastiaan)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.github.se_bastiaan.torrentstream;

import android.util.Log;

import org.libtorrent4j.AlertListener;
import org.libtorrent4j.FileStorage;
import org.libtorrent4j.Priority;
import org.libtorrent4j.TorrentFlags;
import org.libtorrent4j.TorrentHandle;
import org.libtorrent4j.TorrentInfo;
import org.libtorrent4j.TorrentStatus;
import org.libtorrent4j.alerts.Alert;
import org.libtorrent4j.alerts.AlertType;
import org.libtorrent4j.alerts.BlockFinishedAlert;
import org.libtorrent4j.alerts.PieceFinishedAlert;
import com.github.se_bastiaan.torrentstream.listeners.TorrentListener;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileNotFoundException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;

public class Torrent implements AlertListener {

    private final static Integer MAX_PREPARE_COUNT = 20;
    private final static Integer MIN_PREPARE_COUNT = 2;
    private final static Integer DEFAULT_PREPARE_COUNT = 5;
    /** Internal stream-file marker used when an upstream provider supplies an exact file index. */
    private final static String FILE_INDEX_PREFIX = "__pct_file_index:";
    private final static Integer SEQUENTIAL_CONCURRENT_PIECES_COUNT = 5;

    public enum State {UNKNOWN, RETRIEVING_META, STARTING, STREAMING}

    private Integer piecesToPrepare;
    private Integer lastPieceIndex;
    private Integer firstPieceIndex;
    private Integer selectedFileIndex = -1;
    private Integer interestedPieceIndex = 0;

    private Double prepareProgress = 0d;
    private Double progressStep = 0d;
    private List<Integer> preparePieces;
    private Boolean[] hasPieces;

    private List<WeakReference<TorrentInputStream>> torrentStreamReferences;

    private State state = State.RETRIEVING_META;

    private final TorrentHandle torrentHandle;
    private final TorrentListener listener;
    private final Long prepareSize;

    /**
     * The constructor for a new Torrent
     * <p/>
     * First the largest file in the download is selected as the file for playback
     * <p/>
     * After setting this priority, the first and last index of the pieces that make up this file are determined.
     * And last: amount of pieces that are needed for playback are calculated (needed for playback means: make up 10 megabyte of the file)
     *
     * @param torrentHandle jlibtorrent TorrentHandle
     */
    public Torrent(TorrentHandle torrentHandle, TorrentListener listener, Long prepareSize, String file) {
        this.torrentHandle = torrentHandle;
        this.listener = listener;

        this.prepareSize = prepareSize;

        torrentStreamReferences = new ArrayList<>();

        if (file.equals("")) {
            setLargestFile();
        } else if (file.startsWith(FILE_INDEX_PREFIX)) {
            try {
                int fileIndex = Integer.parseInt(file.substring(FILE_INDEX_PREFIX.length()));
                int fileCount = torrentHandle.torrentFile().files().numFiles();
                if (fileIndex >= 0 && fileIndex < fileCount) {
                    setSelectedFileIndex(fileIndex);
                } else {
                    setLargestFile();
                }
            } catch (NumberFormatException ignored) {
                setLargestFile();
            }
        } else {
            int fileIndex = getFileIndexByName(file);
            if (fileIndex >= 0) {
                setSelectedFileIndex(fileIndex);
            } else {
                setLargestFile();
            }
        }

        if (this.listener != null) {
            this.listener.onStreamPrepared(this);
        }
    }

    /**
     * Reset piece priorities of selected file to normal
     */
    private void resetPriorities() {
        Priority[] priorities = torrentHandle.piecePriorities();
        for (int i = 0; i < priorities.length; i++) {
            torrentHandle.piecePriority(i, i >= firstPieceIndex && i <= lastPieceIndex
                    ? Priority.DEFAULT : Priority.IGNORE);
        }
    }

    /**
     * Get LibTorrent torrent handle of this torrent
     *
     * @return {@link TorrentHandle}
     */
    public TorrentHandle getTorrentHandle() {
        return torrentHandle;
    }

    public File getVideoFile() {
        return new File(torrentHandle.savePath() + "/" + torrentHandle.torrentFile().files().filePath(selectedFileIndex));
    }

    /**
     * Get an InputStream for the video file.
     * Read is be blocked until the requested piece(s) is downloaded.
     *
     * @return {@link InputStream}
     */
    public InputStream getVideoStream() throws FileNotFoundException {
        File file = getVideoFile();
        TorrentInputStream inputStream = new TorrentInputStream(this, new FileInputStream(file));
        torrentStreamReferences.add(new WeakReference<>(inputStream));

        return inputStream;
    }

    /**
     * Get the location of the file that is being downloaded
     *
     * @return {@link File} The file location
     */
    public File getSaveLocation() {
        return new File(torrentHandle.savePath() + "/" + torrentHandle.getName());
    }

    /**
     * Resume the torrent download
     */
    public void resume() {
        torrentHandle.resume();
    }

    /**
     * Pause the torrent download
     */
    public void pause() {
        torrentHandle.pause();
    }

    public Integer getFileIndexByName(String file)
    {
        TorrentInfo torrentInfo = torrentHandle.torrentFile();
        FileStorage fileStorage = torrentInfo.files();
        for (int i = 0; i < fileStorage.numFiles(); i++) {
            String filePath = fileStorage.filePath(i);
            if (filePath.endsWith(file)) {
                Log.d("FILES", file + " ::" + filePath);
                return i;
            }
        }
        // LOCAL PATCH (StreamFlix fork): fallback "contains" normalizzato.
        // I provider passano hint tipo "S01E02" che non è un suffisso del nome
        // file ma è contenuto nel nome (es. "Show.S01E02.1080p.mkv").
        String needle = file.toLowerCase(java.util.Locale.US).replaceAll("[^a-z0-9]", "");
        if (!needle.isEmpty()) {
            for (int i = 0; i < fileStorage.numFiles(); i++) {
                String normalized = fileStorage.filePath(i).toLowerCase(java.util.Locale.US)
                        .replaceAll("[^a-z0-9]", "");
                if (normalized.contains(needle)) {
                    Log.d("FILES", file + " ::contains:: " + fileStorage.filePath(i));
                    return i;
                }
            }
            // Variante senza zeri iniziali: S01E02 -> s1e2
            String compact = needle.replaceAll("s0+(\\d)", "s$1").replaceAll("e0+(\\d)", "e$1");
            if (!compact.equals(needle)) {
                for (int i = 0; i < fileStorage.numFiles(); i++) {
                    String normalized = fileStorage.filePath(i).toLowerCase(java.util.Locale.US)
                            .replaceAll("[^a-z0-9]", "").replaceAll("s0+(\\d)", "s$1").replaceAll("e0+(\\d)", "e$1");
                    if (normalized.contains(compact)) {
                        return i;
                    }
                }
            }
        }
        return -1;
    }

    /**
     * Set the selected file index to the largest file in the torrent
     */
    public void setLargestFile() {
        setSelectedFileIndex(-1);
    }

    /**
     * Set the index of the file that should be downloaded
     * If the given index is -1, then the largest file is chosen
     *
     * @param selectedFileIndex {@link Integer} Index of the file
     */
    public void setSelectedFileIndex(Integer selectedFileIndex) {
        TorrentInfo torrentInfo = torrentHandle.torrentFile();
        FileStorage fileStorage = torrentInfo.files();
        int fileCount = fileStorage.numFiles();
        if (fileCount <= 0) {
            throw new IllegalStateException("Torrent has no files");
        }

        int selectedFile = selectedFileIndex == null ? -1 : selectedFileIndex;
        if (selectedFile < 0 || selectedFile >= fileCount) {
            long highestFileSize = -1;
            selectedFile = 0;
            for (int i = 0; i < fileCount; i++) {
                long fileSize = fileStorage.fileSize(i);
                if (fileSize > highestFileSize) {
                    highestFileSize = fileSize;
                    selectedFile = i;
                }
            }
        }

        for (int i = 0; i < fileCount; i++) {
            torrentHandle.filePriority(i, i == selectedFile ? Priority.DEFAULT : Priority.IGNORE);
        }
        this.selectedFileIndex = selectedFile;

        // FileStorage owns the authoritative file-to-piece mapping. Deriving it
        // from mutable priorities loses the leading partial piece of multi-file
        // torrents and makes file-local reads address the wrong piece.
        int firstPieceIndexLocal = fileStorage.pieceIndexAtFile(selectedFile);
        int lastPieceIndexLocal = fileStorage.lastPieceIndexAtFile(selectedFile);
        if (lastPieceIndexLocal < firstPieceIndexLocal) {
            lastPieceIndexLocal = firstPieceIndexLocal;
        }
        int pieceCount = lastPieceIndexLocal - firstPieceIndexLocal + 1;
        int pieceLength = torrentInfo.pieceLength();
        int activePieceCount = pieceLength > 0
                ? (int) (prepareSize / pieceLength) : DEFAULT_PREPARE_COUNT;
        activePieceCount = Math.max(MIN_PREPARE_COUNT,
                Math.min(MAX_PREPARE_COUNT, activePieceCount));
        activePieceCount = Math.max(1, Math.min(pieceCount, activePieceCount));

        this.firstPieceIndex = firstPieceIndexLocal;
        // This index is intentionally relative to hasPieces, not an absolute
        // torrent piece number.
        this.interestedPieceIndex = 0;
        this.lastPieceIndex = lastPieceIndexLocal;
        piecesToPrepare = activePieceCount;
    }

    /**
     * Get the filenames of the files in the torrent
     *
     * @return {@link String[]}
     */
    public String[] getFileNames() {
        FileStorage fileStorage = torrentHandle.torrentFile().files();
        String[] fileNames = new String[fileStorage.numFiles()];
        for (int i = 0; i < fileStorage.numFiles(); i++) {
            fileNames[i] = fileStorage.fileName(i);
        }
        return fileNames;
    }

    /**
     * Prepare torrent for playback. Prioritize the first {@code piecesToPrepare} pieces and the last {@code piecesToPrepare} pieces
     * from {@code firstPieceIndex} and {@code lastPieceIndex}. Ignore all other pieces.
     */
    public void startDownload() {
        if (state == State.STREAMING || state == State.STARTING) return;
        state = State.STARTING;

        List<Integer> indices = new ArrayList<>();

        Priority[] priorities = torrentHandle.piecePriorities();
        for (int i = 0; i < priorities.length; i++) {
            if (priorities[i] != Priority.IGNORE) {
                torrentHandle.piecePriority(i, Priority.DEFAULT);
            }
        }

        for (int i = 0; i < piecesToPrepare; i++) {
            int piece = lastPieceIndex - i;
            if (!indices.contains(piece)) {
                indices.add(piece);
                torrentHandle.piecePriority(piece, Priority.TOP_PRIORITY);
                torrentHandle.setPieceDeadline(piece, 1000);
            }
        }

        for (int i = 0; i < piecesToPrepare; i++) {
            int piece = firstPieceIndex + i;
            if (!indices.contains(piece)) {
                indices.add(piece);
                torrentHandle.piecePriority(piece, Priority.TOP_PRIORITY);
                torrentHandle.setPieceDeadline(piece, 1000);
            }
        }

        preparePieces = indices;

        hasPieces = new Boolean[lastPieceIndex - firstPieceIndex + 1];
        Arrays.fill(hasPieces, false);

        TorrentInfo torrentInfo = torrentHandle.torrentFile();
        TorrentStatus status = torrentHandle.status();

        double blockCount = indices.size() * torrentInfo.pieceLength() / status.blockSize();

        progressStep = 100 / blockCount;

        torrentStreamReferences.clear();

        torrentHandle.resume();

        listener.onStreamStarted(this);
    }

    /**
     * Check if the piece that contains the specified bytes were downloaded already
     *
     * @param bytes The bytes you're interested in
     * @return {@code true} if downloaded, {@code false} if not
     */
    public boolean hasBytes(long bytes) {
        int pieceIndex = getSelectedFilePieceIndex(bytes);
        return pieceIndex >= 0 && hasPieces != null && pieceIndex < hasPieces.length
                && hasPieces[pieceIndex];
    }

    /** Translate a selected-file byte offset to an index in {@link #hasPieces}. */
    private int getSelectedFilePieceIndex(long bytes) {
        if (bytes < 0 || selectedFileIndex == null || selectedFileIndex < 0) {
            return -1;
        }
        FileStorage files = torrentHandle.torrentFile().files();
        int pieceLength = torrentHandle.torrentFile().pieceLength();
        if (pieceLength <= 0) {
            return -1;
        }
        long absoluteByte = files.fileOffset(selectedFileIndex) + bytes;
        long absolutePiece = absoluteByte / pieceLength;
        long relativePiece = absolutePiece - firstPieceIndex;
        return relativePiece < Integer.MIN_VALUE || relativePiece > Integer.MAX_VALUE
                ? -1 : (int) relativePiece;
    }

    /**
     * Set the bytes of the selected file that you're interested in
     * The piece of that specific offset is selected and that piece plus the 1 preceding and the 3 after it.
     * These pieces will then be prioritised, which results in continuing the sequential download after that piece
     *
     * @param bytes The bytes you're interested in
     */
    public void setInterestedBytes(long bytes) {
        if (hasPieces == null) {
            return;
        }
        int pieceIndex = getSelectedFilePieceIndex(bytes);
        if (pieceIndex < 0 || pieceIndex >= hasPieces.length) {
            return;
        }
        interestedPieceIndex = pieceIndex;
        if (!hasPieces[pieceIndex]
                && torrentHandle.piecePriority(pieceIndex + firstPieceIndex) != Priority.TOP_PRIORITY) {
            int pieces = 5;
            for (int i = pieceIndex; i < hasPieces.length && pieces > 0; i++) {
                if (!hasPieces[i]) {
                    torrentHandle.piecePriority(i + firstPieceIndex, Priority.TOP_PRIORITY);
                    torrentHandle.setPieceDeadline(i + firstPieceIndex, 1000);
                    pieces--;
                }
            }
        }
    }

    /**
     * Checks if the interesting pieces are downloaded already
     *
     * @return {@code true} if the 5 pieces that were selected using `setInterestedBytes` are all reported complete including the `nextPieces`, {@code false} if not
     */
    public boolean hasInterestedBytes(int nextPieces) {
        if (hasPieces == null) {
            return false;
        }
        for (int i = 0; i < 5 + nextPieces; i++) {
            int index = interestedPieceIndex + i;
            if (index < 0 || index >= hasPieces.length) {
                continue;
            }
            if (!hasPieces[index]) {
                return false;
            }
        }
        return true;
    }

    /**
     * Checks if the interesting pieces are downloaded already
     *
     * @return {@code true} if the 5 pieces that were selected using `setInterestedBytes` are all reported complete, {@code false} if not
     */
    public boolean hasInterestedBytes() {
        return hasInterestedBytes(5);
    }

    /**
     * Get the index of the piece we're currently interested in
     * @return Interested piece index
     */
    public int getInterestedPieceIndex() {
        return interestedPieceIndex;
    }

    /**
     * Get amount of pieces to prepare
     * @return Amount of pieces to prepare
     */
    public Integer getPiecesToPrepare() {
        return piecesToPrepare;
    }

    /**
     * Start sequential mode downloading
     */
    private void startSequentialMode() {
        resetPriorities();

        if (hasPieces == null) {
            torrentHandle.setFlags(torrentHandle.getFlags().or_(TorrentFlags.SEQUENTIAL_DOWNLOAD));
        } else {
            int firstSequentialPiece = firstPieceIndex + piecesToPrepare;
            int finalSequentialPiece = Math.min(lastPieceIndex + 1,
                    firstSequentialPiece + SEQUENTIAL_CONCURRENT_PIECES_COUNT);
            for (int i = firstSequentialPiece; i < finalSequentialPiece; i++) {
                torrentHandle.piecePriority(i, Priority.TOP_PRIORITY);
                torrentHandle.setPieceDeadline(i, 1000);
            }
        }
    }

    /**
     * Get current torrent state
     *
     * @return {@link State}
     */
    public State getState() {
        return state;
    }

    /**
     * Piece finished
     *
     * @param alert
     */
    private void pieceFinished(PieceFinishedAlert alert) {
        int pieceIndex = alert.pieceIndex() - firstPieceIndex;
        if (hasPieces == null || pieceIndex < 0 || pieceIndex >= hasPieces.length) {
            // Alerts for ignored files must never address the selected-file
            // bitmap or advance preparation state.
            return;
        }
        hasPieces[pieceIndex] = true;

        if (state == State.STREAMING) {
            if (pieceIndex >= interestedPieceIndex) {
                for (int i = pieceIndex; i < hasPieces.length; i++) {
                    if (!hasPieces[i]) {
                        torrentHandle.piecePriority(i + firstPieceIndex, Priority.TOP_PRIORITY);
                        torrentHandle.setPieceDeadline(i + firstPieceIndex, 1000);
                        break;
                    }
                }
            }
            return;
        }

        if (preparePieces == null) {
            return;
        }
        Iterator<Integer> piecesIterator = preparePieces.iterator();
        while (piecesIterator.hasNext()) {
            if (piecesIterator.next() == alert.pieceIndex()) {
                piecesIterator.remove();
            }
        }

        if (preparePieces.isEmpty()) {
            startSequentialMode();
            prepareProgress = 100d;
            sendStreamProgress();
            state = State.STREAMING;
            if (listener != null) {
                listener.onStreamReady(this);
            }
        }
    }

    private void blockFinished(BlockFinishedAlert alert) {
        for (Integer index : preparePieces) {
            if (index == alert.pieceIndex()) {
                prepareProgress += progressStep;
                break;
            }
        }

        sendStreamProgress();
    }

    private void sendStreamProgress() {
        TorrentStatus status = torrentHandle.status();
        float progress = status.progress() * 100;
        int seeds = status.numSeeds();
        int downloadSpeed = status.downloadPayloadRate();

        if (listener != null && prepareProgress >= 1) {
            listener.onStreamProgress(this, new StreamStatus(progress, prepareProgress.intValue(), seeds, downloadSpeed));
        }
    }

    @Override
    public int[] types() {
        return new int[]{
                AlertType.PIECE_FINISHED.swig(),
                AlertType.BLOCK_FINISHED.swig()
        };
    }

    @Override
    public void alert(Alert<?> alert) {
        switch (alert.type()) {
            case PIECE_FINISHED:
                pieceFinished((PieceFinishedAlert) alert);
                break;
            case BLOCK_FINISHED:
                blockFinished((BlockFinishedAlert) alert);
                break;
            default:
                break;
        }

        Iterator<WeakReference<TorrentInputStream>> i = torrentStreamReferences.iterator();

        while (i.hasNext()) {
            WeakReference<TorrentInputStream> reference = i.next();
            TorrentInputStream inputStream = reference.get();

            if (inputStream == null) {
                i.remove();
                continue;
            }

            inputStream.alert(alert);
        }
    }
}
