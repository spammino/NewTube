package org.schabi.newpipe.cast;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.graphics.Bitmap;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.support.v4.media.MediaMetadataCompat;
import android.support.v4.media.session.MediaSessionCompat;
import android.support.v4.media.session.PlaybackStateCompat;

import androidx.annotation.Nullable;
import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.core.app.PendingIntentCompat;
import androidx.core.app.ServiceCompat;
import androidx.media.VolumeProviderCompat;

import org.schabi.newpipe.R;
import org.schabi.newpipe.util.image.CoilHelper;
import org.schabi.newpipe.util.image.ImageStrategy;

import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers;
import io.reactivex.rxjava3.core.Maybe;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.schedulers.Schedulers;

/**
 * Keeps the app, and so the server of the phone, running while casting, even with the screen
 * off. It shows the notification with the controls, and lets the volume buttons of the phone
 * change the volume of the Chromecast.
 */
public final class CastService extends Service implements CastSession.Observer {

    private static final int NOTIFICATION_ID = 123_790;
    private static final String ACTION_PREVIOUS = "org.schabi.newpipe.cast.PREVIOUS";
    private static final String ACTION_PLAY_PAUSE = "org.schabi.newpipe.cast.PLAY_PAUSE";
    private static final String ACTION_NEXT = "org.schabi.newpipe.cast.NEXT";
    private static final String ACTION_STOP = "org.schabi.newpipe.cast.STOP";
    private static final String ACTION_POWER_OFF = "org.schabi.newpipe.cast.POWER_OFF";
    private static final int VOLUME_STEPS = 20;

    private final CastSession cast = CastSession.get();

    private MediaSessionCompat mediaSession;
    private VolumeProviderCompat volumeProvider;
    private PowerManager.WakeLock wakeLock;
    private WifiManager.WifiLock wifiLock;
    private String artUrl;
    private Bitmap art;
    private Disposable artLoading;

    static Intent createIntent(final Context context) {
        return new Intent(context, CastService.class);
    }

