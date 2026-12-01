package org.schabi.newpipe.cast;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.widget.Toast;

import androidx.annotation.Nullable;
import androidx.core.content.ContextCompat;
import androidx.preference.PreferenceManager;

import org.schabi.newpipe.R;
import org.schabi.newpipe.extractor.Image;
import org.schabi.newpipe.extractor.stream.StreamInfo;
import org.schabi.newpipe.local.history.HistoryRecordManager;
import org.schabi.newpipe.player.playqueue.PlayQueue;
import org.schabi.newpipe.player.playqueue.PlayQueueItem;
import org.schabi.newpipe.player.playqueue.StaticPlayQueue;
import org.schabi.newpipe.util.ExtractorHelper;
import org.schabi.newpipe.util.image.ImageStrategy;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import io.reactivex.rxjava3.android.schedulers.AndroidSchedulers;
import io.reactivex.rxjava3.disposables.Disposable;
import io.reactivex.rxjava3.schedulers.Schedulers;

/**
 * The cast that is going on, if any: the connection with the Chromecast, the videos to play and
 * the state of the playback. There is only one for the whole app, which stays alive when the
 * screens that control it are closed.
 * <p>
 * All the methods must be called on the main thread. What blocks is done on another thread.
 * </p>
 */
public final class CastSession {

    /** What the Chromecast is doing. */
    public enum State { IDLE, LOADING, BUFFERING, PLAYING, PAUSED, FINISHED, ERROR }

    /** Is told, on the main thread, that something changed. */
    public interface Observer {
        void onCastChanged();
    }

    /** The page of a video, to be shown again when the cast stops. */
    public static final class ReturnPage {
        public final int serviceId;
        public final String url;
        public final String title;
        public final PlayQueue queue;

        private ReturnPage(final int serviceId, final String url, final String title,
                           final PlayQueue queue) {
            this.serviceId = serviceId;
            this.url = url;
            this.title = title;
            this.queue = queue;
        }
    }

    private static final long POLL_PERIOD_MS = 4000;
    // a video stopped this close to its end counts as watched to the end
    private static final double END_MARGIN_SECONDS = 5;
    private static final double DEFAULT_VOLUME = 0.5;

    private static final CastSession INSTANCE = new CastSession();

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final List<Observer> observers = new CopyOnWriteArrayList<>();
    private final List<PlayQueueItem> queue = new ArrayList<>();
    private final Runnable poll = this::pollStatus;

    private Context appContext;
    private boolean active = false;
    // changes at every new connection, to ignore what comes from the old ones
    private volatile int connectionNumber = 0;
    // changes at every new video, to ignore what comes from the old ones
    private volatile int loadNumber = 0;
    private ExecutorService executor;
    private volatile CastClient client;
    private CastProxyServer proxy;
    private Disposable fetching;
    private ReturnPage returnPage;

    private String deviceName = "";
    private int index = 0;
    private StreamInfo info;
    private State state = State.IDLE;
    private boolean loading = false;
    private int mediaSessionId = -1;
    private double position = 0;
    private long positionTime = 0;
    private double duration = 0;
    private double volume = -1;

    private CastSession() {
    }

    public static CastSession get() {
        return INSTANCE;
    }

    /**
     * Tells whether the app is casting, in which case it must not play anything on the phone.
     *
     * @return true from the moment a Chromecast is chosen until the cast is stopped
     */
    public static boolean isCasting() {
        return INSTANCE.active;
    }

    public void addObserver(final Observer observer) {
        observers.add(observer);
    }

    public void removeObserver(final Observer observer) {
        observers.remove(observer);
    }

    /**
     * Connects to a Chromecast and plays a video on it.
     *
     * @param context      any context
     * @param device       the Chromecast
     * @param items        the videos that can be reached with "previous" and "next"
     * @param startIndex   which of them to play
     * @param startInfo    the details of that video if already known, or null
     * @param startSeconds where to start from
     */
    public void start(final Context context, final CastDiscovery.Device device,
                      final List<PlayQueueItem> items, final int startIndex,
                      final StreamInfo startInfo, final double startSeconds) {
        end();
        returnPage = null; // another cast starts, there is nothing to go back to
        appContext = context.getApplicationContext();
        active = true;
        final int connection = ++connectionNumber;
        executor = Executors.newSingleThreadExecutor();
        deviceName = device.name;
        volume = -1;

        final CastClient.Listener listener = new CastClient.Listener() {
            @Override
            public void onMediaStatus(final CastClient.MediaStatus status) {
                post(connection, () -> applyStatus(status));
            }

            @Override
            public void onClosed(final IOException reason) {
                post(connection, () -> end());
            }

            @Override
            public void onReceiverClosed() {
                post(connection, () -> end());
            }

            @Override
            public void onVolume(final double level) {
                post(connection, () -> {
                    volume = level;
                    notifyObservers();
                });
            }
        };

        // the first task of the executor: the videos are loaded after it
        executor.execute(() -> {
            try {
                final CastClient newClient =
                        CastClient.connect(device.host, device.port, listener);
                if (connection != connectionNumber) {
                    newClient.close();
                    return;
                }
                client = newClient;
                newClient.launchDefaultReceiver();
            } catch (final IOException e) {
                post(connection, () -> {
                    fail(e.toString());
                    end();
                });
            }
        });

        ContextCompat.startForegroundService(appContext,
                CastService.createIntent(appContext));
        play(items, startIndex, startInfo, startSeconds);
    }

