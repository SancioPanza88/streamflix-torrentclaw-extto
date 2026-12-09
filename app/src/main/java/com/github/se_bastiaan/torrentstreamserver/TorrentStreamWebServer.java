package com.github.se_bastiaan.torrentstreamserver;

import com.github.se_bastiaan.torrentstream.Torrent;
import com.github.se_bastiaan.torrentstreamserver.nanohttpd.NanoHTTPD;
import com.github.se_bastiaan.torrentstreamserver.nanohttpd.SimpleWebServer;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import static com.github.se_bastiaan.torrentstreamserver.FileType.AVI;
import static com.github.se_bastiaan.torrentstreamserver.FileType.MKV;
import static com.github.se_bastiaan.torrentstreamserver.FileType.MP4;
import static com.github.se_bastiaan.torrentstreamserver.FileType.SRT;
import static com.github.se_bastiaan.torrentstreamserver.FileType.VTT;

public class TorrentStreamWebServer extends SimpleWebServer {

    private HashMap<String, FileType> EXTENSIONS;

    private final String accessToken = UUID.randomUUID().toString().replace("-", "");
    private Torrent torrent;
    private File srtSubtitleFile;
    private File vttSubtitleFile;

    public TorrentStreamWebServer(String host, int port) {
        super(host, port, true);

        EXTENSIONS = new HashMap<>();
        FileType[] FILE_TYPES = {MP4, AVI, MKV};
        for (FileType localFileType : FILE_TYPES) {
            EXTENSIONS.put(localFileType.extension, localFileType);
        }
        EXTENSIONS.put("3gp", MP4);
        EXTENSIONS.put("mov", MP4);
        // LOCAL PATCH (StreamFlix fork): contenitori extra serviti come MP4
        EXTENSIONS.put("webm", MP4);
        EXTENSIONS.put("m4v", MP4);
        EXTENSIONS.put("ts", MP4);
        EXTENSIONS.put("m2ts", MP4);
        EXTENSIONS.put("mpg", MP4);
        EXTENSIONS.put("mpeg", MP4);
        EXTENSIONS.put("wmv", MP4);
    }

    public void setVideoTorrent(Torrent torrent) {
        this.torrent = torrent;
    }

    public void setSrtSubtitleLocation(File srtSubtitleFile) {
        this.srtSubtitleFile = srtSubtitleFile;
    }

    public void setVttSubtitleLocation(File vttSubtitleFile) {
        this.vttSubtitleFile = vttSubtitleFile;
    }

    public String getStreamUrl() {
        if (torrent == null || torrent.getVideoFile() == null) {
            return null;
        }
        File file = torrent.getVideoFile();
        String name = file.getName();
        int extension = name.lastIndexOf('.');
        String suffix = extension >= 0 ? name.substring(extension) : ".mkv";
        return "http://" + getHostname() + ":" + getListeningPort()
                + accessPath() + "video" + suffix;
    }

    private String accessPath() {
        return "/stream/" + accessToken + "/";
    }

    @Override
    public Response serve(IHTTPSession session) {
        String uri = session.getUri();
        String prefix = accessPath();
        if (uri == null || !uri.startsWith(prefix)) {
            return getForbiddenResponse("Missing or invalid stream token");
        }
        String resource = uri.substring(prefix.length());
        if (resource.isEmpty() || resource.indexOf('/') >= 0) {
            return getForbiddenResponse("Invalid stream resource");
        }

        Response response;
        String extension = resource.substring(resource.lastIndexOf('.') + 1).toLowerCase(Locale.US);
        FileType fileType;

        if(EXTENSIONS.containsKey(extension)) {
            fileType = EXTENSIONS.get(extension);
            if(torrent != null) {
                response = serveTorrent(torrent, session);
                fileType.setHeaders(response);
            } else {
                response = getNotFoundResponse();
            }
        } else if(extension.equals(SRT.extension)) {
            fileType = SRT;
            if(srtSubtitleFile != null) {
                response = serveFile(uri, session.getHeaders(), srtSubtitleFile, fileType.mimeType);
                fileType.setHeaders(response);
            } else {
                response = getNotFoundResponse();
            }

        } else if(extension.equals(VTT.extension)) {
            fileType = VTT;
            if(vttSubtitleFile != null) {
                response = serveFile(uri, session.getHeaders(), vttSubtitleFile, fileType.mimeType);
                fileType.setHeaders(response);
            } else {
                response = getNotFoundResponse();
            }

        } else {
            response = getForbiddenResponse("You can't access this location");
        }

        return response;
    }

