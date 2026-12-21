package io.github.storeclean;

import android.view.View;
import de.robv.android.xposed.XC_MethodHook;
import java.lang.reflect.Method;
import java.util.Map;

/** Exercises production callbacks using explicit host fakes, not a real Xposed engine. */
public final class HookCallbackTest {
    public static void main(String[] args) throws Throwable {
        checkPreferenceCallbacks(false);
        checkPreferenceCallbacks(true);
        checkPersonalizedRow();
        checkAdaptiveDiscoveryAndCallbacks();
        checkRegisteredLateRowChanges();
        checkRowPersistenceTypeGuard();
        checkHiddenSwitchVisibility();
        checkIndependentHookBatches();
        checkOrchardCallbacks();
    }

    private static void checkPreferenceCallbacks(boolean snapshot) throws Throwable {
        Map<String, Boolean> preferences = Policy.preferences(snapshot);
        XC_MethodHook read = callback("preferenceRead", new Class<?>[] {Map.class}, preferences);
        XC_MethodHook write = callback("preferenceWrite", new Class<?>[] {Map.class, boolean.class}, preferences, false);
        XC_MethodHook sync = callback("preferenceWrite", new Class<?>[] {Map.class, boolean.class}, preferences, true);
        for (Map.Entry<String, Boolean> entry : preferences.entrySet()) {
            XC_MethodHook.MethodHookParam param = probe(read, entry.getKey(), !entry.getValue(), null);
            require(param.skipped && entry.getValue().equals(param.result), "read override");
            param = probe(write, entry.getKey(), !entry.getValue(), null);
            require(param.skipped && param.result == null, "skip void storage writer");
            param = probe(sync, entry.getKey(), !entry.getValue(), null);
            require(param.skipped && Boolean.TRUE.equals(param.result), "skip sync storage writer");
            Method desired = StoreHooks.class.getDeclaredMethod("desiredForPreference", Map.class, Object.class);
            desired.setAccessible(true);
            require(entry.getValue().equals(desired.invoke(null, preferences, new Preference(entry.getKey()))),
                    "preference key lookup");
        }
        for (String excluded : new String[] {Policy.SECURITY_KEY, "pref_key_recommend", "pref_key_privacy_reset",
                "unrelated", null,
                "pref_key_phone_clean", "pref_key_app_lock",
                "pref_key_permission_management", "pref_key_milink_service"}) {
            if (!snapshot && preferences.containsKey(excluded)) {
                continue;
            }
            for (XC_MethodHook hook : new XC_MethodHook[] {read, write, sync}) {
                require(!probe(hook, excluded, false, null).skipped, "excluded call must reach original");
                require(!probe(hook, excluded, true, null).skipped, "both excluded values pass through");
            }
        }
        if (!snapshot) {
            require(!probe(read, Policy.PERSONALIZED_KEY, true, null).skipped,
                    "legacy personalized service read is unchanged");
            require(!probe(write, Policy.PERSONALIZED_KEY, true, null).skipped,
                    "legacy personalized service write is unchanged");
        }
        System.out.println("PASS preference callbacks: snapshot=" + snapshot + " locked=" + preferences.size());
    }

    private static void checkPersonalizedRow() throws Exception {
        Method lock = StoreHooks.class.getDeclaredMethod("lockPreferenceRows", Object.class, Class.class, Map.class);
        lock.setAccessible(true);
        RecommendPage page = new RecommendPage();
        lock.invoke(null, page, CheckBox.class, java.util.Collections.singletonMap(Policy.PERSONALIZED_KEY, false));
        require(!page.service.checked && !page.service.enabled, "personalized service is unchecked and disabled");
        require(page.privacyReset.checked && page.privacyReset.enabled, "unrelated privacy row is unchanged");
        lock.invoke(null, new WrongTypePage(), CheckBox.class,
                java.util.Collections.singletonMap(Policy.PERSONALIZED_KEY, false));
        System.out.println("PASS personalized service row disabled, unrelated privacy row unchanged");
    }

