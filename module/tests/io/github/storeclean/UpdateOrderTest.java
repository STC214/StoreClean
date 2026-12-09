package io.github.storeclean;

import java.util.Arrays;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.function.Supplier;

import static io.github.storeclean.UpdateOrder.State.ACTIVE;
import static io.github.storeclean.UpdateOrder.State.CLEAR;
import static io.github.storeclean.UpdateOrder.State.UNKNOWN;

public final class UpdateOrderTest {
    private static final String MARKET = Policy.TARGET;

    public static void main(String[] args) throws Throwable {
        Queue<String> queue = new ConcurrentLinkedQueue<>(Arrays.asList(MARKET, "first", "second"));
        require("first".equals(next(queue, () -> queue.contains("first") ? ACTIVE : CLEAR).task),
                "the next ordinary update keeps its original order");
        require("second".equals(next(queue, () -> queue.contains("second") ? ACTIVE : CLEAR).task), "second ordinary update");
        UpdateOrder.Choice<String> delayed = next(queue, () -> ACTIVE);
        require(delayed.task == null && delayed.waitFor == ACTIVE && queue.peek().equals(MARKET),
                "ready Market waits for an accepted update still downloading");
        require(MARKET.equals(next(queue, () -> CLEAR).task) && queue.isEmpty(), "release Market once alone");

        queue.add("ordinary");
        require("ordinary".equals(next(queue, () -> ACTIVE).task) && queue.isEmpty(), "no extra Market request");
        queue.add(MARKET);
        require(MARKET.equals(next(queue, () -> CLEAR).task), "single Market update can proceed immediately");

        require(queue.isEmpty(), "no Market before native selection");
        queue.add(MARKET); // Late producer publishes immediately before the native poll.
        UpdateOrder.Choice<String> concurrent = UpdateOrder.recheck(queue, queue, queue.poll(), MARKET::equals, () -> ACTIVE);
        require(concurrent.task == null && concurrent.waitFor == ACTIVE && queue.peek().equals(MARKET),
                "late arrival still waits for a previously active update");

        require(next(queue, () -> UNKNOWN).waitFor == UNKNOWN && queue.size() == 1,
                "unknown status defers the original Market task");
        UpdateOrder.RetryBudget budget = new UpdateOrder.RetryBudget();
        require(budget.allow(UNKNOWN) && budget.allow(UNKNOWN) && budget.allow(UNKNOWN)
                && !budget.allow(UNKNOWN) && !budget.allow(UNKNOWN), "unknown rechecks have a strict limit");
        require(budget.allow(ACTIVE) && budget.allow(UNKNOWN), "known state restores the unknown retry budget");
        require(!budget.allow(CLEAR) && MARKET.equals(next(queue, () -> CLEAR).task), "native wake after recovery");
        require(budget.allow(UNKNOWN) && budget.allow(UNKNOWN) && budget.allow(UNKNOWN)
                && !budget.allow(UNKNOWN), "exhaust retries before an intervening native event");
        budget.observe(ACTIVE); // A native event can occur while another check is already scheduled.
        require(budget.allow(UNKNOWN) && budget.allow(UNKNOWN) && budget.allow(UNKNOWN)
                && !budget.allow(UNKNOWN), "a known event must reset the budget even without scheduling a check");
        require(Policy.allowsUpdateOrdering("4.131.10", 40008800)
                && Policy.allowsUpdateOrdering("4.131.11", 40008801)
                && Policy.allowsUpdateOrdering("4.131.99", 40009799), "known and adjacent patch candidates");
        require(!Policy.allowsUpdateOrdering("4.131.10", 40008801)
                && !Policy.allowsUpdateOrdering("4.131.11", 40008800)
                && !Policy.allowsUpdateOrdering("4.131.11", 40009800)
                && !Policy.allowsUpdateOrdering("4.132.11", 40008801)
                && !Policy.allowsUpdateOrdering("4.131.100", 40008802), "reject version drift and other branches");
        require(Policy.allowsUpdateConfirmation("4.131.10", 40008800)
                && !Policy.allowsUpdateConfirmation("4.131.10", 40008801)
                && !Policy.allowsUpdateConfirmation("4.131.11", 40008801), "confirmation stays on the verified APK version");

        Object prompt = new Prompt();
        require(UpdateOrder.isSelfConfirmation(Prompt.class, prompt, 4, true), "own install notice");
        require(!UpdateOrder.isSelfConfirmation(Prompt.class, prompt, 4, false), "no unrelated task");
        require(!UpdateOrder.isSelfConfirmation(Prompt.class, prompt, 3, true), "no unrelated dialog type");
        require(!UpdateOrder.isSelfConfirmation(Prompt.class, new Object(), 4, true), "no unrelated receiver");
        require(!UpdateOrder.isSelfConfirmation(Prompt.class, null, 4, true), "no missing receiver");
        UpdateOrder.ConfirmationGrant<Object> grant = new UpdateOrder.ConfirmationGrant<>();
        Object task = new String(MARKET);
        require(!grant.consume(task), "an unverified selection leaves the original prompt");
        grant.allow(task);
        require(!grant.consume(new String(MARKET)), "same package in another task is not the selected instance");
        java.util.concurrent.atomic.AtomicBoolean crossThread = new java.util.concurrent.atomic.AtomicBoolean(true);
        Thread other = new Thread(() -> crossThread.set(grant.consume(task)));
        other.start();
        other.join();
        require(!crossThread.get() && grant.consume(task) && !grant.consume(task), "each grant is local and one-shot");
        grant.allow(task);
        grant.clear();
        require(!grant.consume(task), "a later selection cannot use a previous grant");
        checkDeferredTaskIdentity();
        checkNativeCancelDuringSelection();
        System.out.println("PASS store update: FIFO, late enqueue, single/absent store, bounded retries, version and dialog gates");
    }

