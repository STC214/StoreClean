package io.github.storeclean;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Queue;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** Keeps the store out of native selection while a previously accepted update remains. */
final class UpdateOrder {
    private UpdateOrder() {}

    enum State { CLEAR, ACTIVE, UNKNOWN }

    static String otherUpdatePackage(boolean update, String name) {
        if (!update) {
            return null;
        }
        if (name == null || name.trim().isEmpty()) {
            throw new IllegalStateException("Update task has no package name");
        }
        return Policy.TARGET.equals(name) ? null : name;
    }

    static final class RetryBudget {
        private static final int MAX_UNKNOWN_RETRIES = 3;
        private int unknownAttempts;

        void observe(State state) {
            if (state != State.UNKNOWN) {
                unknownAttempts = 0;
            }
        }

        boolean allow(State state) {
            observe(state);
            if (state != State.UNKNOWN) {
                return state == State.ACTIVE;
            }
            if (unknownAttempts >= MAX_UNKNOWN_RETRIES) {
                return false;
            }
            unknownAttempts++;
            return true;
        }
    }

    static final class RetryTarget<T> {
        private final WeakReference<T> task;
        final RetryBudget budget = new RetryBudget();

        RetryTarget(T task) {
            this.task = new WeakReference<>(task);
        }

        boolean matches(T candidate) {
            return candidate != null && task.get() == candidate;
        }

        boolean stillQueued(Iterable<T> queue) {
            T expected = task.get();
            if (expected == null) {
                return false;
            }
            return containsIdentity(queue, expected);
        }
    }

    /** A confirmation belongs to the exact native task selected on this handler thread. */
    static final class ConfirmationGrant<T> {
        private final ThreadLocal<WeakReference<T>> selected = new ThreadLocal<>();

        void clear() {
            selected.remove();
        }

        void allow(T task) {
            selected.set(new WeakReference<>(task));
        }

        boolean consume(T task) {
            WeakReference<T> grant = selected.get();
            if (task == null || grant == null || grant.get() != task) {
                return false;
            }
            clear();
            return true;
        }
    }

    static final class Choice<T> {
        final T task;
        final State waitFor;
        final T waitingTask;

        Choice(T task, State waitFor) {
            this(task, waitFor, null);
        }

        Choice(T task, State waitFor, T waitingTask) {
            this.task = task;
            this.waitFor = waitFor;
            this.waitingTask = waitingTask;
        }
    }

    static final class Preparation<T> {
        final boolean selectNatively;
        final State waitFor;
        final T waitingTask;

        Preparation(boolean selectNatively, State waitFor, T waitingTask) {
            this.selectNatively = selectNatively;
            this.waitFor = waitFor;
            this.waitingTask = waitingTask;
        }
    }

    static <T> Preparation<T> prepare(Queue<T> queue, Object mutationLock, Predicate<T> selfUpdate,
            Supplier<State> otherUpdates) {
        synchronized (mutationLock) { // Native enqueue and cancel both use this lock.
            ArrayList<T> snapshot = new ArrayList<>(queue);
            T firstStore = null;
            boolean hasOrdinary = false;
            for (T task : snapshot) {
                if (selfUpdate.test(task)) {
                    if (firstStore == null) {
                        firstStore = task;
                    }
                } else {
                    hasOrdinary = true;
                }
            }
            State pending = firstStore == null ? State.CLEAR : otherUpdates.get();
            if (pending == State.CLEAR) {
                return new Preparation<>(true, State.CLEAR, null);
            }
            if (!hasOrdinary) {
                return new Preparation<>(false, pending, firstStore);
            }
            // Complete queue surgery before calling the native selector; never replay a hidden task.
            for (T task : snapshot) {
                if (selfUpdate.test(task) && queue.removeIf(entry -> entry == task)) {
                    queue.add(task);
                }
            }
            return new Preparation<>(true, pending, firstStore);
        }
    }

    static <T> boolean containsIdentity(Iterable<T> queue, T expected) {
        for (T entry : queue) {
            if (entry == expected) {
                return true;
            }
        }
        return false;
    }

    // Always inspect the actual native result, even if the queue had no store item on entry.
    static <T> Choice<T> recheck(Queue<T> queue, Object mutationLock, T selected, Predicate<T> selfUpdate,
            Supplier<State> otherUpdates) {
        if (selected == null || !selfUpdate.test(selected)) {
            return new Choice<>(selected, State.CLEAR);
        }
        synchronized (mutationLock) {
            State pending = otherUpdates.get();
            if (pending == State.CLEAR) {
                return new Choice<>(selected, State.CLEAR);
            }
            for (T entry : queue) {
                if (selfUpdate.test(entry) && selected.equals(entry)) {
                    return new Choice<>(null, pending, entry);
                }
            }
            queue.add(selected);
            return new Choice<>(null, pending, selected);
        }
    }

    static boolean isSelfConfirmation(Class<?> expected, Object receiver, int type, boolean selfUpdate) {
        return type == 4 && receiver != null && receiver.getClass() == expected && selfUpdate;
    }
}
