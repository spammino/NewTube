package org.schabi.newpipe.cast;

import android.content.Context;
import android.net.Uri;

import org.schabi.newpipe.extractor.MediaFormat;
import org.schabi.newpipe.extractor.services.youtube.ItagItem;
import org.schabi.newpipe.extractor.stream.AudioStream;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.StreamType;
import org.schabi.newpipe.extractor.stream.VideoStream;
import org.schabi.newpipe.util.ListHelper;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Chooses what to cast of a video, and starts the server of the phone that serves it. */
final class CastMedia {

    private static final String MP4_TYPE = "video/mp4";
    private static final String MANIFEST_NAME = "manifest.mpd";
    private static final String VIDEO_NAME = "video.mp4";
    private static final String AUDIO_NAME = "audio.m4a";
    // the limits of the first Chromecasts for H.264: 1080p up to 30 fps, 720p up to 60 fps
    private static final int MAX_HEIGHT = 1080;
    private static final int MAX_HEIGHT_HIGH_FPS = 720;
    private static final int HIGH_FPS = 30;

    /** What has to be given to the Chromecast. */
    static final class Prepared {
        final CastProxyServer proxy;
        final String contentType;

        private Prepared(final CastProxyServer proxy, final String contentType) {
            this.proxy = proxy;
            this.contentType = contentType;
        }
    }

    private CastMedia() {
    }

    /**
     * Starts serving a video.
     *
     * @param context used to read the audio preferences
     * @param info    the video
     * @param logger  receives a trace of what happens
     * @return what to give to the Chromecast, or null if no stream of the video can be used
     * @throws IOException if the server cannot be started
     */
    static Prepared prepare(final Context context, final StreamInfo info,
                            final CastClient.Logger logger) throws IOException {
        describeStreams(info, logger);

        final DashStreams dash = pickDashStreams(context, info);
        if (dash != null) {
            logger.log("Chosen streams (DASH): video " + dash.video.getResolution() + ' '
                    + dash.video.getCodec() + ", audio " + dash.audio.getCodec() + ' '
                    + dash.audio.getAverageBitrate() + " kbps");
            return new Prepared(startDashProxy(info.getDuration(), dash, logger),
                    CastDashManifest.CONTENT_TYPE);
        }

        final VideoStream muxed = pickMuxedStream(info);
        if (muxed == null) {
            return null;
        }
        logger.log("Chosen stream: " + muxed.getResolution());
        return new Prepared(CastProxyServer.start(youtubeSource(muxed.getContent(),
                muxed.getItagItem(), MP4_TYPE, logger), logger), MP4_TYPE);
    }

    /** A video-only and an audio-only stream, to be played together. */
    private static final class DashStreams {
        private final VideoStream video;
        private final AudioStream audio;

        private DashStreams(final VideoStream video, final AudioStream audio) {
            this.video = video;
            this.audio = audio;
        }
    }

    private static DashStreams pickDashStreams(final Context context, final StreamInfo info) {
        if (info.getStreamType() != StreamType.VIDEO_STREAM || info.getDuration() <= 0) {
            return null;
        }

        VideoStream video = null;
        for (final VideoStream stream : info.getVideoOnlyStreams()) {
            if (!isUsableVideo(stream)) {
                continue;
            }
            if (video == null || height(stream) > height(video)
                    || (height(stream) == height(video) && stream.getFps() > video.getFps())) {
                video = stream;
            }
        }

        final List<AudioStream> audios = new ArrayList<>();
        for (final AudioStream stream : info.getAudioStreams()) {
            if (isUsableAudio(stream)) {
                audios.add(stream);
            }
        }
        final int audio = audios.isEmpty()
                ? -1 : ListHelper.getDefaultAudioFormat(context, audios);

        return video == null || audio < 0 ? null : new DashStreams(video, audios.get(audio));
    }