    private static void checkAdaptiveDiscoveryAndCallbacks() throws Throwable {
        String retained = "pref_key_short_play";
        String duplicate = "pref_key_h5_topic";
        String wrongType = "pref_key_quick_app";
        String missing = "pref_key_global_net";
        AdaptiveTargets discovered = new AdaptiveTargets();
        discovered.observe(duplicate, "SwitchPreference");
        discovered.observe(Policy.PERSONALIZED_KEY, "androidx.preference.SwitchPreferenceCompat");
        discovered.observe(wrongType, "Preference");
        discovered.observe(retained, "CheckBoxPreference");
        discovered.observe(duplicate, "Preference");
        discovered.observe(Policy.SECURITY_KEY, "CheckBoxPreference");
        discovered.observe("pref_key_future_setting", "SwitchPreference");
        discovered.observe("pref_key_phone_clean", "SwitchPreference");
        Map<String, Boolean> selected = discovered.preferences();
        require(selected.size() == 2 && Boolean.FALSE.equals(selected.get(retained))
                && Boolean.FALSE.equals(selected.get(Policy.PERSONALIZED_KEY)), "partial discovery and moved/type-changed switch");
        require(!selected.containsKey(duplicate) && !selected.containsKey(wrongType) && !selected.containsKey(missing),
                "ambiguous, removed and wrong-type switches excluded");
        require(!discovered.switchKeys().contains(duplicate)
                        && discovered.switchKeys().contains("pref_key_future_setting")
                        && !selected.containsKey("pref_key_future_setting"),
                "display candidate discovery rejects duplicate keys but does not add locks");
        for (String getter : Policy.getters(true).keySet()) {
            require(Policy.preferences(true).containsKey(AdaptiveTargets.keyForGetter(getter)),
                    "adaptive getter has an explicitly controlled preference");
        }

        Method bind = StoreHooks.class.getDeclaredMethod(
                "addAdaptiveRowBindings", java.util.List.class, Class.class, Class.class, Map.class);
        bind.setAccessible(true);
        java.util.List<Object> bindings = new java.util.ArrayList<>();
        bind.invoke(null, bindings, AdaptiveRow.class, AdaptiveSwitch.class, selected);
        Map<String, XC_MethodHook> hooks = callbacksByName(bindings);
        AdaptiveSwitch row = new AdaptiveSwitch(Policy.PERSONALIZED_KEY);
        AdaptiveRow nonBoolean = new AdaptiveRow(Policy.PERSONALIZED_KEY);
        AdaptiveSwitch ambiguous = new AdaptiveSwitch(duplicate);
        for (AdaptiveRow item : new AdaptiveRow[] {row, nonBoolean, ambiguous}) {
            XC_MethodHook.MethodHookParam param = new XC_MethodHook.MethodHookParam();
            param.thisObject = item;
            param.args = new Object[] {true};
            hooks.get("onAttached").probeAfter(param); // A late attachment is handled without a fragment name.
            hooks.get("setEnabled").probeBefore(param);
            hooks.get("callChangeListener").probeBefore(param);
            boolean wasLocked = item == row;
            require(item.enabled == !wasLocked && item.checked == !wasLocked
                    && Boolean.valueOf(!wasLocked).equals(param.args[0]) && param.skipped == wasLocked,
                    "runtime row type, late attachment, re-enable, and toggle");
        }
        XC_MethodHook read = callback("preferenceRead", new Class<?>[] {Map.class}, selected);
        require(Boolean.FALSE.equals(probe(read, retained, true, null).result)
                && !probe(read, missing, true, null).skipped, "discovery limits underlying reads");
        System.out.println("PASS adaptive: moved/reordered/late row, duplicate and removed keys, targeted storage and UI");
    }

    private static void checkRegisteredLateRowChanges() throws Throwable {
        Method bind = StoreHooks.class.getDeclaredMethod("addPreferenceBindings", java.util.List.class,
                ClassLoader.class, Map.class, boolean.class, boolean.class);
        bind.setAccessible(true);
        for (boolean snapshot : new boolean[] {false, true}) {
            java.util.List<Object> bindings = new java.util.ArrayList<>();
            bind.invoke(null, bindings, StoreHooks.class.getClassLoader(), Policy.preferences(snapshot), snapshot, false);
            Map<String, XC_MethodHook> hooks = callbacksByName(bindings);
            Object orchard = new androidx.preference.TwoStatePreference("pref_key_orchard");
            Object privacy = new androidx.preference.TwoStatePreference(Policy.PERSONALIZED_KEY);
            for (Object row : new Object[] {orchard, privacy,
                    new androidx.preference.TwoStatePreference(Policy.SECURITY_KEY),
                    new androidx.preference.Preference("pref_key_orchard")}) {
                boolean locked = row == orchard || (row == privacy && snapshot);
                XC_MethodHook.MethodHookParam param = new XC_MethodHook.MethodHookParam();
                param.thisObject = row;
                param.args = new Object[] {true};
                if (hooks.containsKey("setEnabled")) {
                    hooks.get("setEnabled").probeBefore(param);
                }
                require(param.args[0].equals(!locked), "late re-enable must respect registered profile");
                param.args[0] = true;
                if (hooks.containsKey("callChangeListener")) {
                    hooks.get("callChangeListener").probeBefore(param);
                }
                require(param.skipped == locked && (!locked || Boolean.FALSE.equals(param.result)),
                        "replaced listener must not bypass registered profile");
            }
        }
        System.out.println("PASS registered rows stay locked on late re-enable and listener replacement");
    }

