package org.schabi.newpipe.util;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.LruCache;
import android.widget.TextView;

import androidx.annotation.Nullable;

import org.json.JSONException;
import org.json.JSONObject;
import org.schabi.newpipe.DownloaderImpl;
import org.schabi.newpipe.extractor.ServiceList;
import org.schabi.newpipe.extractor.downloader.Response;
import org.schabi.newpipe.extractor.exceptions.ReCaptchaException;

import java.io.IOException;
import java.net.URLEncoder;
import java.util.HashSet;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Shows the titles of YouTube videos in the language they were written in. The lists are asked to
 * YouTube in English, the only language the extractor understands, so YouTube translates many
 * titles. The original one of each video that is shown is asked separately, to the "oEmbed"
 * service of YouTube. Until it arrives, or if it cannot be known, the translated one is shown.
 * <p>
 * To be used on the main thread.
 * </p>
 */
public final class OriginalTitles {

    private static final String OEMBED = "https://www.youtube.com/oembed?format=json&url=";
    private static final int CACHE_SIZE = 3000;
    private static final int THREADS = 4;
    // how long to wait before asking again, after YouTube said that there are too many requests
    private static final long PAUSE_MS = 10 * 60 * 1000;

    // the address of each video and its title; the title is empty if it cannot be known
    private static final LruCache<String, String> CACHE = new LruCache<>(CACHE_SIZE);
    private static final Set<String> PENDING = new HashSet<>();
    // the views that are waiting for a title, and the video each of them is showing
    private static final Map<TextView, String> WAITING = new WeakHashMap<>();
    private static final ExecutorService EXECUTOR = Executors.newFixedThreadPool(THREADS);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static volatile long pausedUntil = 0;

    private OriginalTitles() {
    }

    /**
     * Writes the title of a video in a view, replacing it with the original one when known.
     *
     * @param view      where to write the title
     * @param serviceId the service of the video
     * @param url       the address of the video
     * @param title     the title that is already known, possibly translated
     */
    public static void show(final TextView view, final int serviceId,
                            @Nullable final String url, @Nullable final String title) {
        WAITING.remove(view);
        if (url == null || serviceId != ServiceList.YouTube.getServiceId()) {
            view.setText(title);
            return;
        }
        final String original = CACHE.get(url);
        if (original != null) {
            view.setText(original.isEmpty() ? title : original);
            return;
        }
        view.setText(title);
        WAITING.put(view, url);
        if (PENDING.add(url)) {
            EXECUTOR.execute(() -> {
                final String found = fetch(url);
                MAIN.post(() -> deliver(url, found));
            });
        }
    }

    private static void deliver(final String url, @Nullable final String found) {
        PENDING.remove(url);
        if (found != null) {
            CACHE.put(url, found);
        }
        final Iterator<Map.Entry<TextView, String>> iterator = WAITING.entrySet().iterator();
        while (iterator.hasNext()) {
            final Map.Entry<TextView, String> entry = iterator.next();
            if (url.equals(entry.getValue())) {
                final TextView view = entry.getKey();
                if (view != null && found != null && !found.isEmpty()) {
                    view.setText(found);
                }
                iterator.remove();
            }
        }
    }

    // returns null if it is worth trying again later
    @Nullable
    private static String fetch(final String url) {
        if (SystemClock.elapsedRealtime() < pausedUntil) {
            return null;
        }
        try {
            final Response response = DownloaderImpl.getInstance()
                    .get(OEMBED + URLEncoder.encode(url, "UTF-8"));
            final int code = response.responseCode();
            if (code == 200) {
                return new JSONObject(response.responseBody()).optString("title", "");
            }
            // e.g. the videos that cannot be embedded in other sites are refused
            return code == 400 || code == 401 || code == 403 || code == 404 ? "" : null;
        } catch (final ReCaptchaException e) {
            pausedUntil = SystemClock.elapsedRealtime() + PAUSE_MS;
            return null;
        } catch (final IOException | JSONException e) {
            return null;
        }
    }
}
