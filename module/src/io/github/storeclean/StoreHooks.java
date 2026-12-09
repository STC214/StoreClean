package io.github.storeclean;

import android.app.Application;
import android.content.Context;
import android.content.pm.PackageInfo;
import android.content.res.XmlResourceParser;
import android.view.View;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import org.xmlpull.v1.XmlPullParser;

/** Registered versions and structurally compatible 4.x candidates; no direct storage edits. */
public final class StoreHooks implements IXposedHookLoadPackage {
    private static final String PREFIX = "[StoreClean] ";
    private boolean initialized;

    @Override
    public void handleLoadPackage(final XC_LoadPackage.LoadPackageParam packageParam) {
        if (!Policy.TARGET.equals(packageParam.packageName)) {
            return;
        }
        XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class,
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        initialize((Context) param.args[0], packageParam.classLoader);
                    }
                });
    }

    private synchronized void initialize(Context context, ClassLoader loader) {
        if (initialized) {
            return;
        }
        initialized = true;
        try {
            PackageInfo info = context.getPackageManager().getPackageInfo(Policy.TARGET, 0);
            boolean registered = Policy.supports(info.versionName, info.versionCode);
            if (!registered && !Policy.allowsStructuralProbe(info.versionName, info.versionCode)) {
                XposedBridge.log(PREFIX + "unsupported version: " + info.versionName);
                return;
            }
            boolean snapshot = Policy.usesSnapshot(info.versionName);
            LockProfile lock = installLockProfile(context, loader, registered, snapshot);
            int revealHooks = installVisibilityBindings(context, loader);
            int updateHooks = installUpdateBindings(loader, info.versionName, info.versionCode);
            if (lock.hooks == 0 && revealHooks == 0 && updateHooks == 0) {
                XposedBridge.log(PREFIX + "no verified hooks for version=" + info.versionName);
                return;
            }
            XposedBridge.log(PREFIX + "active version=" + info.versionName
                    + " hooks=" + (lock.hooks + revealHooks)
                    + " controlled writes=" + (lock.hooks == 0 ? "not verified" : "blocked")
                    + " profile=" + (snapshot ? "snapshot-off-only" : registered ? "registered" : "adaptive")
                    + " schema=" + (registered ? (snapshot ? "17" : "16") : "per-key")
                    + " locked=" + lock.preferences.size() + " revealHooks=" + revealHooks);
            if (!registered) {
                List<String> skipped = new ArrayList<>(Policy.preferences(true).keySet());
                skipped.removeAll(lock.preferences.keySet());
                XposedBridge.log(PREFIX + "adaptive confirmed=" + lock.preferences.keySet() + " skipped=" + skipped);
            }
        } catch (Throwable failure) {
            XposedBridge.log(PREFIX + "initialization aborted: " + failure);
            logCleanupFailures(failure);
        }
    }

    private static int installUpdateBindings(ClassLoader loader, String version, long code) {
        int hooks = 0;
        StoreUpdateHooks ordering = null;
        if (Policy.allowsUpdateOrdering(version, code)) {
            try {
                ordering = StoreUpdateHooks.installOrdering(loader);
                hooks++;
                XposedBridge.log(PREFIX + "store update ordering active: " + version
                        + (Policy.usesSnapshot(version) ? " (registered)" : " (structure matched)"));
            } catch (Exception | LinkageError unavailable) {
                XposedBridge.log(PREFIX + "store update ordering skipped: " + unavailable);
                logCleanupFailures(unavailable);
            }
        }
        if (Policy.allowsUpdateConfirmation(version, code)) {
            if (ordering == null) {
                XposedBridge.log(PREFIX + "store app confirmation skipped: verified ordering is unavailable");
                return hooks;
            }
            try {
                ordering.installConfirmation(loader);
                hooks++;
                XposedBridge.log(PREFIX + "store app confirmation active: " + version);
            } catch (Exception | LinkageError unavailable) {
                XposedBridge.log(PREFIX + "store app confirmation skipped: " + unavailable);
                logCleanupFailures(unavailable);
            }
        }
        return hooks;
    }

    private LockProfile installLockProfile(Context context, ClassLoader loader, boolean registered, boolean snapshot) {
        try {
            Map<String, Boolean> preferences;
            if (registered) {
                validateSettingsSchema(context, snapshot);
                if (snapshot) {
                    validatePersonalizedSetting(context);
                }
                preferences = Policy.preferences(snapshot);
            } else {
                preferences = discoverAdaptivePreferences(context);
            }
            if (!preferences.isEmpty()) {
                return new LockProfile(installBindings(resolve(loader, snapshot, !registered, preferences)), preferences);
            }
        } catch (Exception | LinkageError unavailable) {
            XposedBridge.log(PREFIX + "lock profile skipped: " + unavailable);
            logCleanupFailures(unavailable);
        }
        return new LockProfile(0, Collections.emptyMap());
    }

    private static final class LockProfile {
        final int hooks;
        final Map<String, Boolean> preferences;

        LockProfile(int hooks, Map<String, Boolean> preferences) {
            this.hooks = hooks;
            this.preferences = preferences;
        }
    }

    private static int installBindings(List<Binding> plan) {
        return HookBatch.install(plan, binding -> XposedBridge.hookMethod(binding.method, binding.callback),
                XC_MethodHook.Unhook::unhook);
    }

    private static int installVisibilityBindings(Context context, ClassLoader loader) {
        try {
            List<Binding> reveal = new ArrayList<>();
            addVisibilityBindings(reveal, context, loader);
            return installBindings(reveal);
        } catch (Exception | LinkageError unavailable) {
            XposedBridge.log(PREFIX + "hidden switch display skipped: " + unavailable);
            logCleanupFailures(unavailable);
            return 0;
        }
    }

    private static void logCleanupFailures(Throwable failure) {
        for (Throwable cleanup : failure.getSuppressed()) {
            XposedBridge.log(PREFIX + "unhook failure: " + cleanup);
        }
    }

    private static void addVisibilityBindings(List<Binding> plan, Context context, ClassLoader loader)
            throws Exception {
        Map<Integer, Set<String>> screens = new LinkedHashMap<>();
        for (String name : new String[] {"function_settings", "recommend_settings"}) {
            int id = context.getResources().getIdentifier(name, "xml", Policy.TARGET);
            if (id != 0) {
                AdaptiveTargets targets = new AdaptiveTargets();
                readSettingsXml(context, id, targets::observe);
                Set<String> keys = targets.switchKeys();
                if (!keys.isEmpty()) {
                    screens.put(id, keys);
                }
            }
        }
        if (screens.isEmpty()) {
            return;
        }
        Class<?> preference = Class.forName("androidx.preference.Preference", false, loader);
        Class<?> state = Class.forName("androidx.preference.TwoStatePreference", false, loader);
        Class<?> fragment = preferenceFragment(loader);
        if (!preference.isAssignableFrom(fragment.getMethod("findPreference", CharSequence.class).getReturnType())
                || !preference.isAssignableFrom(state)) {
            throw new IllegalStateException("Unexpected switch screen contract");
        }
        requireReturn(preference.getMethod("isVisible"), boolean.class);
        Method setVisible = preference.getDeclaredMethod("setVisible", boolean.class);
        Method notify = preference.getDeclaredMethod("notifyChanged");
        requireReturn(notify, void.class);
        notify.setAccessible(true);
        SwitchVisibility visibility = new SwitchVisibility();
        Map<Object, Set<String>> enrolled = Collections.synchronizedMap(new WeakHashMap<>());

        add(plan, fragment.getDeclaredMethod("addPreferencesFromResource", int.class),
                onScreenInflated(screens, enrolled, state, setVisible, visibility, false));
        add(plan, fragment.getDeclaredMethod("setPreferencesFromResource", int.class, String.class),
                onScreenInflated(screens, enrolled, state, setVisible, visibility, true));
        add(plan, fragment.getDeclaredMethod("onViewCreated", View.class, android.os.Bundle.class),
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                        revealScreen(param.thisObject, enrolled.get(param.thisObject), state, setVisible, visibility);
                    }
                });
        add(plan, fragment.getDeclaredMethod("onDestroyView"), new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                restoreScreen(enrolled.get(param.thisObject), setVisible, visibility);
            }
        });
        add(plan, setVisible, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                boolean oldDisplayOnly = visibility.displayOnly(param.thisObject);
                if (visibility.keepVisible(param.thisObject, (Boolean) param.args[0])) {
                    param.args[0] = true;
                    param.setObjectExtra("refresh", oldDisplayOnly != visibility.displayOnly(param.thisObject));
                }
            }

            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                if (Boolean.TRUE.equals(param.getObjectExtra("refresh"))) {
                    notify.invoke(param.thisObject);
                }
            }
        });
        add(plan, preference.getDeclaredMethod("isEnabled"), new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable() && visibility.displayOnly(param.thisObject)) {
                    param.setResult(false);
                }
            }
        });
        add(plan, preference.getDeclaredMethod("callChangeListener", Object.class), new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (visibility.displayOnly(param.thisObject)) {
                    param.setResult(false);
                }
            }
        });
    }

    private static Class<?> preferenceFragment(ClassLoader loader) throws ReflectiveOperationException {
        try {
            return Class.forName("androidx.preference.PreferenceFragmentCompat", false, loader);
        } catch (ClassNotFoundException obfuscated) {
            return Class.forName("androidx.preference.g", false, loader);
        }
    }

    private static XC_MethodHook onScreenInflated(Map<Integer, Set<String>> screens,
            Map<Object, Set<String>> enrolled, Class<?> state, Method setVisible,
            SwitchVisibility visibility, boolean replaced) {
        return new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) throws Throwable {
                if (param.hasThrowable()) {
                    return;
                }
                Object fragment = param.thisObject;
                if (replaced) {
                    restoreScreen(enrolled.remove(fragment), setVisible, visibility);
                }
                Set<String> declared = screens.get(param.args[0]);
                if (declared != null) {
                    enrolled.computeIfAbsent(fragment, ignored -> new LinkedHashSet<>()).addAll(declared);
                    if (XposedHelpers.callMethod(fragment, "getView") != null) {
                        revealScreen(fragment, enrolled.get(fragment), state, setVisible, visibility);
                    }
                }
            }
        };
    }

    private static void revealScreen(Object page, Set<String> keys, Class<?> state, Method setVisible,
            SwitchVisibility visibility) throws Throwable {
        if (keys == null) {
            return;
        }
        List<String> shown = new ArrayList<>();
        for (String key : keys) {
            Object row = XposedHelpers.callMethod(page, "findPreference", key);
            if (state.isInstance(row)) {
                boolean visible = (Boolean) XposedHelpers.callMethod(row, "isVisible");
                visibility.track(keys, row, visible);
                if (!visible) {
                    XposedBridge.invokeOriginalMethod(setVisible, row, new Object[] {true});
                    shown.add(key);
                }
            }
        }
        if (!shown.isEmpty()) {
            XposedBridge.log(PREFIX + "revealed read-only switches=" + shown);
        }
    }

    private static void restoreScreen(Set<String> screen, Method setVisible, SwitchVisibility visibility) {
        if (screen == null) {
            return;
        }
        for (Map.Entry<Object, Boolean> entry : visibility.release(screen).entrySet()) {
            try {
                XposedBridge.invokeOriginalMethod(setVisible, entry.getKey(), new Object[] {entry.getValue()});
            } catch (Exception | LinkageError unavailable) {
                XposedBridge.log(PREFIX + "row visibility restore failed: " + unavailable);
            }
        }
    }

    private List<Binding> resolve(ClassLoader loader, boolean snapshot, boolean adaptive,
            Map<String, Boolean> preferences) throws Exception {
        List<Binding> plan = new ArrayList<>();
        Class<?> prefs = Class.forName("com.xiaomi.market.util.PrefUtils", false, loader);
        Class<?> files = Class.forName("[Lcom.xiaomi.market.util.PrefUtils$PrefFile;", false, loader);
        add(plan, prefs.getDeclaredMethod("getBoolean", String.class, boolean.class, files),
                preferenceRead(preferences));
        add(plan, prefs.getDeclaredMethod("setBoolean", String.class, boolean.class, files),
                preferenceWrite(preferences, false));
        add(plan, prefs.getDeclaredMethod("setBooleanSync", String.class, boolean.class, files),
                preferenceWrite(preferences, true));

        if (adaptive) {
            addAdaptiveGetters(plan, loader, preferences);
        } else {
            Class<?> settings = Class.forName("com.xiaomi.market.util.SettingsUtils", false, loader);
            for (Map.Entry<String, Boolean> entry : Policy.getters(snapshot).entrySet()) {
                Method method = settings.getDeclaredMethod(entry.getKey());
                requireReturn(method, boolean.class);
                add(plan, method, constant(entry.getValue()));
            }
            addOrchardBindings(plan, loader, snapshot);
        }
        addPreferenceBindings(plan, loader, preferences, snapshot, adaptive);
        return plan;
    }

    private static void addAdaptiveGetters(List<Binding> plan, ClassLoader loader, Map<String, Boolean> preferences) {
        for (Map.Entry<String, Boolean> entry : Policy.getters(true).entrySet()) {
            if (preferences.containsKey(AdaptiveTargets.keyForGetter(entry.getKey()))) {
                addOptionalGetter(plan, loader, "com.xiaomi.market.util.SettingsUtils", entry.getKey(),
                        entry.getValue());
            }
        }
        if (preferences.containsKey("pref_key_orchard")) {
            addOptionalGetter(plan, loader, "com.xiaomi.market.util.OrchardEntranceManager", "isUserSwitchOn", false);
        }
    }

    private static void addOptionalGetter(List<Binding> plan, ClassLoader loader, String owner,
            String name, boolean value) {
        try {
            Class<?> type = Class.forName(owner, false, loader);
            add(plan, type.getDeclaredMethod(name), constant(value));
        } catch (ReflectiveOperationException | LinkageError | RuntimeException unavailable) {
            XposedBridge.log(PREFIX + "adaptive getter skipped: " + name + " (" + unavailable + ")");
        }
    }

    private static void addOrchardBindings(List<Binding> plan, ClassLoader loader, boolean snapshot) throws Exception {
        Class<?> orchard = Class.forName("com.xiaomi.market.util.OrchardEntranceManager", false, loader);
        add(plan, orchard.getDeclaredMethod("isOpen"), constant(false));
        add(plan, orchard.getDeclaredMethod("reopen"), constant(null));
        Class<?> sdk = Class.forName("com.xiaomi.market.incentive.orchard.OrchardSdkHelper", false, loader);
        for (Method method : resolveOrchardMethods(sdk)) {
            add(plan, method, constant(null));
        }
        if (snapshot) {
            // When the settings row is hidden, the app can ignore the stored orchard switch.
            add(plan, orchard.getDeclaredMethod("isUserSwitchOn"), constant(false));
            return; // Do not suppress the generic entrance view used by non-orchard campaigns.
        }
        Class<?> manager = Class.forName("com.xiaomi.market.util.EntranceManager", false, loader);
        add(plan, manager.getDeclaredMethod("getEntranceConfig"), constant(null));
        add(plan, manager.getDeclaredMethod("needShowAnimation"), constant(false));
        Class<?> entrance = Class.forName("com.xiaomi.market.ui.entrance.EntranceView", false, loader);
        if (!View.class.isAssignableFrom(entrance)) {
            throw new IllegalStateException("EntranceView no longer extends View");
        }
        add(plan, entrance.getDeclaredMethod("bindView", Context.class, String.class),
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        hideEntrance(param.thisObject);
                        param.setResult(null);
                    }
                });
        add(plan, entrance.getDeclaredMethod("onFinishInflate"), new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                hideEntrance(param.thisObject);
            }
        });

    }

    private static void addPreferenceBindings(List<Binding> plan, ClassLoader loader,
            Map<String, Boolean> preferences, boolean snapshot, boolean adaptive) throws Exception {
        Class<?> preference = Class.forName("androidx.preference.Preference", false, loader);
        Class<?> state = Class.forName("androidx.preference.TwoStatePreference", false, loader);
        if (!preference.isAssignableFrom(state)) {
            throw new IllegalStateException("Unexpected boolean preference base class");
        }
        requireReturn(preference.getMethod("getKey"), String.class);
        requireReturn(preference.getMethod("setEnabled", boolean.class), void.class);
        add(plan, preference.getDeclaredMethod("getPersistedBoolean", boolean.class),
                rowPersistence(state, preferences, false));
        add(plan, preference.getDeclaredMethod("persistBoolean", boolean.class),
                rowPersistence(state, preferences, true));
        add(plan, state.getDeclaredMethod("setChecked", boolean.class), new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Boolean desired = desiredForPreference(preferences, param.thisObject);
                if (desired != null) {
                    param.args[0] = desired;
                }
            }
        });

        if (adaptive) {
            addAdaptiveRowBindings(plan, preference, state, preferences);
            return;
        }
        addRowGuards(plan, preference, state, preferences);
        Class<?> fragment = Class.forName(
                "com.xiaomi.market.business_ui.settings.function.FunctionSettingsFragment", false, loader);
        addPreferenceFragmentBindings(plan, fragment, preference, state, preferences);
        if (snapshot) {
            Class<?> recommend = Class.forName(
                    "com.xiaomi.market.business_ui.settings.recommend.RecommendSettingsFragment", false, loader);
            addPreferenceFragmentBindings(plan, recommend, preference, state,
                    Collections.singletonMap(Policy.PERSONALIZED_KEY, false));
        }
    }

    private static XC_MethodHook rowPersistence(Class<?> state, Map<String, Boolean> preferences, boolean write) {
        return new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Boolean desired = adaptiveRowValue(param.thisObject, state, preferences);
                if (desired != null) {
                    param.setResult(write ? Boolean.TRUE : desired);
                }
            }
        };
    }

    private static void addAdaptiveRowBindings(List<Binding> plan, Class<?> preference, Class<?> state,
            Map<String, Boolean> preferences) throws Exception {
        add(plan, preference.getDeclaredMethod("onAttached"), new XC_MethodHook() {
            @Override
            protected void afterHookedMethod(MethodHookParam param) {
                lockAdaptiveRow(param.thisObject, state, preferences);
            }
        });
        addRowGuards(plan, preference, state, preferences);
    }

    private static void addRowGuards(List<Binding> plan, Class<?> preference, Class<?> state,
            Map<String, Boolean> preferences) throws Exception {
        add(plan, preference.getDeclaredMethod("setEnabled", boolean.class), new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (adaptiveRowValue(param.thisObject, state, preferences) != null) {
                    param.args[0] = false;
                }
            }
        });
        add(plan, preference.getDeclaredMethod("callChangeListener", Object.class), new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (adaptiveRowValue(param.thisObject, state, preferences) != null) {
                    param.setResult(false);
                }
            }
        });
    }

    private static Boolean adaptiveRowValue(Object row, Class<?> state, Map<String, Boolean> preferences) {
        return state.isInstance(row) ? desiredForPreference(preferences, row) : null;
    }

    private static void lockAdaptiveRow(Object row, Class<?> state, Map<String, Boolean> preferences) {
        Boolean value = adaptiveRowValue(row, state, preferences);
        if (value != null) {
            XposedHelpers.callMethod(row, "setChecked", value);
            XposedHelpers.callMethod(row, "setEnabled", false);
        }
    }

    private static void addPreferenceFragmentBindings(List<Binding> plan, Class<?> fragment,
            Class<?> preference, Class<?> state, Map<String, Boolean> preferences) throws Exception {
        if (!preference.isAssignableFrom(fragment.getMethod("findPreference", CharSequence.class).getReturnType())) {
            throw new IllegalStateException("Unexpected findPreference return type");
        }
        add(plan, fragment.getDeclaredMethod("onPreferenceChange", preference, Object.class),
                new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        if (adaptiveRowValue(param.args[0], state, preferences) != null) {
                            param.setResult(false);
                        }
                    }
                });
        add(plan, fragment.getDeclaredMethod("onCreatePreferences", android.os.Bundle.class, String.class),
                new XC_MethodHook() {
                    @Override
                    protected void afterHookedMethod(MethodHookParam param) {
                        lockPreferenceRows(param.thisObject, state, preferences);
                    }
                });
    }

    private static void lockPreferenceRows(Object fragment, Class<?> state, Map<String, Boolean> preferences) {
        for (Map.Entry<String, Boolean> entry : preferences.entrySet()) {
            Object item = XposedHelpers.callMethod(fragment, "findPreference", entry.getKey());
            if (state.isInstance(item)) {
                XposedHelpers.callMethod(item, "setChecked", entry.getValue());
                XposedHelpers.callMethod(item, "setEnabled", false);
            }
        }
    }

    private static List<Method> resolveOrchardMethods(Class<?> sdk) throws Exception {
        Class<?>[] prefix = {android.app.Activity.class, String.class, String.class,
                Integer.class, java.util.Map.class};
        // Counting five overloads is insufficient: require the five observed canonical signatures.
        for (int length = 1; length <= prefix.length; length++) {
            validateOrchardMethod(sdk.getDeclaredMethod("launchOrchard", java.util.Arrays.copyOf(prefix, length)));
        }
        List<Method> methods = new ArrayList<>();
        for (Method method : sdk.getDeclaredMethods()) {
            if (method.getName().equals("launchOrchard")
                    || (method.getName().startsWith("launchOrchardH5")
                        && !method.getName().endsWith("$default"))) {
                validateOrchardMethod(method);
                methods.add(method);
            }
        }
        return methods;
    }

    private static void validateOrchardMethod(Method method) {
        requireReturn(method, void.class);
        Class<?>[] parameters = method.getParameterTypes();
        Class<?>[] prefix = {android.app.Activity.class, String.class, String.class,
                Integer.class, java.util.Map.class, boolean.class};
        boolean h5 = method.getName().startsWith("launchOrchardH5");
        if (java.lang.reflect.Modifier.isStatic(method.getModifiers())
                || java.lang.reflect.Modifier.isAbstract(method.getModifiers())
                || parameters.length < 1 || parameters.length > 7 || (h5 && parameters.length != 5)) {
            throw new IllegalStateException("Unexpected orchard launch signature: " + method);
        }
        for (int index = 0; index < Math.min(parameters.length, prefix.length); index++) {
            if (parameters[index] != prefix[index]) {
                throw new IllegalStateException("Unexpected orchard launch parameter: " + method);
            }
        }
        if (parameters.length == 7 && (parameters[6].isPrimitive() || parameters[6].isArray())) {
            throw new IllegalStateException("Unexpected orchard callback type: " + method);
        }
    }

    private static void validateSettingsSchema(Context context, boolean snapshot) throws Exception {
        int id = context.getResources().getIdentifier("function_settings", "xml", Policy.TARGET);
        if (id == 0) {
            throw new IllegalStateException("Missing function_settings resource");
        }
        List<String> keys = new ArrayList<>();
        List<Integer> groups = new ArrayList<>();
        int group = -1;
        XmlResourceParser parser = context.getResources().getXml(id);
        try {
            for (int event = parser.getEventType(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
                if (event != XmlPullParser.START_TAG) {
                    continue;
                }
                if (parser.getName().endsWith("PreferenceCategory")) {
                    group++;
                }
                String key = parser.getAttributeValue("http://schemas.android.com/apk/res/android", "key");
                if (key != null) {
                    if (!parser.getName().endsWith("CheckBoxPreference")) {
                        throw new IllegalStateException("Unexpected keyed preference type: " + parser.getName());
                    }
                    keys.add(key);
                    groups.add(group);
                }
            }
        } finally {
            parser.close();
        }
        if (group != 3 || !Policy.matchesSettingsSchema(keys, groups, snapshot)) {
            throw new IllegalStateException("Settings schema changed: " + keys);
        }
    }

    private static Map<String, Boolean> discoverAdaptivePreferences(Context context) throws Exception {
        AdaptiveTargets targets = new AdaptiveTargets();
        for (String menu : new String[] {"function_settings", "recommend_settings"}) {
            int id = context.getResources().getIdentifier(menu, "xml", Policy.TARGET);
            if (id == 0) {
                XposedBridge.log(PREFIX + "adaptive XML not found: " + menu);
                continue;
            }
            readSettingsXml(context, id, targets::observe);
        }
        return targets.preferences();
    }

    private static void readSettingsXml(Context context, int id, java.util.function.BiConsumer<String, String> read)
            throws Exception {
        XmlResourceParser parser = context.getResources().getXml(id);
        try {
            for (int event = parser.getEventType(); event != XmlPullParser.END_DOCUMENT; event = parser.next()) {
                if (event == XmlPullParser.START_TAG) {
                    String key = parser.getAttributeValue("http://schemas.android.com/apk/res/android", "key");
                    if (key != null) {
                        read.accept(key, parser.getName());
                    }
                }
            }
        } finally {
            parser.close();
        }
    }

    private static void validatePersonalizedSetting(Context context) throws Exception {
        int id = context.getResources().getIdentifier("recommend_settings", "xml", Policy.TARGET);
        if (id == 0) {
            throw new IllegalStateException("Missing recommend_settings resource");
        }
        AdaptiveTargets targets = new AdaptiveTargets();
        readSettingsXml(context, id, targets::observe);
        if (!targets.switchKeys().contains(Policy.PERSONALIZED_KEY)) {
            throw new IllegalStateException("Unexpected personalized service preference");
        }
    }

    private static XC_MethodHook preferenceRead(Map<String, Boolean> preferences) {
        return new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                Boolean desired = preferences.get(param.args[0]);
                if (desired != null) {
                    param.setResult(desired);
                }
            }
        };
    }

    private static XC_MethodHook preferenceWrite(Map<String, Boolean> preferences, boolean synchronous) {
        return new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                if (preferences.containsKey(param.args[0])) {
                    param.setResult(synchronous ? Boolean.TRUE : null);
                }
            }
        };
    }

    private static XC_MethodHook constant(final Object value) {
        return new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                param.setResult(value);
            }
        };
    }

    private static Boolean desiredForPreference(Map<String, Boolean> preferences, Object preference) {
        if (preference == null) {
            return null;
        }
        return preferences.get(XposedHelpers.callMethod(preference, "getKey"));
    }

    private static void hideEntrance(Object instance) {
        if (instance instanceof View) {
            View view = (View) instance;
            view.setOnClickListener(null);
            view.setClickable(false);
            view.setEnabled(false);
            view.setVisibility(View.GONE);
        }
    }

    private static void add(List<Binding> plan, Method method, XC_MethodHook callback) {
        String name = method.getName();
        boolean staticUtility = method.getDeclaringClass().getName().equals("com.xiaomi.market.util.PrefUtils")
                || method.getDeclaringClass().getName().equals("com.xiaomi.market.util.SettingsUtils")
                || method.getDeclaringClass().getName().equals("com.xiaomi.market.util.OrchardEntranceManager");
        if (java.lang.reflect.Modifier.isStatic(method.getModifiers()) != staticUtility
                || java.lang.reflect.Modifier.isAbstract(method.getModifiers())) {
            throw new IllegalStateException("Unexpected hook dispatch type: " + method);
        }
        if (name.equals("getEntranceConfig")) {
            if (!method.getReturnType().getName().equals("com.xiaomi.market.util.EntranceConfig")) {
                throw new IllegalStateException("Unexpected entrance config type: " + method);
            }
        } else {
            boolean bool = Policy.GETTERS.containsKey(name) || Policy.PERSONALIZED_GETTER.equals(name)
                    || name.equals("getBoolean")
                    || name.equals("setBooleanSync") || name.equals("isOpen") || name.equals("isUserSwitchOn")
                    || name.equals("needShowAnimation") || name.equals("getPersistedBoolean")
                    || name.equals("persistBoolean") || name.equals("onPreferenceChange")
                    || name.equals("callChangeListener") || name.equals("isEnabled");
            requireReturn(method, bool ? boolean.class : void.class);
        }
        method.setAccessible(true);
        plan.add(new Binding(method, callback));
    }

    private static void requireReturn(Method method, Class<?> expected) {
        if (method.getReturnType() != expected) {
            throw new IllegalStateException("Unexpected return type: " + method);
        }
    }

    private static final class Binding {
        final Method method;
        final XC_MethodHook callback;

        Binding(Method method, XC_MethodHook callback) {
            this.method = method;
            this.callback = callback;
        }
    }
}