    private static Map<String, XC_MethodHook> callbacksByName(java.util.List<Object> bindings) throws Exception {
        Map<String, XC_MethodHook> hooks = new java.util.HashMap<>();
        for (Object binding : bindings) {
            java.lang.reflect.Field method = binding.getClass().getDeclaredField("method");
            java.lang.reflect.Field hook = binding.getClass().getDeclaredField("callback");
            method.setAccessible(true);
            hook.setAccessible(true);
            hooks.put(((Method) method.get(binding)).getName(), (XC_MethodHook) hook.get(binding));
        }
        return hooks;
    }

    private static void checkHiddenSwitchVisibility() {
        SwitchVisibility visibility = new SwitchVisibility();
        Object screen = new Object();
        Object reusedScreen = new Object();
        AdaptiveSwitch orchard = new AdaptiveSwitch("pref_key_orchard");
        AdaptiveSwitch existing = new AdaptiveSwitch(Policy.SECURITY_KEY);
        AdaptiveSwitch otherScreen = new AdaptiveSwitch("pref_key_orchard");
        visibility.track(screen, orchard, false);
        visibility.track(screen, existing, true);
        require(visibility.displayOnly(orchard) && orchard.checked,
                "revealed rows are read-only without changing their value");
        visibility.track(screen, orchard, true);
        require(visibility.displayOnly(orchard), "view recreation does not mistake forced visibility for native visibility");
        require(!visibility.displayOnly(existing) && !visibility.keepVisible(otherScreen, false),
                "naturally visible rows are not restricted; other screen instances are untouched");
        require(visibility.keepVisible(orchard, true) && !visibility.displayOnly(orchard),
                "native availability returns without the display restriction");
        require(visibility.keepVisible(existing, false) && visibility.displayOnly(existing),
                "a late hide request leaves an enrolled row visible and read-only");
        visibility.track(reusedScreen, existing, true);
        Map<Object, Boolean> restored = visibility.release(screen);
        require(Boolean.TRUE.equals(restored.get(orchard)) && !restored.containsKey(existing)
                        && !visibility.keepVisible(orchard, false) && visibility.displayOnly(existing),
                "closing a screen restores its own rows and leaves transferred rows under their new owner");
        require(Boolean.FALSE.equals(visibility.release(reusedScreen).get(existing)) && !visibility.displayOnly(existing),
                "closing the replacement restores the row's native hidden state");
        Object equalA = new String("equal rows");
        Object equalB = new String("equal rows");
        visibility.track(screen, equalA, false);
        require(equalA.equals(equalB) && !visibility.displayOnly(equalB) && !visibility.keepVisible(equalB, true),
                "value equality must not leak read-only state to another row instance");
        require(AdaptiveTargets.isSwitchTag("androidx.preference.SwitchPreferenceCompat")
                && !AdaptiveTargets.isSwitchTag("Preference") && !AdaptiveTargets.isSwitchTag("PreferenceCategory"),
                "reveal candidates are switches, not menus or links");
        System.out.println("PASS visibility: initially hidden, late hide and reveal, unchanged value and other screen");
    }

    private static void checkRowPersistenceTypeGuard() throws Throwable {
        Map<String, Boolean> preferences = java.util.Collections.singletonMap(Policy.PERSONALIZED_KEY, false);
        for (boolean write : new boolean[] {false, true}) {
            XC_MethodHook hook = callback("rowPersistence",
                    new Class<?>[] {Class.class, Map.class, boolean.class},
                    AdaptiveSwitch.class, preferences, write);
            XC_MethodHook.MethodHookParam row = new XC_MethodHook.MethodHookParam();
            row.thisObject = new AdaptiveRow(Policy.PERSONALIZED_KEY);
            hook.probeBefore(row);
            require(!row.skipped, "same-key non-switch persistence must pass through");
            row.thisObject = new AdaptiveSwitch(Policy.PERSONALIZED_KEY);
            hook.probeBefore(row);
            require(row.skipped && Boolean.valueOf(write).equals(row.result),
                    "only the matched boolean switch receives the persistence override");
        }
        System.out.println("PASS typed persistence guard for same-key non-switch rows");
    }

