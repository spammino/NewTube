package org.schabi.newpipe.cast;

import android.annotation.SuppressLint;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.GestureDetector;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.widget.SeekBar;

import androidx.activity.OnBackPressedCallback;
import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.appcompat.app.AppCompatActivity;

import org.schabi.newpipe.MainActivity;
import org.schabi.newpipe.R;
import org.schabi.newpipe.databinding.ActivityCastControlBinding;
import org.schabi.newpipe.util.Localization;
import org.schabi.newpipe.util.ServiceHelper;
import org.schabi.newpipe.util.ThemeHelper;
import org.schabi.newpipe.util.image.CoilHelper;
import org.schabi.newpipe.util.image.ImageStrategy;

/**
 * The remote control of the cast: previous and next video, ten seconds back and forth with a
 * double tap on the picture, the timeline and the volume.
 */
public final class CastControlActivity extends AppCompatActivity
        implements CastSession.Observer {

    private static final long REFRESH_PERIOD_MS = 500;
    private static final long HINT_DURATION_MS = 800;
    private static final int SKIP_SECONDS = 10;
    private static final int VOLUME_STEPS = 100;

    private final CastSession cast = CastSession.get();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            updateProgress();
            handler.postDelayed(this, REFRESH_PERIOD_MS);
        }
    };

    private ActivityCastControlBinding binding;
    private boolean seeking = false;
    private boolean changingVolume = false;
    private final Runnable hideHint = () -> binding.castSkipHint.setVisibility(View.GONE);
    private String shownThumbnail;

    static Intent createIntent(final Context context) {
        return new Intent(context, CastControlActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    @Override
    protected void onCreate(@Nullable final Bundle savedInstanceState) {
        ThemeHelper.setTheme(this, ServiceHelper.getSelectedServiceId(this));
        super.onCreate(savedInstanceState);
        binding = ActivityCastControlBinding.inflate(getLayoutInflater());
        setContentView(binding.getRoot());

        binding.castMinimize.setOnClickListener(v -> leave());
        getOnBackPressedDispatcher().addCallback(this, new OnBackPressedCallback(true) {
            @Override
            public void handleOnBackPressed() {
                leave();
            }
        });
        binding.castPrevious.setOnClickListener(v -> cast.previous());
        binding.castPlayPause.setOnClickListener(v -> cast.playPause());
        binding.castNext.setOnClickListener(v -> cast.next());
        binding.castStop.setOnClickListener(v -> {
            cast.stop();
            leave();
        });
        binding.castLog.setOnClickListener(v ->
                CastTestDialog.showTrace(this, cast.getTrace()));
        setUpGestures();
        setUpTimeline();
        setUpVolume();
    }

    // goes back to the page that is behind the remote control
    private void leave() {
        if (isFinishing()) {
            return;
        }
        if (isTaskRoot()) {
            // opened from the notification while the app was closed: nothing is behind
            startActivity(new Intent(this, MainActivity.class));
        }
        finish();
    }

    @SuppressLint("ClickableViewAccessibility") // the buttons can do the same things
    private void setUpGestures() {
        final GestureDetector detector = new GestureDetector(this,
                new GestureDetector.SimpleOnGestureListener() {
                    @Override
                    public boolean onDown(@NonNull final MotionEvent event) {
                        return true;
                    }

                    @Override
                    public boolean onDoubleTap(@NonNull final MotionEvent event) {
                        final boolean forward =
                                event.getX() > binding.castPicture.getWidth() / 2.0f;
                        skip(forward ? SKIP_SECONDS : -SKIP_SECONDS);
                        return true;
                    }
                });
        binding.castPicture.setOnTouchListener((view, event) -> detector.onTouchEvent(event));
    }

    private void skip(final int seconds) {
        cast.seekBy(seconds);
        binding.castSkipHint.setText(seconds > 0 ? "+" + seconds + " s" : seconds + " s");
        binding.castSkipHint.setVisibility(View.VISIBLE);
        handler.removeCallbacks(hideHint);
        handler.postDelayed(hideHint, HINT_DURATION_MS);
    }

    private void setUpTimeline() {
        binding.castTimeline.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(final SeekBar seekBar, final int progress,
                                          final boolean fromUser) {
                if (fromUser) {
                    binding.castPosition.setText(Localization.getDurationString(progress));
                }
            }

            @Override
            public void onStartTrackingTouch(final SeekBar seekBar) {
                seeking = true;
            }

            @Override
            public void onStopTrackingTouch(final SeekBar seekBar) {
                seeking = false;
                cast.seekTo(seekBar.getProgress());
            }
        });
    }

    private void setUpVolume() {
        binding.castVolume.setMax(VOLUME_STEPS);
        binding.castVolume.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(final SeekBar seekBar, final int progress,
                                          final boolean fromUser) {
                // nothing is sent until the finger is lifted
            }

            @Override
            public void onStartTrackingTouch(final SeekBar seekBar) {
                changingVolume = true;
            }

            @Override
            public void onStopTrackingTouch(final SeekBar seekBar) {
                changingVolume = false;
                cast.setVolume(seekBar.getProgress() / (double) VOLUME_STEPS);
            }
        });
    }

    @Override
    protected void onStart() {
        super.onStart();
        cast.addObserver(this);
        onCastChanged();
        handler.post(refresh);
    }

    @Override
    protected void onStop() {
        cast.removeObserver(this);
        handler.removeCallbacks(refresh);
        super.onStop();
    }

    @Override
    public boolean onKeyDown(final int keyCode, final KeyEvent event) {
        return CastGate.handleVolumeKey(event) || super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(final int keyCode, final KeyEvent event) {
        return CastGate.handleVolumeKey(event) || super.onKeyUp(keyCode, event);
    }

    @Override
    public void onCastChanged() {
        final boolean active = CastSession.isCasting();
        final CastSession.State state = cast.getState();
        if (!active && state != CastSession.State.ERROR) {
            leave();
            return;
        }

        binding.castTitle.setText(cast.getTitle());
        binding.castUploader.setText(cast.getUploader());
        binding.castStatus.setText(getString(R.string.cast_status_line,
                cast.getDeviceName(), getString(describe(state))));

        final String thumbnail = ImageStrategy.choosePreferredImage(cast.getThumbnails());
        if (thumbnail != null && !thumbnail.equals(shownThumbnail)) {
            shownThumbnail = thumbnail;
            CoilHelper.INSTANCE.loadDetailsThumbnail(binding.castThumbnail,
                    cast.getThumbnails());
        }

        final boolean playing = state == CastSession.State.PLAYING
                || state == CastSession.State.BUFFERING;
        binding.castPlayPause.setImageResource(
                playing ? R.drawable.ic_pause : R.drawable.ic_play_arrow);
        binding.castPlayPause.setContentDescription(
                getString(playing ? R.string.pause : R.string.play));
        enable(binding.castPlayPause, active && state != CastSession.State.LOADING);
        enable(binding.castPrevious, active && cast.hasPrevious());
        enable(binding.castNext, active && cast.hasNext());
        binding.castTimeline.setEnabled(active && cast.getDuration() > 0);
        binding.castVolume.setEnabled(active);
        if (!changingVolume && cast.isVolumeKnown()) {
            binding.castVolume.setProgress((int) Math.round(cast.getVolume() * VOLUME_STEPS));
        }
        binding.castLog.setVisibility(
                state == CastSession.State.ERROR ? View.VISIBLE : View.GONE);
        updateProgress();
    }

    private void updateProgress() {
        final int duration = (int) cast.getDuration();
        binding.castDuration.setText(Localization.getDurationString(duration));
        binding.castTimeline.setMax(duration);
        if (!seeking) {
            final int position = (int) cast.getPosition();
            binding.castTimeline.setProgress(position);
            binding.castPosition.setText(Localization.getDurationString(position));
        }
    }

    private static void enable(final View view, final boolean enabled) {
        view.setEnabled(enabled);
        view.setAlpha(enabled ? 1f : 0.35f);
    }

    static int describe(final CastSession.State state) {
        switch (state) {
            case PLAYING:
                return R.string.cast_state_playing;
            case PAUSED:
                return R.string.cast_state_paused;
            case FINISHED:
                return R.string.cast_state_finished;
            case ERROR:
                return R.string.cast_state_error;
            default:
                return R.string.cast_state_loading;
        }
    }
}
