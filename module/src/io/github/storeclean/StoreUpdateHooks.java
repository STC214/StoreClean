package io.github.storeclean;

import android.app.Activity;
import android.os.Handler;
import android.os.ResultReceiver;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/** Queue ordering and the Market-owned confirmation each verify their own runtime contract. */
final class StoreUpdateHooks {
    private static final long RETRY_MILLIS = 3000;
    private static final String CORE = "com.xiaomi.market.business_core.downloadinstall.";
    private static final String MANAGER = CORE + "install.InstallManager";
    private static final String HANDLER = MANAGER + "$InstallHandler";
    private static final String INFO = CORE + "data.DownloadInstallInfo";
    private static final String PREPARATION = "io.github.storeclean.updatePreparation";
    private final Map<Handler, Retry> retries = new WeakHashMap<>();
    private final UpdateOrder.ConfirmationGrant<Object> confirmation = new UpdateOrder.ConfirmationGrant<>();
    private final Method select, runNext, getTasks, taskManager, isProcessing;
    private final Field owner, waitingQueue, mutationLock, packageName, update;

    private static final class Retry {
        final UpdateOrder.RetryTarget<Object> target;
        boolean scheduled;
        boolean reported;

        Retry(Object waitingTask) {
            target = new UpdateOrder.RetryTarget<>(waitingTask);
        }
    }

    private StoreUpdateHooks(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> handler = Class.forName(HANDLER, false, loader);
        Class<?> manager = Class.forName(MANAGER, false, loader);
        Class<?> task = Class.forName(INFO, false, loader);
        Class<?> base = Class.forName(CORE + "data.BaseDownloadInstallInfo", false, loader);
        Class<?> tasks = Class.forName(CORE + "TaskManager", false, loader);
        if (!Handler.class.isAssignableFrom(handler) || !base.isAssignableFrom(task)) {
            throw new IllegalStateException("Unexpected update scheduler types");
        }
        select = method(handler, "getNextInstallTask", task, false);
        runNext = method(handler, "installNext", void.class, false);
        getTasks = method(task, "getAll", java.util.ArrayList.class, true);
        taskManager = method(tasks, "get", tasks, true);
        isProcessing = method(tasks, "isProcessing", boolean.class, false, String.class);
        owner = field(handler, "this$0", manager);
        waitingQueue = field(manager, "mInstallWaitingQueue", ConcurrentLinkedQueue.class);
        mutationLock = field(manager, "mLock", Object.class);
        packageName = field(base, "packageName", String.class);
        update = field(base, "isUpdate", boolean.class);
    }

    static StoreUpdateHooks installOrdering(ClassLoader loader) throws ReflectiveOperationException {
        StoreUpdateHooks hooks = new StoreUpdateHooks(loader);
        java.util.Objects.requireNonNull(XposedBridge.hookMethod(hooks.select, hooks.selectHook()),
                "Update queue hook returned no handle");
        return hooks;
    }

    @SuppressWarnings("unchecked")
    private ConcurrentLinkedQueue<Object> queue(Handler handler) throws IllegalAccessException {
        return (ConcurrentLinkedQueue<Object>) waitingQueue.get(owner.get(handler));
    }

    private Object lock(Handler handler) throws IllegalAccessException {
        return mutationLock.get(owner.get(handler));
    }