    private static void checkIndependentHookBatches() {
        java.util.Set<String> active = new java.util.LinkedHashSet<>();
        java.util.List<String> rolledBack = new java.util.ArrayList<>();
        require(HookBatch.install(java.util.Collections.singletonList("lock"), name -> {
            active.add(name);
            return name;
        }, active::remove) == 1, "required hook registered");
        try {
            HookBatch.install(java.util.Arrays.asList("display-one", "display-two", "fail"), name -> {
                if ("fail".equals(name)) {
                    throw new IllegalStateException("injected registration failure");
                }
                active.add(name);
                return name;
            }, name -> {
                active.remove(name);
                rolledBack.add(name);
            });
            throw new AssertionError("visibility registration unexpectedly succeeded");
        } catch (IllegalStateException expected) {
            require(active.equals(java.util.Collections.singleton("lock")), "required hooks survive visibility failure");
            require(rolledBack.equals(java.util.Arrays.asList("display-two", "display-one")),
                    "partial visibility hooks undone in reverse order");
        }
        try {
            HookBatch.install(java.util.Arrays.asList("one", "missing"), name -> {
                if ("missing".equals(name)) {
                    return null;
                }
                active.add(name);
                return name;
            }, name -> {
                require(name != null, "never unregister an absent hook handle");
                active.remove(name);
            });
            throw new AssertionError("missing hook handle counted as success");
        } catch (IllegalStateException expected) {
            require(active.equals(java.util.Collections.singleton("lock")), "missing handle rolled back prior hooks");
        }
        System.out.println("PASS failed optional registration rolls back only display hooks");
    }

    public static class AdaptiveRow {
        private final String key;
        boolean checked = true;
        boolean enabled = true;

        AdaptiveRow(String key) { this.key = key; }
        public String getKey() { return key; }
        public void onAttached() {}
        public void setEnabled(boolean value) { enabled = value; }
        public boolean callChangeListener(Object value) { return true; }
    }

    public static final class AdaptiveSwitch extends AdaptiveRow {
        AdaptiveSwitch(String key) { super(key); }
        public void setChecked(boolean value) { checked = value; }
    }

    public static final class RecommendPage {
        final CheckBox service = new CheckBox();
        final CheckBox privacyReset = new CheckBox();

        public CheckBox findPreference(CharSequence key) {
            return Policy.PERSONALIZED_KEY.equals(key) ? service : privacyReset;
        }
    }

    public static final class WrongTypePage {
        public Object findPreference(CharSequence ignored) {
            return new Object();
        }
    }

    public static final class CheckBox {
        boolean checked = true;
        boolean enabled = true;

        public void setChecked(boolean value) { checked = value; }
        public void setEnabled(boolean value) { enabled = value; }
    }

    private static void checkOrchardCallbacks() throws Throwable {
        for (Object constant : new Object[] {false, true, null}) {
            XC_MethodHook hook = callback("constant", new Class<?>[] {Object.class}, constant);
            XC_MethodHook.MethodHookParam param = probe(hook);
            require(param.skipped && java.util.Objects.equals(param.result, constant), "constant result");
        }
        View entrance = new View();
        Method hide = StoreHooks.class.getDeclaredMethod("hideEntrance", Object.class);
        hide.setAccessible(true);
        hide.invoke(null, entrance);
        require(entrance.visibility == View.GONE && !entrance.enabled
                && !entrance.clickable && entrance.listener == null, "entrance state/click suppression");
        hide.invoke(null, new Object());
        Method resolver = StoreHooks.class.getDeclaredMethod("resolveOrchardMethods", Class.class);
        resolver.setAccessible(true);
        require(((java.util.List<?>) resolver.invoke(null, OldSdk.class)).size() == 5, "canonical old SDK plan");
        require(((java.util.List<?>) resolver.invoke(null, NewSdk.class)).size() == 8, "seven launches plus H5");
        Method validator = StoreHooks.class.getDeclaredMethod("validateOrchardMethod", Method.class);
        validator.setAccessible(true);
        for (Class<?> bad : new Class<?>[] {WrongArgument.class, WrongReturn.class, WrongStatic.class,
                WrongH5.class, WrongCallback.class}) {
            try {
                validator.invoke(null, bad.getDeclaredMethods()[0]);
                throw new AssertionError("Malformed orchard contract accepted: " + bad);
            } catch (java.lang.reflect.InvocationTargetException expected) {
                require(expected.getCause() instanceof IllegalStateException, "malformed launch rejection");
            }
        }
        try {
            resolver.invoke(null, MissingCanonical.class);
            throw new AssertionError("Noncanonical overloads accepted");
        } catch (java.lang.reflect.InvocationTargetException expected) {
            require(expected.getCause() instanceof NoSuchMethodException, "missing canonical rejection");
        }
        try {
            resolver.invoke(null, PartialSdk.class);
            throw new AssertionError("partial SDK unexpectedly satisfies the full profile");
        } catch (java.lang.reflect.InvocationTargetException expected) {
            require(expected.getCause() instanceof NoSuchMethodException, "the old adaptive resolver would drop all launches");
        }
        Method adaptive = StoreHooks.class.getDeclaredMethod("resolveAdaptiveOrchardMethods", Class.class);
        adaptive.setAccessible(true);
        java.util.List<?> remaining = (java.util.List<?>) adaptive.invoke(null, PartialSdk.class);
        require(remaining.size() == 1 && remaining.contains(PartialSdk.class.getDeclaredMethod(
                "launchOrchard", android.app.Activity.class)), "a valid orchard overload survives unrelated signature drift");
        require(((java.util.List<?>) adaptive.invoke(null, NewSdk.class)).size() == 8,
                "unchanged known orchard SDK keeps every compatible hook");
        System.out.println("PASS adaptive orchard: retain valid sibling, skip invalid/default and non-orchard methods");
        System.out.println("PASS legacy orchard callbacks with host fakes: entrance hidden; 5/8 SDK methods resolved; malformed/missing contracts rejected");
    }

