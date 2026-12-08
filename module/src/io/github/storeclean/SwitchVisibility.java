package io.github.storeclean;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Map;

/** Holds native visibility separately from the visibility of rows in the two settings screens. */
final class SwitchVisibility {
    private static final class RowRef extends WeakReference<Object> {
        private final int hash;

        RowRef(Object row, ReferenceQueue<Object> queue) {
            super(row, queue);
            hash = System.identityHashCode(row);
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object other) {
            if (this == other) {
                return true;
            }
            Object row = get();
            return row != null && other instanceof RowRef && row == ((RowRef) other).get();
        }
    }

    private static final class State {
        Object screen;
        boolean requested;

        State(Object screen, boolean requested) {
            this.screen = screen;
            this.requested = requested;
        }
    }

    private final ReferenceQueue<Object> expired = new ReferenceQueue<>();
    private final Map<RowRef, State> rows = new HashMap<>();

    private void purge() {
        RowRef ref;
        while ((ref = (RowRef) expired.poll()) != null) {
            rows.remove(ref);
        }
    }

    synchronized void track(Object screen, Object row, boolean visible) {
        purge();
        RowRef ref = new RowRef(row, expired);
        State state = rows.get(ref);
        if (state == null) {
            rows.put(ref, new State(screen, visible));
        } else {
            // A reused row keeps its native state, not the visibility we previously forced.
            state.screen = screen;
        }
    }

    synchronized boolean keepVisible(Object row, boolean requested) {
        purge();
        State state = rows.get(new RowRef(row, null));
        if (state == null) {
            return false;
        }
        state.requested = requested;
        return true;
    }

    synchronized boolean displayOnly(Object row) {
        purge();
        State state = rows.get(new RowRef(row, null));
        return state != null && !state.requested;
    }

    synchronized Map<Object, Boolean> release(Object screen) {
        purge();
        Map<Object, Boolean> restore = new IdentityHashMap<>();
        Iterator<Map.Entry<RowRef, State>> iterator = rows.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<RowRef, State> entry = iterator.next();
            if (entry.getValue().screen == screen) {
                Object row = entry.getKey().get();
                if (row != null) {
                    restore.put(row, entry.getValue().requested);
                }
                iterator.remove();
            }
        }
        return restore;
    }
}