    private static void checkNativeCancelDuringSelection() {
        Object nativeLock = new Object();
        Queue<String> queue = new ConcurrentLinkedQueue<>(Arrays.asList(MARKET, "ordinary"));
        UpdateOrder.Preparation<String> plan = UpdateOrder.prepare(queue, nativeLock, MARKET::equals, () -> ACTIVE);
        require(plan.selectNatively && plan.waitingTask == MARKET && !Thread.holdsLock(nativeLock),
                "native selection happens after releasing the mutation lock");
        synchronized (nativeLock) {
            require(queue.remove(MARKET), "native cancellation must still see the deferred store task");
        }
        require("ordinary".equals(queue.poll()) && queue.isEmpty(), "the cancelled store task must not return to the queue");
        queue.add(MARKET);
        UpdateOrder.Preparation<String> onlyStore = UpdateOrder.prepare(queue, nativeLock, MARKET::equals, () -> ACTIVE);
        require(!onlyStore.selectNatively && queue.peek() == MARKET && queue.remove(MARKET),
                "the only ready task stays cancellable while another update is downloading");
    }

    private static void checkDeferredTaskIdentity() throws Throwable {
        Task waiting = new Task(true);
        Task replacement = new Task(true);
        Task ordinary = new Task(false);
        Queue<Task> queue = new ConcurrentLinkedQueue<>(Arrays.asList(ordinary, waiting));
        UpdateOrder.Preparation<Task> plan = UpdateOrder.prepare(queue, queue, task -> task.storeUpdate, () -> ACTIVE);
        require(ordinary.equals(waiting) && plan.selectNatively && queue.poll() == ordinary && plan.waitingTask == waiting
                && queue.size() == 1 && queue.peek() == waiting, "deferral removes the selected instance, not an equal ordinary task");

        UpdateOrder.RetryTarget<Task> old = new UpdateOrder.RetryTarget<>(waiting);
        require(old.stillQueued(queue) && old.matches(waiting), "one retry belongs to the waiting instance");
        require(old.budget.allow(UNKNOWN) && old.budget.allow(UNKNOWN) && old.budget.allow(UNKNOWN)
                && !old.budget.allow(UNKNOWN), "old task exhausted its retries");
        queue.poll(); // User cancels the waiting task before the delayed callback.
        queue.add(ordinary);
        require(!old.stillQueued(queue), "a stale retry must not drive the native queue for an ordinary task");
        queue.add(replacement);
        require(!old.stillQueued(queue) && !old.matches(replacement), "even an equal replacement invalidates the old retry");
        UpdateOrder.RetryTarget<Task> current = new UpdateOrder.RetryTarget<>(replacement);
        require(current.stillQueued(queue) && current.budget.allow(UNKNOWN), "a replacement has its own retry budget");
        UpdateOrder.Choice<Task> late = UpdateOrder.recheck(queue, queue, waiting, task -> task.storeUpdate, () -> ACTIVE);
        require(late.waitingTask == replacement && queue.size() == 2,
                "late deferral targets the existing update, not an equal ordinary entry");
    }

    private static UpdateOrder.Choice<String> next(Queue<String> queue, Supplier<UpdateOrder.State> otherUpdates)
            throws Throwable {
        UpdateOrder.Preparation<String> plan = UpdateOrder.prepare(queue, queue, MARKET::equals, otherUpdates);
        return plan.selectNatively ? UpdateOrder.recheck(queue, queue, queue.poll(), MARKET::equals, otherUpdates)
                : new UpdateOrder.Choice<>(null, plan.waitFor, plan.waitingTask);
    }

    private static void require(boolean ok, String message) {
        if (!ok) {
            throw new AssertionError(message);
        }
    }

    private static final class Prompt {}

    private static final class Task {
        final boolean storeUpdate;

        Task(boolean storeUpdate) { this.storeUpdate = storeUpdate; }

        @Override public boolean equals(Object other) { return other instanceof Task; }

        @Override public int hashCode() { return 1; }
    }
}