    private static XC_MethodHook callback(String name, Class<?>[] types, Object... args)
            throws Exception {
        Method method = StoreHooks.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return (XC_MethodHook) method.invoke(null, args);
    }

    private static XC_MethodHook.MethodHookParam probe(XC_MethodHook hook, Object... args)
            throws Throwable {
        XC_MethodHook.MethodHookParam param = new XC_MethodHook.MethodHookParam();
        param.args = args;
        hook.probeBefore(param);
        return param;
    }

    private static void require(boolean value, String label) {
        if (!value) {
            throw new AssertionError(label);
        }
    }

    public static final class Preference {
        private final String key;

        Preference(String key) {
            this.key = key;
        }

        public String getKey() {
            return key;
        }
    }

    public static class OldSdk {
        public void launchOrchard(android.app.Activity a) {}
        public void launchOrchard(android.app.Activity a, String b) {}
        public void launchOrchard(android.app.Activity a, String b, String c) {}
        public void launchOrchard(android.app.Activity a, String b, String c, Integer d) {}
        public void launchOrchard(android.app.Activity a, String b, String c, Integer d, Map<?, ?> e) {}
    }

    public static class NewSdk {
        public void launchOrchard(android.app.Activity a) {}
        public void launchOrchard(android.app.Activity a, String b) {}
        public void launchOrchard(android.app.Activity a, String b, String c) {}
        public void launchOrchard(android.app.Activity a, String b, String c, Integer d) {}
        public void launchOrchard(android.app.Activity a, String b, String c, Integer d, Map<?, ?> e) {}
        public void launchOrchard(android.app.Activity a, String b, String c, Integer d, Map<?, ?> e, boolean f) {}
        public void launchOrchard(android.app.Activity a, String b, String c, Integer d, Map<?, ?> e, boolean f, Runnable g) {}
        public void launchOrchardH5$app_release(android.app.Activity a, String b, String c, Integer d, Map<?, ?> e) {}
    }

    public static class WrongArgument { public void launchOrchard(android.app.Activity a, int b) {} }
    public static class WrongReturn { public String launchOrchard(android.app.Activity a) { return ""; } }
    public static class WrongStatic { public static void launchOrchard(android.app.Activity a) {} }
    public static class WrongH5 { public void launchOrchardH5$app_release(android.app.Activity a) {} }
    public static class WrongCallback {
        public void launchOrchard(android.app.Activity a, String b, String c, Integer d, Map<?, ?> e, boolean f, int g) {}
    }
    public static class MissingCanonical { public void launchOrchard(android.app.Activity a, int b) {} }
    public static class PartialSdk {
        public void launchOrchard(android.app.Activity a) {}
        public void launchOrchard(android.app.Activity a, int b) {}
        public void launchOrchardH5$app_release(android.app.Activity a) {}
        public void launchOrchardH5$default(android.app.Activity a, String b, String c, Integer d, Map<?, ?> e) {}
        public void launchOtherEvent(android.app.Activity a) {}
    }
}
