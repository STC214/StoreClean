package io.github.storeclean;

import java.util.Map;
import java.util.WeakHashMap;

/** Holds native visibility separately from the visibility of rows in the two settings screens. */
final class SwitchVisibility {
    private final Map<Object, Boolean> nativeVisibility = new WeakHashMap<>();

    synchronized void track(Object row, boolean visible) {
        nativeVisibility.putIfAbsent(row, visible);
    }

    synchronized boolean keepVisible(Object row, boolean requested) {
        if (!nativeVisibility.containsKey(row)) {
            return false;
        }
        nativeVisibility.put(row, requested);
        return true;
    }

    synchronized boolean displayOnly(Object row) {
        return Boolean.FALSE.equals(nativeVisibility.get(row));
    }
}