    private XC_MethodHook selectHook() {
        return new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws IllegalAccessException {
                confirmation.clear();
                Handler handler = (Handler) param.thisObject;
                ConcurrentLinkedQueue<Object> queue = queue(handler);
                if (queue.stream().noneMatch(StoreUpdateHooks.this::isStoreUpdate)) {
                    return;
                }
                UpdateOrder.Preparation<Object> preparation = UpdateOrder.prepare(queue, lock(handler),
                        StoreUpdateHooks.this::isStoreUpdate, () -> otherUpdates(queue));
                if (preparation.waitingTask != null) {
                    param.setObjectExtra(PREPARATION, preparation);
                }
                if (!preparation.selectNatively) {
                    param.setResult(null);
                }
            }

            @Override protected void afterHookedMethod(MethodHookParam param) throws IllegalAccessException {
                if (param.hasThrowable()) {
                    return;
                }
                Handler handler = (Handler) param.thisObject;
                Object selected = param.getResult();
                ConcurrentLinkedQueue<Object> queue = queue(handler);
                if (!isStoreUpdate(selected)) {
                    @SuppressWarnings("unchecked")
                    UpdateOrder.Preparation<Object> preparation =
                            (UpdateOrder.Preparation<Object>) param.getObjectExtra(PREPARATION);
                    if (preparation != null && UpdateOrder.containsIdentity(queue, preparation.waitingTask)) {
                        observeWait(handler, queue, new UpdateOrder.Choice<>(selected, preparation.waitFor,
                                preparation.waitingTask));
                    } else if (selected == null && queue.stream().noneMatch(StoreUpdateHooks.this::isStoreUpdate)) {
                        clearWait(handler);
                    }
                    return;
                }
                UpdateOrder.Choice<Object> result = UpdateOrder.recheck(queue, lock(handler), selected,
                        StoreUpdateHooks.this::isStoreUpdate, () -> otherUpdates(queue));
                if (result.waitFor != UpdateOrder.State.CLEAR) {
                    param.setResult(null);
                } else {
                    confirmation.allow(result.task);
                }
                if (result.waitingTask == null) {
                    clearWait(handler);
                } else {
                    observeWait(handler, queue, result);
                }
            }
        };
    }

    private UpdateOrder.State otherUpdates(Iterable<?> queued) {
        try {
            for (Object task : queued) {
                if (otherPackage(task) != null) {
                    return UpdateOrder.State.ACTIVE;
                }
            }
            Object manager = taskManager.invoke(null);
            for (Object task : (List<?>) getTasks.invoke(null)) {
                String pkg = otherPackage(task);
                if (pkg != null && (Boolean) isProcessing.invoke(manager, pkg)) {
                    return UpdateOrder.State.ACTIVE;
                }
            }
            return UpdateOrder.State.CLEAR;
        } catch (ReflectiveOperationException | RuntimeException failure) {
            return UpdateOrder.State.UNKNOWN;
        }
    }

    private boolean isStoreUpdate(Object task) {
        try {
            return task != null && Policy.TARGET.equals(packageName.get(task)) && update.getBoolean(task);
        } catch (IllegalAccessException failure) {
            throw new IllegalStateException(failure);
        }
    }

    private String otherPackage(Object task) throws IllegalAccessException {
        if (task == null) {
            throw new IllegalStateException("Missing update task record");
        }
        return UpdateOrder.otherUpdatePackage(update.getBoolean(task), (String) packageName.get(task));
    }

    private void clearWait(Handler handler) {
        synchronized (retries) {
            retries.remove(handler);
        }
    }

    private void observeWait(Handler handler, ConcurrentLinkedQueue<Object> queue, UpdateOrder.Choice<Object> result) {
        synchronized (retries) {
            Retry current = retries.get(handler);
            if (current == null || !current.target.matches(result.waitingTask)) {
                current = new Retry(result.waitingTask);
                retries.put(handler, current);
            }
            final Retry retry = current;
            UpdateOrder.State cause = result.waitFor;
            retry.target.budget.observe(cause);
            if (cause == UpdateOrder.State.ACTIVE) {
                retry.reported = false;
            }
            // A native task was selected; its normal completion can advance the queue.
            if (result.task != null || retry.scheduled) {
                return;
            }
            if (!retry.target.budget.allow(cause)) {
                if (!retry.reported) {
                    XposedBridge.log("[StoreClean] store update deferred: task state unavailable; "
                            + "automatic rechecks stopped until the native queue runs again");
                    retry.reported = true;
                }
                return;
            }
            retry.scheduled = true;
            if (!handler.postDelayed(() -> {
                synchronized (retries) {
                    if (retries.get(handler) != retry) {
                        return;
                    }
                    if (!retry.target.stillQueued(queue)) {
                        retries.remove(handler);
                        return;
                    }
                    retry.scheduled = false;
                }
                try {
                    runNext.invoke(handler);
                } catch (ReflectiveOperationException failure) {
                    XposedBridge.log("[StoreClean] update queue recheck failed: " + failure);
                }
            }, RETRY_MILLIS)) {
                retry.scheduled = false;
            }
        }
    }

    void installConfirmation(ClassLoader loader) throws ReflectiveOperationException {
        Class<?> dialog = Class.forName("com.xiaomi.market.ui.TranslucentActivity", false, loader);
        Class<?> receiver = Class.forName(HANDLER + "$1", false, loader);
        Class<?> task = Class.forName(INFO, false, loader);
        Class<?> base = Class.forName(CORE + "data.BaseDownloadInstallInfo", false, loader);
        if (!ResultReceiver.class.isAssignableFrom(receiver) || !base.isAssignableFrom(task)) {
            throw new IllegalStateException("Unexpected update prompt types");
        }
        Method showInstallDialog = method(select.getDeclaringClass(), "showInstallDialog", void.class, false, task);
        if (!showInstallDialog.equals(receiver.getEnclosingMethod())) {
            throw new IllegalStateException("Update receiver is not owned by the install dialog");
        }
        Field promptTask = field(receiver, "val$info", task);
        Field pkg = field(base, "packageName", String.class);
        Field update = field(base, "isUpdate", boolean.class);
        method(receiver, "onReceiveResult", void.class, false, int.class, android.os.Bundle.class);
        Method appPrompt = method(dialog, "showActivity", void.class, true, ResultReceiver.class, int.class);
        java.util.Objects.requireNonNull(XposedBridge.hookMethod(appPrompt, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws IllegalAccessException {
                Object response = param.args[0];
                int type = (Integer) param.args[1];
                if (!UpdateOrder.isSelfConfirmation(receiver, response, type, true)) {
                    return;
                }
                Object item = promptTask.get(response);
                if (item != null && Policy.TARGET.equals(pkg.get(item)) && update.getBoolean(item)
                        && confirmation.consume(item)) {
                    // Resume Market's own continue action. The native installer still checks the APK.
                    ((ResultReceiver) response).send(Activity.RESULT_OK, null);
                    param.setResult(null);
                }
            }
        }), "Market confirmation hook returned no handle");
    }

    private static Method method(Class<?> type, String name, Class<?> result, boolean isStatic,
            Class<?>... arguments) throws ReflectiveOperationException {
        Method method = type.getDeclaredMethod(name, arguments);
        if (method.getReturnType() != result || Modifier.isAbstract(method.getModifiers())
                || Modifier.isStatic(method.getModifiers()) != isStatic) {
            throw new IllegalStateException("Unexpected update method: " + method);
        }
        method.setAccessible(true);
        return method;
    }

    private static Field field(Class<?> type, String name, Class<?> value) throws ReflectiveOperationException {
        Field field = type.getDeclaredField(name);
        if (field.getType() != value || Modifier.isStatic(field.getModifiers())) {
            throw new IllegalStateException("Unexpected update field: " + field);
        }
        field.setAccessible(true);
        return field;
    }
}