    /**
     * Plays another video on the Chromecast that is already connected.
     *
     * @param items      the videos that can be reached with "previous" and "next"
     * @param startIndex which of them to play
     */
    public void play(final List<PlayQueueItem> items, final int startIndex) {
        if (active && !queue.isEmpty()) {
            savePosition();
        }
        play(items, startIndex, null, 0);
    }

    private void play(final List<PlayQueueItem> items, final int startIndex,
                      final StreamInfo startInfo, final double startSeconds) {
        if (!active || items.isEmpty()) {
            return;
        }
        final List<PlayQueueItem> copy = new ArrayList<>(items);
        queue.clear();
        queue.addAll(copy);
        index = Math.max(0, Math.min(startIndex, queue.size() - 1));
        load(startInfo, startSeconds);
    }

    /**
     * Adds videos to the ones to play.
     *
     * @param items the videos
     * @param next  whether to add them right after the current one, instead of at the end
     */
    public void enqueue(final List<PlayQueueItem> items, final boolean next) {
        if (next && !queue.isEmpty()) {
            queue.addAll(index + 1, items);
        } else {
            queue.addAll(items);
        }
        notifyObservers();
    }

    private void load(final StreamInfo knownInfo, final double startSeconds) {
        final int number = ++loadNumber;
        if (fetching != null) {
            fetching.dispose();
        }
        final PlayQueueItem item = queue.get(index);
        info = knownInfo;
        loading = true;
        mediaSessionId = -1;
        state = State.LOADING;
        duration = item.getDuration();
        setPosition(startSeconds);
        mainHandler.removeCallbacks(poll);
        notifyObservers();

        if (knownInfo != null) {
            send(number, knownInfo, startSeconds);
            return;
        }
        fetching = ExtractorHelper.getStreamInfo(item.getServiceId(), item.getUrl(), false)
                .subscribeOn(Schedulers.io())
                .observeOn(AndroidSchedulers.mainThread())
                .subscribe(result -> {
                    if (number == loadNumber) {
                        info = result;
                        notifyObservers();
                        send(number, result, startSeconds);
                    }
                }, error -> {
                    if (number == loadNumber) {
                        fail(error.toString());
                    }
                });
    }

    private void send(final int number, final StreamInfo video, final double startSeconds) {
        final int connection = connectionNumber;
        executor.execute(() -> {
            final CastClient current = client;
            if (number != loadNumber || current == null) {
                return;
            }
            try {
                final CastMedia.Prepared prepared = CastMedia.prepare(appContext, video);
                if (prepared == null) {
                    post(connection, () -> {
                        if (number == loadNumber) {
                            fail(appContext.getString(R.string.cast_stream_no_stream));
                        }
                    });
                    return;
                }
                final CastProxyServer newProxy = prepared.proxy;
                // the proxy has to be known before loading, so that it is stopped in any case
                mainHandler.post(() -> replaceProxy(number, newProxy));
                final CastClient.MediaStatus first = current.load(
                        newProxy.getUrl(current.getLocalAddress()), prepared.contentType, true,
                        startSeconds, CastClient.metadata(video.getName(),
                                video.getUploaderName(), thumbnailOf(video.getThumbnails())));
                post(connection, () -> {
                    if (number == loadNumber) {
                        loading = false;
                        state = State.BUFFERING;
                        if (first != null) {
                            mediaSessionId = first.mediaSessionId;
                            applyStatus(first);
                        }
                        schedulePoll();
                        notifyObservers();
                    }
                });
            } catch (final IOException | RuntimeException e) {
                post(connection, () -> {
                    if (number == loadNumber) {
                        fail(e.toString());
                    }
                });
            }
        });
    }

    private void replaceProxy(final int number, final CastProxyServer newProxy) {
        if (number != loadNumber) {
            newProxy.stop();
            return;
        }
        if (proxy != null) {
            proxy.stop();
        }
        proxy = newProxy;
    }

