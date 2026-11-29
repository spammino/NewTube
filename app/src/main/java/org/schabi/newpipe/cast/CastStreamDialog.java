package org.schabi.newpipe.cast;

import android.app.Activity;
import android.net.Uri;
import android.widget.ArrayAdapter;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import org.schabi.newpipe.R;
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
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Casts the video that is open in the app to a Chromecast: lists the devices found on the network
 * and, once one is chosen, serves the video to it through the small server of the phone.
 * <p>
 * If something goes wrong, a trace of what happened is shown, to help diagnose the problem.
 * </p>
 */
public final class CastStreamDialog {

    private static final String CONTENT_TYPE = "video/mp4";
    private static final long LOG_DELAY_MS = 15_000;
    private static final String MANIFEST_NAME = "manifest.mpd";
    private static final String VIDEO_NAME = "video.mp4";
    private static final String AUDIO_NAME = "audio.m4a";
    // the limits of the first Chromecasts for H.264: 1080p up to 30 fps, 720p up to 60 fps
    private static final int MAX_HEIGHT = 1080;
    private static final int MAX_HEIGHT_HIGH_FPS = 720;
    private static final int HIGH_FPS = 30;

    private static CastClient activeClient;
    private static CastProxyServer activeProxy;

    private CastStreamDialog() {
    }

    /**
     * Shows the list of the Chromecasts of the network.
     *
     * @param activity where to show the dialog
     * @param info     the video to cast
     */
    public static void show(final Activity activity, final StreamInfo info) {
        final List<CastDiscovery.Device> devices = new ArrayList<>();
        final ArrayAdapter<String> adapter =
                new ArrayAdapter<>(activity, android.R.layout.simple_list_item_1);

        final CastDiscovery discovery = new CastDiscovery(activity, found -> {
            devices.clear();
            devices.addAll(found);
            adapter.clear();
            for (final CastDiscovery.Device device : found) {
                adapter.add(device.name);
            }
            adapter.notifyDataSetChanged();
        });

        final AlertDialog dialog = new AlertDialog.Builder(activity)
                .setTitle(R.string.cast_stream_title)
                .setAdapter(adapter, (d, which) -> startCast(activity, devices.get(which), info))
                .setNeutralButton(R.string.cast_test_stop,
                        (d, which) -> new Thread(CastStreamDialog::stopActive, "cast-stop")
                                .start())
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialog.setOnDismissListener(d -> discovery.stop());
        discovery.start();
        dialog.show();
    }

    private static void startCast(final Activity activity, final CastDiscovery.Device device,
                                  final StreamInfo info) {
        final StringBuffer trace = new StringBuffer();
        final long start = System.currentTimeMillis();
        final CastClient.Logger logger = line -> trace.append('+')
                .append(System.currentTimeMillis() - start).append("ms ")
                .append(line).append("\n\n");
        final AtomicBoolean problem = new AtomicBoolean(false);

        describeStreams(info, trace);
        final DashStreams dash = pickDashStreams(activity, info);
        final VideoStream muxed = dash == null ? pickStream(info) : null;
        if (dash == null && muxed == null) {
            trace.append("No usable stream was found.\n\n");
            toast(activity, activity.getString(R.string.cast_stream_no_stream));
            CastTestDialog.showTrace(activity, trace.toString());
            return;
        }
        final String resolution = dash == null
                ? muxed.getResolution() : dash.video.getResolution();
        final String contentType = dash == null ? CONTENT_TYPE : CastDashManifest.CONTENT_TYPE;
        if (dash == null) {
            trace.append("Chosen stream: ").append(resolution).append("\n\n");
        } else {
            trace.append("Chosen streams (DASH): video ").append(resolution).append(' ')
                    .append(dash.video.getCodec()).append(", audio ")
                    .append(dash.audio.getCodec()).append(' ')
                    .append(dash.audio.getAverageBitrate()).append(" kbps\n\n");
        }
        final AtomicBoolean played = new AtomicBoolean(false);

        final CastClient.Listener listener = new CastClient.Listener() {
            private String lastShown = "";

            @Override
            public void onMediaStatus(final CastClient.MediaStatus status) {
                final String text = status.toString();
                if (text.equals(lastShown)) {
                    return;
                }
                lastShown = text;
                if ("PLAYING".equals(status.playerState)) {
                    played.set(true);
                }
                if ("IDLE".equals(status.playerState) && "ERROR".equals(status.idleReason)) {
                    problem.set(true);
                    toast(activity, activity.getString(R.string.cast_test_status, text));
                }
            }

            @Override
            public void onClosed(final IOException reason) {
                trace.append("(connection closed: ").append(reason).append(")\n\n");
            }
        };

        new Thread(() -> {
            try {
                stopActive();
                final CastClient client = CastClient.connect(device.host, device.port, listener,
                        logger, false);
                final CastProxyServer proxy = dash == null
                        ? CastProxyServer.start(youtubeSource(muxed.getContent(),
                                muxed.getItagItem(), CONTENT_TYPE, logger), logger)
                        : startDashProxy(info.getDuration(), dash, logger);
                setActive(client, proxy);
                client.launchDefaultReceiver();
                client.load(proxy.getUrl(client.getLocalAddress()), contentType, true, 0);
                toast(activity, activity.getString(R.string.cast_test_started, device.name
                        + " (" + resolution + ")"));
            } catch (final IOException e) {
                problem.set(true);
                trace.append("ERROR: ").append(e).append("\n\n");
                stopActive();
                toast(activity, activity.getString(R.string.cast_test_failed, e.toString()));
            }

            try {
                Thread.sleep(LOG_DELAY_MS); // let the Chromecast report what happens next
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            }
            if (problem.get() || !played.get()) {
                CastTestDialog.showTrace(activity, trace.toString());
            }
        }, "cast-stream").start();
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

    /**
     * Chooses the separate streams to cast: the best H.264 video that every Chromecast can play,
     * and the AAC audio in the track that the app prefers.
     *
     * @param activity used to read the audio preferences
     * @param info     the video
     * @return the streams, or null if they cannot be used
     */
    private static DashStreams pickDashStreams(final Activity activity, final StreamInfo info) {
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
                ? -1 : ListHelper.getDefaultAudioFormat(activity, audios);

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
                "video/mp4", logger));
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
    private static VideoStream pickStream(final StreamInfo info) {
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

    private static void describeStreams(final StreamInfo info, final StringBuffer trace) {
        trace.append("Streams with video and audio: ").append(info.getVideoStreams().size())
                .append(", video only: ").append(info.getVideoOnlyStreams().size())
                .append(", audio only: ").append(info.getAudioStreams().size()).append("\n");
        for (final VideoStream stream : info.getVideoStreams()) {
            trace.append(" - ").append(stream.getResolution()).append(' ')
                    .append(stream.getFormat() == null ? "?" : stream.getFormat().getName())
                    .append(' ').append(stream.getDeliveryMethod())
                    .append(stream.isUrl() ? "" : " (not a plain address)").append("\n");
        }
        trace.append("\n");
    }

    private static synchronized void setActive(final CastClient client,
                                               final CastProxyServer proxy) {
        activeClient = client;
        activeProxy = proxy;
    }

    private static synchronized void stopActive() {
        if (activeClient != null) {
            activeClient.stopReceiver();
            activeClient.close();
            activeClient = null;
        }
        if (activeProxy != null) {
            activeProxy.stop();
            activeProxy = null;
        }
    }

    private static void toast(final Activity activity, final String message) {
        activity.runOnUiThread(() -> Toast.makeText(activity, message, Toast.LENGTH_LONG).show());
    }
}
