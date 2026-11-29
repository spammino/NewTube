package org.schabi.newpipe.cast;

import android.net.Uri;

import com.google.android.exoplayer2.C;
import com.google.android.exoplayer2.upstream.DataSourceInputStream;
import com.google.android.exoplayer2.upstream.DataSpec;
import com.google.android.exoplayer2.upstream.HttpDataSource;

import org.schabi.newpipe.player.datasource.YoutubeHttpDataSource;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Fetches a YouTube video for {@link CastProxyServer}, in the same way as the player of the app
 * does (YouTube does not accept plain requests), and serves it with Range support.
 */
final class CastYoutubeSource implements CastProxyServer.Source {

    private static final Pattern RANGE = Pattern.compile("bytes=(\\d+)-(\\d*)");
    private static final Pattern TOTAL = Pattern.compile("/(\\d+)\\s*$");

    private final Uri uri;
    private final long knownLength;
    private final String contentType;
    private final CastClient.Logger logger;
    // the same settings that the player uses for the progressive streams of YouTube
    private final YoutubeHttpDataSource.Factory factory = new YoutubeHttpDataSource.Factory()
            .setRangeParameterEnabled(false)
            .setRnParameterEnabled(true);

    /**
     * Creates the source.
     *
     * @param uri         the address of the stream, as given by the extractor
     * @param knownLength the size of the stream in bytes, or 0 or less if unknown
     * @param contentType the type of the video, e.g. "video/mp4"
     * @param logger      receives a trace of what is asked to YouTube, may be null
     */
    CastYoutubeSource(final Uri uri, final long knownLength, final String contentType,
                      final CastClient.Logger logger) {
        this.uri = uri;
        this.knownLength = knownLength;
        this.contentType = contentType;
        this.logger = logger;
    }

    @Override
    public CastProxyServer.Answer open(final String method, final String range)
            throws IOException {
        long start = 0;
        long end = -1; // -1: up to the end
        boolean partial = false;
        final Matcher matcher = range == null ? null : RANGE.matcher(range);
        if (matcher != null && matcher.matches()) {
            partial = true;
            start = Long.parseLong(matcher.group(1));
            if (!matcher.group(2).isEmpty()) {
                end = Long.parseLong(matcher.group(2));
            }
        }
        if (knownLength > 0) {
            if (start >= knownLength) {
                return new CastProxyServer.Answer(416, "Range Not Satisfiable", contentType, "0",
                        "bytes */" + knownLength, "bytes");
            }
            if (end < 0 || end >= knownLength) {
                end = knownLength - 1;
            }
        }

        if ("HEAD".equals(method) && knownLength > 0) {
            return new CastProxyServer.Answer(200, "OK", contentType,
                    String.valueOf(knownLength), null, "bytes");
        }

        final long length = end < 0 ? C.LENGTH_UNSET : end - start + 1;
        final DataSpec spec = new DataSpec.Builder().setUri(uri).setPosition(start)
                .setLength(length).build();
        final HttpDataSource source = factory.createDataSource();
        final DataSourceInputStream body = new DataSourceInputStream(source, spec);
        log("youtube -> bytes " + start + "-" + (end < 0 ? "" : String.valueOf(end)));
        try {
            body.open();
        } catch (final HttpDataSource.InvalidResponseCodeException e) {
            log("youtube <- HTTP " + e.responseCode);
            body.close();
            return new CastProxyServer.Answer(e.responseCode, "Error from YouTube", null, "0",
                    null, "bytes");
        } catch (final IOException e) {
            log("youtube <- " + e);
            body.close();
            throw e;
        }

        long total = knownLength;
        if (total <= 0) {
            total = totalFrom(source.getResponseHeaders());
        }
        if (end < 0 && total > 0) {
            end = total - 1;
        }
        final boolean knownSize = total > 0 && end >= 0;
        log("youtube <- OK" + (knownSize ? " (total " + total + " bytes)" : ""));

        final String contentLength = knownSize ? String.valueOf(end - start + 1) : null;
        final String contentRange = partial && knownSize
                ? "bytes " + start + "-" + end + "/" + total : null;
        return new CastProxyServer.Answer(partial ? 206 : 200,
                partial ? "Partial Content" : "OK", contentType, contentLength, contentRange,
                "bytes").withBody("GET".equals(method) ? body : null,
                "GET".equals(method) ? null : () -> closeQuietly(body));
    }

    private static long totalFrom(final Map<String, List<String>> headers) {
        final List<String> values = headers.get("Content-Range");
        if (values != null && !values.isEmpty()) {
            final Matcher matcher = TOTAL.matcher(values.get(0));
            if (matcher.find()) {
                return Long.parseLong(matcher.group(1));
            }
        }
        return -1;
    }

    private static void closeQuietly(final DataSourceInputStream stream) {
        try {
            stream.close();
        } catch (final IOException ignored) {
            // nothing else to do
        }
    }

    private void log(final String line) {
        if (logger != null) {
            logger.log(line);
        }
    }
}
