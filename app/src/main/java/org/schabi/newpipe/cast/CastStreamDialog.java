package org.schabi.newpipe.cast;

import android.app.Activity;
import android.widget.ArrayAdapter;

import androidx.appcompat.app.AlertDialog;

import org.schabi.newpipe.R;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.player.helper.PlayerHolder;
import org.schabi.newpipe.player.playqueue.PlayQueueItem;

import java.util.ArrayList;
import java.util.List;

/**
 * Starts casting the video that is open in the app: lists the Chromecasts found on the network
 * and, once one is chosen, closes the player of the phone and opens the remote control.
 */
public final class CastStreamDialog {

    private CastStreamDialog() {
    }

    /**
     * Shows the list of the Chromecasts of the network.
     *
     * @param activity     where to show the dialog
     * @param items        the videos that can be reached with "previous" and "next"
     * @param index        which of them to cast
     * @param info         the details of that video
     * @param startSeconds where to start from
     */
    public static void show(final Activity activity, final List<PlayQueueItem> items,
                            final int index, final StreamInfo info,
                            final double startSeconds) {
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
                .setAdapter(adapter, (d, which) -> {
                    CastSession.get().start(activity, devices.get(which), items, index, info,
                            startSeconds);
                    // nothing must keep playing on the phone
                    PlayerHolder.getInstance().stopService();
                    activity.startActivity(CastControlActivity.createIntent(activity));
                })
                .setNegativeButton(android.R.string.cancel, null)
                .create();
        dialog.setOnDismissListener(d -> discovery.stop());
        discovery.start();
        dialog.show();
    }
}
