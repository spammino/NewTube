package org.schabi.newpipe.player.playqueue;

import java.util.List;

/**
 * A copy of a list of videos that are already known, positioned on one of them. Nothing else is
 * loaded into it.
 */
public final class StaticPlayQueue extends PlayQueue {
    public StaticPlayQueue(final List<PlayQueueItem> items, final int index) {
        super(index, items);
    }

    @Override
    public boolean isComplete() {
        return true;
    }

    @Override
    public void fetch() {
        // all the items were already passed in the constructor
    }
}
