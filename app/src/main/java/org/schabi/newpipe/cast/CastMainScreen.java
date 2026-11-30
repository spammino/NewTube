package org.schabi.newpipe.cast;

import android.view.View;
import android.view.ViewGroup;

import androidx.fragment.app.Fragment;
import androidx.fragment.app.FragmentContainerView;
import androidx.fragment.app.FragmentManager;

import com.google.android.material.bottomsheet.BottomSheetBehavior;

import org.schabi.newpipe.MainActivity;
import org.schabi.newpipe.R;
import org.schabi.newpipe.databinding.ActivityMainBinding;
import org.schabi.newpipe.databinding.CastMiniBarBinding;
import org.schabi.newpipe.util.NavigationHelper;
import org.schabi.newpipe.util.image.CoilHelper;
import org.schabi.newpipe.util.image.ImageStrategy;

/**
 * What changes in the main screen while casting: the page of the video disappears, also from the
 * footer, where the bar of the cast takes its place. When the cast stops, the page of the video
 * comes back, without playing.
 */
public final class CastMainScreen implements CastSession.Observer {

    private final MainActivity activity;
    private final ActivityMainBinding binding;
    private final CastSession cast = CastSession.get();
    private final Runnable update = this::update;

    private boolean resumed = false;
    private boolean barShown = false;
    private String shownThumbnail;

    public CastMainScreen(final MainActivity activity, final ActivityMainBinding binding) {
        this.activity = activity;
        this.binding = binding;

        final CastMiniBarBinding bar = binding.castMiniBar;
        bar.getRoot().setOnClickListener(v -> CastGate.openRemote(activity));
        bar.castMiniPlayPause.setOnClickListener(v -> cast.playPause());
        bar.castMiniStop.setOnClickListener(v -> cast.stop());
        cast.addObserver(this);
    }

    /** To be called when the activity can be changed again, after it was resumed. */
    public void resume() {
        resumed = true;
        update();
    }

    public void pause() {
        resumed = false;
    }

    public void destroy() {
        cast.removeObserver(this);
        binding.getRoot().removeCallbacks(update);
    }

    @Override
    public void onCastChanged() {
        // later, so that who changed the cast is done before the screen changes
        binding.getRoot().removeCallbacks(update);
        binding.getRoot().post(update);
    }

    private void update() {
        if (activity.isDestroyed() || activity.isFinishing()) {
            return;
        }
        final boolean casting = CastSession.isCasting();
        final FragmentManager fragments = activity.getSupportFragmentManager();
        showBar(casting);

        if (casting) {
            updateBar();
            // also while in the background, so that it is never seen when coming back
            removeVideoPage(fragments);
        } else if (resumed && !fragments.isStateSaved()) {
            // if the cast stopped while elsewhere, this happens when coming back
            final CastSession.ReturnPage page = cast.takeReturnPage();
            if (page != null) {
                NavigationHelper.showVideoDetailWithoutPlaying(fragments, page.serviceId,
                        page.url, page.title, page.queue);
            }
        }
    }

    // the page is removed and not only hidden, so that it is neither visible nor reachable
    private void removeVideoPage(final FragmentManager fragments) {
        final Fragment page = fragments.findFragmentById(R.id.fragment_player_holder);
        if (page == null) {
            return;
        }
        fragments.beginTransaction().remove(page).commitNowAllowingStateLoss();

        final BottomSheetBehavior<FragmentContainerView> sheet =
                BottomSheetBehavior.from(binding.fragmentPlayerHolder);
        sheet.setPeekHeight(0);
        sheet.setState(BottomSheetBehavior.STATE_HIDDEN);

        // while expanded, the page of the video kept the focus away from what is behind it
        binding.fragmentHolder.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
        binding.toolbarLayout.toolbar.setDescendantFocusability(
                ViewGroup.FOCUS_AFTER_DESCENDANTS);
        setBottomSpace(true);
    }

    private void showBar(final boolean show) {
        if (show) {
            setBottomSpace(true);
        } else if (barShown) {
            // from now on, the page of the video takes care of the space again
            setBottomSpace(false);
        }
        barShown = show;
        binding.castMiniBar.getRoot().setVisibility(show ? View.VISIBLE : View.GONE);
    }

    // what is behind the bar must not be covered by it
    private void setBottomSpace(final boolean needed) {
        final int space = needed
                ? activity.getResources().getDimensionPixelSize(R.dimen.mini_player_height)
                : 0;
        final View holder = binding.fragmentHolder;
        if (holder.getPaddingBottom() != space) {
            holder.setPadding(holder.getPaddingLeft(), holder.getPaddingTop(),
                    holder.getPaddingRight(), space);
        }
    }

    private void updateBar() {
        final CastMiniBarBinding bar = binding.castMiniBar;
        final CastSession.State state = cast.getState();
        bar.castMiniTitle.setText(cast.getTitle());
        bar.castMiniStatus.setText(activity.getString(R.string.cast_status_line,
                cast.getDeviceName(), activity.getString(CastControlActivity.describe(state))));

        final boolean playing = state == CastSession.State.PLAYING
                || state == CastSession.State.BUFFERING;
        bar.castMiniPlayPause.setImageResource(
                playing ? R.drawable.ic_pause : R.drawable.ic_play_arrow);
        bar.castMiniPlayPause.setContentDescription(
                activity.getString(playing ? R.string.pause : R.string.play));

        final String thumbnail = ImageStrategy.choosePreferredImage(cast.getThumbnails());
        if (thumbnail != null && !thumbnail.equals(shownThumbnail)) {
            shownThumbnail = thumbnail;
            CoilHelper.INSTANCE.loadDetailsThumbnail(bar.castMiniThumbnail,
                    cast.getThumbnails());
        }
    }
}
