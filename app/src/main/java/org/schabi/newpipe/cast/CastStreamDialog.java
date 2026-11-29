package org.schabi.newpipe.cast;

import android.app.Activity;
import android.net.Uri;
import android.widget.ArrayAdapter;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;

import org.schabi.newpipe.R;
import org.schabi.newpipe.extractor.MediaFormat;
import org.schabi.newpipe.extractor.services.youtube.ItagItem;
import org.schabi.newpipe.extractor.stream.DeliveryMethod;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.extractor.stream.VideoStream;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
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
    private static final long LOG_DELAY_MS = 6000;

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
        final VideoStream stream = pickStream(info);
        if (stream == null) {
            trace.append("No usable stream with audio and video was found.\n\n");
            toast(activity, activity.getString(R.string.cast_stream_no_stream));
            CastTestDialog.showTrace(activity, trace.toString());
            return;
        }
        trace.append("Chosen stream: ").append(stream.getResolution()).append("\n\n");

        final CastClient.Listener listener = new CastClient.Listener() {
            private String lastShown = "";

            @Override
            public void onMediaStatus(final CastClient.MediaStatus status) {
                final String text = status.toString();
                if (text.equals(lastShown)) {
                    return;
                }
                lastShown = text;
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
                final ItagItem itag = stream.getItagItem();
                final CastProxyServer proxy = CastProxyServer.start(
                        new CastYoutubeSource(Uri.parse(stream.getContent()),
                                itag == null ? 0 : itag.getContentLength(), CONTENT_TYPE, logger),
                        logger);
                setActive(client, proxy);
                client.launchDefaultReceiver();
                client.load(proxy.getUrl(client.getLocalAddress()), CONTENT_TYPE, true, 0);
                toast(activity, activity.getString(R.string.cast_test_started, device.name
                        + " (" + stream.getResolution() + ")"));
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
            if (problem.get()) {
                CastTestDialog.showTrace(activity, trace.toString());
            }
        }, "cast-stream").start();
    }

    /**
     * Chooses the stream to cast: the best one that has video and audio together, in the MP4
     * format and at a normal address, which every Chromecast can play.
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