    @Override
    @SuppressWarnings("deprecation") // the newer kinds of Wi-Fi lock need newer versions
    public void onCreate() {
        super.onCreate();

        mediaSession = new MediaSessionCompat(this, "NewTubeCast");
        mediaSession.setCallback(new MediaSessionCompat.Callback() {
            @Override
            public void onPlay() {
                cast.resume();
            }

            @Override
            public void onPause() {
                cast.pause();
            }

            @Override
            public void onSkipToNext() {
                cast.next();
            }

            @Override
            public void onSkipToPrevious() {
                cast.previous();
            }

            @Override
            public void onSeekTo(final long positionMs) {
                cast.seekTo(positionMs / 1000.0);
            }

            @Override
            public void onStop() {
                cast.stop();
            }

            @Override
            public void onCustomAction(final String action, final android.os.Bundle extras) {
                if (ACTION_STOP.equals(action)) {
                    cast.stop();
                } else if (ACTION_POWER_OFF.equals(action)) {
                    cast.stop();
                    CastTv.powerOff(CastService.this);
                }
            }
        });

        volumeProvider = new VolumeProviderCompat(
                VolumeProviderCompat.VOLUME_CONTROL_ABSOLUTE, VOLUME_STEPS, volumeStep()) {
            @Override
            public void onAdjustVolume(final int direction) {
                if (direction != 0) {
                    cast.changeVolume(Integer.signum(direction) / (double) VOLUME_STEPS);
                }
            }

            @Override
            public void onSetVolumeTo(final int step) {
                cast.setVolume(step / (double) VOLUME_STEPS);
            }
        };
        mediaSession.setPlaybackToRemote(volumeProvider);
        mediaSession.setActive(true);

        wakeLock = ((PowerManager) getSystemService(POWER_SERVICE))
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "NewTube:cast");
        wakeLock.setReferenceCounted(false);
        wakeLock.acquire();
        wifiLock = ((WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE))
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "NewTube:cast");
        wifiLock.setReferenceCounted(false);
        wifiLock.acquire();

        cast.addObserver(this);
    }

    @Override
    public int onStartCommand(final Intent intent, final int flags, final int startId) {
        // a service started in the foreground must always show its notification
        ServiceCompat.startForeground(this, NOTIFICATION_ID, buildNotification(),
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q
                        ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK : 0);

        final String action = intent == null ? null : intent.getAction();
        if (ACTION_PREVIOUS.equals(action)) {
            cast.previous();
        } else if (ACTION_PLAY_PAUSE.equals(action)) {
            cast.playPause();
        } else if (ACTION_NEXT.equals(action)) {
            cast.next();
        } else if (ACTION_STOP.equals(action)) {
            cast.stop();
        } else if (ACTION_POWER_OFF.equals(action)) {
            cast.stop();
            CastTv.powerOff(this);
        }
        onCastChanged();
        return START_NOT_STICKY;
    }

    @Override
    @SuppressWarnings("MissingPermission") // only updates the notification of the service
    public void onCastChanged() {
        if (!CastSession.isCasting()) {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }
        loadArt();
        updateMediaSession();
        volumeProvider.setCurrentVolume(volumeStep());
        NotificationManagerCompat.from(this).notify(NOTIFICATION_ID, buildNotification());
    }

    private int volumeStep() {
        return (int) Math.round(cast.getVolume() * VOLUME_STEPS);
    }

    private boolean isPlaying() {
        final CastSession.State state = cast.getState();
        return state == CastSession.State.PLAYING || state == CastSession.State.BUFFERING
                || state == CastSession.State.LOADING;
    }

    private void updateMediaSession() {
        final MediaMetadataCompat.Builder metadata = new MediaMetadataCompat.Builder()
                .putString(MediaMetadataCompat.METADATA_KEY_TITLE, cast.getTitle())
                .putString(MediaMetadataCompat.METADATA_KEY_ARTIST, cast.getUploader())
                .putLong(MediaMetadataCompat.METADATA_KEY_DURATION,
                        (long) (cast.getDuration() * 1000));
        if (art != null) {
            metadata.putBitmap(MediaMetadataCompat.METADATA_KEY_ALBUM_ART, art);
        }
        mediaSession.setMetadata(metadata.build());

        long actions = PlaybackStateCompat.ACTION_PLAY | PlaybackStateCompat.ACTION_PAUSE
                | PlaybackStateCompat.ACTION_PLAY_PAUSE | PlaybackStateCompat.ACTION_SEEK_TO
                | PlaybackStateCompat.ACTION_STOP;
        if (cast.hasPrevious()) {
            actions |= PlaybackStateCompat.ACTION_SKIP_TO_PREVIOUS;
        }
        if (cast.hasNext()) {
            actions |= PlaybackStateCompat.ACTION_SKIP_TO_NEXT;
        }
        final boolean moving = cast.getState() == CastSession.State.PLAYING;
        mediaSession.setPlaybackState(new PlaybackStateCompat.Builder()
                .setActions(actions)
                .setState(isPlaying() ? PlaybackStateCompat.STATE_PLAYING
                                : PlaybackStateCompat.STATE_PAUSED,
                        (long) (cast.getPosition() * 1000), moving ? 1 : 0)
                .addCustomAction(ACTION_STOP, getString(R.string.cast_stop),
                        R.drawable.ic_close)
                // the controls of the system, as in Android 13, show the actions of the session
                // and not the ones of the notification
                .addCustomAction(ACTION_POWER_OFF, getString(R.string.cast_power_off),
                        R.drawable.ic_cast_power)
                .build());
    }

    private Notification buildNotification() {
        final PendingIntent open = PendingIntentCompat.getActivity(this, 0,
                CastControlActivity.createIntent(this), PendingIntent.FLAG_UPDATE_CURRENT, false);
        return new NotificationCompat.Builder(this, getString(R.string.notification_channel_id))
                .setSmallIcon(R.drawable.ic_cast)
                .setContentTitle(cast.getTitle())
                .setContentText(getString(R.string.cast_on_device, cast.getDeviceName()))
                .setLargeIcon(art)
                .setContentIntent(open)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .addAction(action(R.drawable.ic_previous, R.string.cast_previous,
                        ACTION_PREVIOUS))
                .addAction(isPlaying()
                        ? action(R.drawable.ic_pause, R.string.pause, ACTION_PLAY_PAUSE)
                        : action(R.drawable.ic_play_arrow, R.string.play, ACTION_PLAY_PAUSE))
                .addAction(action(R.drawable.ic_next, R.string.cast_next, ACTION_NEXT))
                .addAction(action(R.drawable.ic_close, R.string.cast_stop, ACTION_STOP))
                .addAction(action(R.drawable.ic_cast_power, R.string.cast_power_off,
                        ACTION_POWER_OFF))
                .setStyle(new androidx.media.app.NotificationCompat.MediaStyle()
                        .setMediaSession(mediaSession.getSessionToken())
                        .setShowActionsInCompactView(0, 1, 2))
                .build();
    }

    private NotificationCompat.Action action(final int icon, final int title,
                                             final String name) {
        final PendingIntent intent = PendingIntentCompat.getService(this, name.hashCode(),
                createIntent(this).setAction(name), PendingIntent.FLAG_UPDATE_CURRENT, false);
        return new NotificationCompat.Action(icon, getString(title), intent);
    }

    private void loadArt() {
        final String url = ImageStrategy.choosePreferredImage(cast.getThumbnails());
        if (url == null || url.equals(artUrl)) {
            return;
        }
        artUrl = url;
        art = null;
        disposeArtLoading();
        artLoading = Maybe.fromCallable(() -> CoilHelper.INSTANCE.loadBitmapBlocking(this, url))
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(bitmap -> {
                    art = bitmap;
                    if (CastSession.isCasting()) {
                        onCastChanged();
                    }
                }, error -> {
                    // the notification stays without picture
                });
    }

    private void disposeArtLoading() {
        if (artLoading != null) {
            artLoading.dispose();
        }
    }

    @Override
    public void onDestroy() {
        cast.removeObserver(this);
        disposeArtLoading();
        mediaSession.setActive(false);
        mediaSession.release();
        wakeLock.release();
        wifiLock.release();
        super.onDestroy();
    }

    @Nullable
    @Override
    public IBinder onBind(final Intent intent) {
        return null;
    }
}