    private static boolean isUsableVideo(final VideoStream stream) {
        final String codec = stream.getCodec();
        final int maxHeight = stream.getFps() > HIGH_FPS ? MAX_HEIGHT_HIGH_FPS : MAX_HEIGHT;
        return stream.isUrl() && stream.getDeliveryMethod() == DeliveryMethod.PROGRESSIVE_HTTP
                && stream.getFormat() == MediaFormat.MPEG_4
                && codec != null && codec.startsWith("avc1")
                && height(stream) > 0 && height(stream) <= maxHeight
                && stream.getInitEnd() > 0 && stream.getIndexEnd() > 0;
    }

    private static boolean isUsableAudio(final AudioStream stream) {
        final String codec = stream.getCodec();
        return stream.isUrl() && stream.getDeliveryMethod() == DeliveryMethod.PROGRESSIVE_HTTP
                && stream.getFormat() == MediaFormat.M4A
                && codec != null && codec.startsWith("mp4a")
                && stream.getInitEnd() > 0 && stream.getIndexEnd() > 0;
    }

    private static CastProxyServer startDashProxy(final long duration, final DashStreams dash,
                                                  final CastClient.Logger logger)
            throws IOException {
        final VideoStream video = dash.video;
        final AudioStream audio = dash.audio;
        final ItagItem audioItag = audio.getItagItem();
        final String manifest = CastDashManifest.build(duration,
                new CastDashManifest.Track(VIDEO_NAME, video.getCodec(), video.getBitrate(),
                        video.getInitStart(), video.getInitEnd(),
                        video.getIndexStart(), video.getIndexEnd()),
                video.getWidth(), video.getHeight(), video.getFps(),
                new CastDashManifest.Track(AUDIO_NAME, audio.getCodec(), audio.getBitrate(),
                        audio.getInitStart(), audio.getInitEnd(),
                        audio.getIndexStart(), audio.getIndexEnd()),
                audioItag == null ? 0 : audioItag.getSampleRate(),
                audioItag == null ? 0 : audioItag.getAudioChannels());

        final Map<String, CastProxyServer.Source> files = new HashMap<>();
        files.put(MANIFEST_NAME, new CastProxyServer.BytesSource(
                manifest.getBytes(StandardCharsets.UTF_8), CastDashManifest.CONTENT_TYPE));
        files.put(VIDEO_NAME, youtubeSource(video.getContent(), video.getItagItem(),
                MP4_TYPE, logger));
        files.put(AUDIO_NAME, youtubeSource(audio.getContent(), audioItag,
                "audio/mp4", logger));
        return CastProxyServer.start(files, MANIFEST_NAME, logger);
    }

    private static CastProxyServer.Source youtubeSource(final String url, final ItagItem itag,
                                                        final String contentType,
                                                        final CastClient.Logger logger) {
        return new CastYoutubeSource(Uri.parse(url),
                itag == null ? 0 : itag.getContentLength(), contentType, logger);
    }

    /**
     * Chooses the stream to cast when the separate ones cannot be used: the best one that
     * has video and audio together, in the MP4 format and at a normal address, which every
     * Chromecast can play.
     *
     * @param info the video
     * @return the stream, or null if there is none that can be used
     */
    private static VideoStream pickMuxedStream(final StreamInfo info) {
        VideoStream best = null;
        for (final VideoStream stream : info.getVideoStreams()) {
            if (stream.isVideoOnly() || !stream.isUrl()
                    || stream.getDeliveryMethod() != DeliveryMethod.PROGRESSIVE_HTTP
                    || stream.getFormat() != MediaFormat.MPEG_4) {
                continue;
            }
            if (best == null || height(stream) > height(best)) {
                best = stream;
            }
        }
        return best;
    }

    private static int height(final VideoStream stream) {
        final String resolution = stream.getResolution();
        final StringBuilder digits = new StringBuilder();
        for (int i = 0; i < resolution.length() && Character.isDigit(resolution.charAt(i)); i++) {
            digits.append(resolution.charAt(i));
        }
        return digits.length() == 0 ? 0 : Integer.parseInt(digits.toString());
    }

    private static void describeStreams(final StreamInfo info, final CastClient.Logger logger) {
        logger.log("Streams with video and audio: " + info.getVideoStreams().size()
                + ", video only: " + info.getVideoOnlyStreams().size()
                + ", audio only: " + info.getAudioStreams().size());
    }
}