    private Response serveTorrent(Torrent torrent, IHTTPSession session) {
        File file = torrent.getVideoFile();

        if (file == null) {
            return newFixedLengthResponse(Response.Status.NOT_FOUND, "", "");
        }

        Map<String, String> header = session.getHeaders();
        String mime = getMimeTypeForFile(file.getAbsolutePath());

        try {
            Response res;
            String etag = Integer.toHexString((file.getAbsolutePath() + file.length()).hashCode());

            long startFrom = 0;
            long endAt = -1;
            String range = header.get("range");

            if (range != null) {
                if (range.startsWith("bytes=")) {
                    range = range.substring("bytes=".length());
                    int minus = range.indexOf('-');
                    try {
                        if (minus > 0) {
                            startFrom = Long.parseLong(range.substring(0, minus));
                            endAt = Long.parseLong(range.substring(minus + 1));
                        }
                    } catch (NumberFormatException ignored) {
                    }
                }
            }

            // get if-range header. If present, it must match etag or else we
            // should ignore the range request
            String ifRange = header.get("if-range");
            boolean headerIfRangeMissingOrMatching = (ifRange == null || etag.equals(ifRange));

            String ifNoneMatch = header.get("if-none-match");
            boolean headerIfNoneMatchPresentAndMatching = ifNoneMatch != null && ("*".equals(ifNoneMatch) || ifNoneMatch.equals(etag));

            // Change return code and add Content-Range header when skipping is
            // requested
            long fileLen = file.length();

            if (headerIfRangeMissingOrMatching && range != null && startFrom >= 0 && startFrom < fileLen) {
                // range request that matches current etag
                // and the startFrom of the range is satisfiable
                if (headerIfNoneMatchPresentAndMatching) {
                    // range request that matches current etag
                    // and the startFrom of the range is satisfiable
                    // would return range from file
                    // respond with not-modified
                    res = newFixedLengthResponse(Response.Status.NOT_MODIFIED, mime, "");
                    res.addHeader("ETag", etag);
                } else {
                    if (endAt < 0 || endAt >= fileLen) {
                        endAt = fileLen - 1;
                    }
                    long newLen = endAt - startFrom + 1;

                    torrent.setInterestedBytes(startFrom);

                    InputStream inputStream = torrent.getVideoStream();
                    long remaining = startFrom;
                    while (remaining > 0) {
                        long skipped = inputStream.skip(remaining);
                        if (skipped <= 0) {
                            throw new IOException("Could not seek stream to requested range");
                        }
                        remaining -= skipped;
                    }

                    res = newFixedLengthResponse(Response.Status.PARTIAL_CONTENT, mime, inputStream, newLen);
                    res.addHeader("Accept-Ranges", "bytes");
                    res.addHeader("Content-Length", "" + newLen);
                    res.addHeader("Content-Range", "bytes " + startFrom + "-" + endAt + "/" + fileLen);
                    res.addHeader("ETag", etag);
                }
            } else {
                if (headerIfRangeMissingOrMatching && range != null && startFrom >= fileLen) {
                    // return the size of the file
                    // 4xx responses are not trumped by if-none-match
                    res = newFixedLengthResponse(Response.Status.RANGE_NOT_SATISFIABLE, NanoHTTPD.MIME_PLAINTEXT, "");
                    res.addHeader("Content-Range", "bytes */" + fileLen);
                    res.addHeader("ETag", etag);
                } else if (range == null && headerIfNoneMatchPresentAndMatching) {
                    // full-file-fetch request
                    // would return entire file
                    // respond with not-modified
                    res = newFixedLengthResponse(Response.Status.NOT_MODIFIED, mime, "");
                    res.addHeader("ETag", etag);
                } else if (!headerIfRangeMissingOrMatching && headerIfNoneMatchPresentAndMatching) {
                    // range request that doesn't match current etag
                    // would return entire (different) file
                    // respond with not-modified

                    res = newFixedLengthResponse(Response.Status.NOT_MODIFIED, mime, "");
                    res.addHeader("ETag", etag);
                } else {
                    torrent.setInterestedBytes(0);

                    InputStream inputStream = torrent.getVideoStream();
                    res = newFixedLengthResponse(Response.Status.OK, mime, inputStream, fileLen);
                    res.addHeader("Accept-Ranges", "bytes");
                    res.addHeader("Content-Length", "" + fileLen);
                    res.addHeader("ETag", etag);
                }
            }

            return res;
        } catch (IOException ioe) {
            return newFixedLengthResponse(Response.Status.FORBIDDEN, NanoHTTPD.MIME_PLAINTEXT, "Forbidden");
        }
    }



}