    private static String thumbnailOf(final List<Image> thumbnails) {
        return ImageStrategy.choosePreferredImage(thumbnails);
    }

    private void applyStatus(final CastClient.MediaStatus status) {
        if (loading || (mediaSessionId >= 0 && status.mediaSessionId != mediaSessionId)
                || state == State.FINISHED) {
            return; // about another video, or already handled
        }
        mediaSessionId = status.mediaSessionId;
        if (status.duration > 0) {
            duration = status.duration;
        }
        switch (status.playerState) {
            case "PLAYING":
                state = State.PLAYING;
                setPosition(status.currentTime);
                break;
            case "PAUSED":
                state = State.PAUSED;
                setPosition(status.currentTime);
                break;
            case "BUFFERING":
                state = State.BUFFERING;
                setPosition(status.currentTime);
                break;
            case "IDLE":
                if ("FINISHED".equals(status.idleReason)) {
                    state = State.FINISHED;
                    setPosition(duration);
                    if (hasNext()) {
                        next();
                        return;
                    }
                } else if ("ERROR".equals(status.idleReason)) {
                    fail(status.toString());
                    return;
                } else if ("CANCELLED".equals(status.idleReason)) {
                    setPosition(getPosition());
                    state = State.FINISHED;
                }
                break;
            default:
                break;
        }
        notifyObservers();
    }

    private void schedulePoll() {
        mainHandler.removeCallbacks(poll);
        mainHandler.postDelayed(poll, POLL_PERIOD_MS);
    }

    // the Chromecast only reports the changes, so it is asked from time to time
    private void pollStatus() {
        if (!active || loading || state == State.FINISHED || state == State.ERROR) {
            return;
        }
        command(CastClient::requestStatus);
        schedulePoll();
    }

    /** Something that is asked to the Chromecast. */
    private interface Command {
        void run(CastClient target) throws IOException;
    }

    private void command(final Command command) {
        if (!active) {
            return;
        }
        executor.execute(() -> {
            final CastClient current = client;
            if (current == null) {
                return;
            }
            try {
                command.run(current);
            } catch (final IOException ignored) {
                // if the connection is lost, its listener ends the cast
            }
        });
    }

    /** Pauses or resumes; a video that ended starts again. */
    public void playPause() {
        if (state == State.PLAYING || state == State.BUFFERING) {
            pause();
        } else {
            resume();
        }
    }

    /** Resumes the playback; a video that ended, or failed, starts again. */
    public void resume() {
        if (!active || loading) {
            return;
        }
        if (state == State.FINISHED || state == State.ERROR) {
            load(info, 0);
        } else if (state == State.PAUSED) {
            state = State.PLAYING;
            setPosition(position);
            command(CastClient::play);
            notifyObservers();
        }
    }

    /** Pauses the playback. */
    public void pause() {
        if (!active || loading
                || (state != State.PLAYING && state != State.BUFFERING)) {
            return;
        }
        setPosition(getPosition());
        state = State.PAUSED;
        command(CastClient::pause);
        notifyObservers();
    }

    /**
     * Moves to a point of the video.
     *
     * @param seconds the point
     */
    public void seekTo(final double seconds) {
        if (!active || loading || state == State.FINISHED || state == State.ERROR) {
            return;
        }
        final double target = Math.max(0,
                duration > 0 ? Math.min(seconds, duration - 1) : seconds);
        setPosition(target);
        command(current -> current.seek(target));
        notifyObservers();
    }

    public void seekBy(final double seconds) {
        seekTo(getPosition() + seconds);
    }

    public boolean hasNext() {
        return index + 1 < queue.size();
    }

    public boolean hasPrevious() {
        return index > 0;
    }

    /** Plays the following video of the list, if there is one. */
    public void next() {
        if (active && hasNext()) {
            savePosition();
            index++;
            load(null, 0);
        }
    }

    /** Plays the preceding video of the list, if there is one. */
    public void previous() {
        if (active && hasPrevious()) {
            savePosition();
            index--;
            load(null, 0);
        }
    }

    /**
     * Sets the volume of the Chromecast.
     *
     * @param level from 0.0 to 1.0
     */
    public void setVolume(final double level) {
        final double target = Math.max(0, Math.min(level, 1));
        volume = target;
        command(current -> current.setVolume(target));
        notifyObservers();
    }

    public void changeVolume(final double delta) {
        setVolume(getVolume() + delta);
    }

    public double getVolume() {
        return volume < 0 ? DEFAULT_VOLUME : volume;
    }

    public boolean isVolumeKnown() {
        return volume >= 0;
    }

