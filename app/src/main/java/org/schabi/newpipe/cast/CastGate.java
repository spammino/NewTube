package org.schabi.newpipe.cast;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.view.KeyEvent;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.appcompat.app.AlertDialog;

import org.schabi.newpipe.R;
import org.schabi.newpipe.player.playqueue.PlayQueue;
import org.schabi.newpipe.player.playqueue.PlayQueueItem;

import java.util.ArrayList;
import java.util.List;

/**
 * What the rest of the app asks before doing something that would play on the phone: while
 * casting, nothing can be played there.
 */
public final class CastGate {

    private static final double VOLUME_KEY_STEP = 0.05;

    private static boolean asking = false;

    private CastGate() {
    }

    /**
     * To be called before playing videos on the phone. While casting, asks whether to play them
     * on the Chromecast instead; if the video is the one being cast, opens the remote control.
     *
     * @param context where to show the question
     * @param queue   what was going to be played
     * @return true if casting, in which case nothing must be played on the phone
     */
    public static boolean intercept(final Context context, @Nullable final PlayQueue queue) {
        if (!CastSession.isCasting()) {
            return false;
        }
        if (queue == null || queue.getItem() == null) {
            Toast.makeText(context, R.string.cast_active_blocked, Toast.LENGTH_SHORT).show();
            return true;
        }

        final List<PlayQueueItem> items = new ArrayList<>(queue.getStreams());
        final int index = queue.getIndex();
        final PlayQueueItem item = queue.getItem();
        final CastSession cast = CastSession.get();
        if (cast.isCurrent(item.getUrl())) {
            openRemote(context);
            return true;
        }

        final Activity activity = findActivity(context);
        if (activity == null || activity.isFinishing()) {
            Toast.makeText(context, R.string.cast_active_blocked, Toast.LENGTH_SHORT).show();
        } else if (!asking) {
            asking = true;
            new AlertDialog.Builder(activity)
                    .setTitle(R.string.cast_replace_title)
                    .setMessage(activity.getString(R.string.cast_replace_message,
                            item.getTitle(), cast.getDeviceName()))
                    .setPositiveButton(R.string.cast_send, (dialog, which) -> {
                        cast.play(items, index);
                        openRemote(activity);
                    })
                    .setNeutralButton(R.string.cast_remote,
                            (dialog, which) -> openRemote(activity))
                    .setNegativeButton(android.R.string.cancel, null)
                    .setOnDismissListener(dialog -> {
                        asking = false;
                    })
                    .show();
        }
        return true;
    }

    /**
     * To be called before adding videos to the queue of the player of the phone. While casting,
     * they are added to the videos to cast.
     *
     * @param context where to show the confirmation
     * @param queue   the videos to add
     * @param next    whether to add them right after the current one
     * @return true if casting, in which case the player of the phone must be left alone
     */
    public static boolean interceptEnqueue(final Context context,
                                           @Nullable final PlayQueue queue,
                                           final boolean next) {
        if (!CastSession.isCasting()) {
            return false;
        }
        if (queue != null) {
            CastSession.get().enqueue(queue.getStreams(), next);
            Toast.makeText(context, next ? R.string.enqueued_next : R.string.enqueued,
                    Toast.LENGTH_SHORT).show();
        }
        return true;
    }

    /**
     * Makes the volume buttons of the phone change the volume of the Chromecast.
     *
     * @param event the key that was pressed or released
     * @return true if the event was used, and nothing else must be done with it
     */
    public static boolean handleVolumeKey(final KeyEvent event) {
        final int code = event.getKeyCode();
        if (!CastSession.isCasting() || (code != KeyEvent.KEYCODE_VOLUME_UP
                && code != KeyEvent.KEYCODE_VOLUME_DOWN)) {
            return false;
        }
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            final CastSession cast = CastSession.get();
            cast.changeVolume(code == KeyEvent.KEYCODE_VOLUME_UP
                    ? VOLUME_KEY_STEP : -VOLUME_KEY_STEP);
        }
        return true;
    }

    private static void openRemote(final Context context) {
        context.startActivity(CastControlActivity.createIntent(context));
    }

    @Nullable
    private static Activity findActivity(final Context context) {
        Context current = context;
        while (current instanceof ContextWrapper) {
            if (current instanceof Activity) {
                return (Activity) current;
            }
            current = ((ContextWrapper) current).getBaseContext();
        }
        return null;
    }
}