    /** Stops the cast: the Chromecast goes back to its home screen. */
    public void stop() {
        end();
    }

    /**
     * Returns, only once, the page of the video that was being cast when the cast stopped.
     *
     * @return the page, or null if there is none or it was already returned
     */
    @Nullable
    public ReturnPage takeReturnPage() {
        final ReturnPage page = returnPage;
        returnPage = null;
        return page;
    }

    private void end() {
        if (!active) {
            return;
        }
        if (!queue.isEmpty()) {
            final double reached = savePosition();
            final PlayQueueItem current = queue.get(index);
            final PlayQueue phoneQueue = new StaticPlayQueue(new ArrayList<>(queue), index);
            // so that the phone starts from here, also if the watch history is disabled
            if (duration > 0 && reached >= 1 && !isAtEnd(reached)) {
                phoneQueue.setRecovery(index, (long) (reached * 1000));
            } else {
                phoneQueue.unsetRecovery(index);
            }
            returnPage = new ReturnPage(current.getServiceId(), current.getUrl(), getTitle(),
                    phoneQueue);
        }
        active = false;
        connectionNumber++;
        loadNumber++;
        loading = false;
        mainHandler.removeCallbacks(poll);
        if (fetching != null) {
            fetching.dispose();
            fetching = null;
        }
        if (state != State.ERROR) {
            state = State.IDLE;
        }
        final CastClient oldClient = client;
        final CastProxyServer oldProxy = proxy;
        client = null;
        proxy = null;
        executor.shutdown();
        // not on the executor, which may be busy waiting for the Chromecast
        new Thread(() -> {
            if (oldClient != null) {
                oldClient.stopReceiver();
                oldClient.close();
            }
            if (oldProxy != null) {
                oldProxy.stop();
            }
        }, "cast-stop").start();
        notifyObservers();
    }

    private boolean isAtEnd(final double seconds) {
        return duration > 0 && seconds >= duration - END_MARGIN_SECONDS;
    }

    // writes in the history where the current video got to, as the player of the phone does
    private double savePosition() {
        final double reached = getPosition();
        if (info != null && info.getDuration() > 0
                && PreferenceManager.getDefaultSharedPreferences(appContext).getBoolean(
                        appContext.getString(R.string.enable_watch_history_key), true)) {
            final long millis = isAtEnd(reached)
                    ? (info.getDuration() + 1) * 1000 : (long) (reached * 1000);
            new HistoryRecordManager(appContext).saveStreamState(info, millis)
                    .onErrorComplete()
                    .subscribe();
        }
        return reached;
    }

    private void fail(final String reason) {
        setPosition(getPosition());
        loading = false;
        state = State.ERROR;
        Toast.makeText(appContext, appContext.getString(R.string.cast_failed, reason),
                Toast.LENGTH_LONG).show();
        notifyObservers();
    }

    private void post(final int connection, final Runnable runnable) {
        mainHandler.post(() -> {
            if (connection == connectionNumber) {
                runnable.run();
            }
        });
    }

    private void setPosition(final double seconds) {
        position = seconds;
        positionTime = SystemClock.elapsedRealtime();
    }

    /**
     * Returns where the playback is, estimating what passed since the last report.
     *
     * @return the position in seconds
     */
    public double getPosition() {
        if (state != State.PLAYING) {
            return position;
        }
        final double now = position + (SystemClock.elapsedRealtime() - positionTime) / 1000.0;
        return duration > 0 ? Math.min(now, duration) : now;
    }

    public double getDuration() {
        return Math.max(duration, 0);
    }

    public State getState() {
        return state;
    }

    public String getDeviceName() {
        return deviceName;
    }

    public String getTitle() {
        if (info != null) {
            return info.getName();
        }
        return queue.isEmpty() ? "" : queue.get(index).getTitle();
    }

    public String getUploader() {
        if (info != null) {
            return info.getUploaderName();
        }
        return queue.isEmpty() ? "" : queue.get(index).getUploader();
    }

    public List<Image> getThumbnails() {
        if (info != null) {
            return info.getThumbnails();
        }
        return queue.isEmpty() ? Collections.emptyList() : queue.get(index).getThumbnails();
    }

    /**
     * Tells whether a video is the one that is being cast.
     *
     * @param url the address of the video
     * @return true if it is
     */
    public boolean isCurrent(final String url) {
        if (!active || queue.isEmpty()) {
            return false;
        }
        return queue.get(index).getUrl().equals(url)
                || (info != null
                && (info.getUrl().equals(url) || info.getOriginalUrl().equals(url)));
    }

    private void notifyObservers() {
        for (final Observer observer : observers) {
            observer.onCastChanged();
        }
    }
}
