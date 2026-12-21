package io.github.storeclean;

import android.app.Application;
import android.content.ComponentName;
import android.content.ContentResolver;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.res.Resources;
import android.content.res.XmlResourceParser;
import android.os.BaseBundle;
import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import org.xmlpull.v1.XmlPullParser;

/** Process-scoped runtime overlays, with resource evidence before any binding is attempted. */
public final class ScopedAdHooks implements IXposedHookLoadPackage {
    private static final String PREFIX = "[StoreClean/ad] ";
    private static final String XML_ANDROID = "http://schemas.android.com/apk/res/android";
    private boolean initialized;

    @Override public void handleLoadPackage(XC_LoadPackage.LoadPackageParam pkg) {
        List<AdRules.Rule> rules = AdRules.forPackage(pkg.packageName);
        if (rules.isEmpty()) {
            return;
        }
        XposedHelpers.findAndHookMethod(Application.class, "attach", Context.class, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (!param.hasThrowable()) {
                    start((Application) param.thisObject, (Context) param.args[0], pkg, rules);
                }
            }
        });
    }

    private synchronized void start(Application app, Context context, XC_LoadPackage.LoadPackageParam pkg,
            List<AdRules.Rule> rules) {
        if (initialized || !pkg.packageName.equals(context.getPackageName())) {
            return;
        }
        initialized = true;
        List<AdRules.Rule> confirmed = new ArrayList<>();
        for (AdRules.Rule rule : rules) {
            if (rule.hasAnchor((screen, key) -> anchor(context, screen, key))) {
                confirmed.add(rule);
            } else {
                XposedBridge.log(PREFIX + pkg.packageName + " no matching resource for " + rule.uiKey);
            }
        }
        List<AdRules.Rule> ui = new ArrayList<>();
        for (AdRules.Backend backend : AdRules.Backend.values()) {
            List<AdRules.Rule> batch = new ArrayList<>();
            for (AdRules.Rule rule : confirmed) {
                if (rule.backend == backend) {
                    batch.add(rule);
                }
            }
            if (batch.isEmpty()) {
                continue;
            }
            try {
                switch (backend) {
                    case PREFERENCES: installPreferences(context, batch); break;
                    case BUNDLE: installBundle(batch); break;
                    case ASSISTANT:
                        installAssistantOnCreate(app, pkg, batch);
                        continue;
                    case SYSTEM_AD: installSystemAds(context, pkg.classLoader); break;
                    default: throw new IllegalStateException("Unexpected backend " + backend);
                }
                ui.addAll(batch);
                logActive(pkg.packageName, batch);
            } catch (Exception | LinkageError unavailable) {
                XposedBridge.log(PREFIX + pkg.packageName + " " + backend + " skipped: " + unavailable);
            }
        }
        installUi(pkg, ui);
    }

    private static boolean anchor(Context ctx, String screen, String key) {
        try {
            Resources resources = ctx.getResources();
            if (screen.startsWith("!")) {
                return ctx.getPackageManager().getReceiverInfo(
                        new ComponentName(ctx.getPackageName(), screen.substring(1)), 0) != null;
            }
            if (screen.startsWith("@")) {
                return resources.getIdentifier(screen.substring(1), "string", ctx.getPackageName()) != 0;
            }
            boolean navigation = screen.startsWith(">");
            String name = navigation ? screen.substring(1) : screen;
            int id = resources.getIdentifier(name, "xml", ctx.getPackageName());
            if (id == 0) {
                return false;
            }
            int declarations = 0;
            boolean compatible = false;
            try (XmlResourceParser xml = resources.getXml(id)) {
                for (int event = xml.getEventType(); event != XmlPullParser.END_DOCUMENT; event = xml.next()) {
                    if (event != XmlPullParser.START_TAG) {
                        continue;
                    }
                    int keyId = xml.getAttributeResourceValue(XML_ANDROID, "key", 0);
                    String actual = keyId == 0 ? xml.getAttributeValue(XML_ANDROID, "key") : resources.getString(keyId);
                    if (key.equals(actual)) {
                        declarations++;
                        compatible = navigation ? "Preference".equals(xml.getName())
                                : AdaptiveTargets.isSwitchTag(xml.getName());
                    }
                }
            }
            return declarations == 1 && compatible;
        } catch (Exception | LinkageError invalid) {
            return false;
        }
    }

    private static void installPreferences(Context context, List<AdRules.Rule> rules) throws Exception {
        Class<?> prefs = Class.forName("android.app.SharedPreferencesImpl");
        Class<?> editor = Class.forName("android.app.SharedPreferencesImpl$EditorImpl");
        if (!SharedPreferences.class.isAssignableFrom(prefs) || !SharedPreferences.Editor.class.isAssignableFrom(editor)) {
            throw new IllegalStateException("Unexpected preference implementation");
        }
        // Android keeps both the live file and its backup; only the live file identifies the store.
        Field file = livePreferenceFile(prefs);
        Field parent = uniqueField(editor, prefs);
        Set<File> roots = new LinkedHashSet<>();
        roots.add(new File(context.getDataDir(), "shared_prefs").getCanonicalFile());
        roots.add(new File(context.createDeviceProtectedStorageContext().getDataDir(), "shared_prefs").getCanonicalFile());
        Method get = target(prefs, "getBoolean", boolean.class, false, String.class, boolean.class);
        Method put = target(editor, "putBoolean", SharedPreferences.Editor.class, false, String.class, boolean.class);
        Method getAll = target(prefs, "getAll", Map.class, false);
        List<Binding> plan = new ArrayList<>();
        plan.add(new Binding(get, booleanPreferenceRead(file, roots, rules)));
        plan.add(new Binding(put, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws Exception {
                Object owner = parent.get(param.thisObject);
                if (owner != null && matchedFile(file.get(owner), roots, rules, param.args[0])) {
                    param.setResult(param.thisObject); // Do not overwrite the user's stored value.
                }
            }
        }));
        plan.add(new Binding(getAll, new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) throws Exception {
                if (param.hasThrowable() || !(param.getResult() instanceof Map)) {
                    return;
                }
                Object location = file.get(param.thisObject);
                Map<?, ?> original = (Map<?, ?>) param.getResult();
                Map<Object, Object> overlay = null;
                for (Object key : original.keySet()) {
                    if (original.get(key) instanceof Boolean && matchedFile(location, roots, rules, key)) {
                        if (overlay == null) {
                            overlay = new LinkedHashMap<>(original);
                        }
                        overlay.put(key, false);
                    }
                }
                if (overlay != null) {
                    param.setResult(overlay);
                }
            }
        }));
        install(plan);
    }

    static XC_MethodHook booleanPreferenceRead(Field file, Set<File> roots, List<AdRules.Rule> rules) {
        return new XC_MethodHook() {
            @Override protected void afterHookedMethod(MethodHookParam param) throws Exception {
                // A changed key type makes SharedPreferences throw; preserve that result rather
                // than silently making a renamed or repurposed preference look like Boolean false.
                if (!param.hasThrowable() && param.getResult() instanceof Boolean
                        && matchedFile(file.get(param.thisObject), roots, rules, param.args[0])) {
                    param.setResult(false);
                }
            }
        };
    }

    private static boolean matchedFile(Object path, Set<File> roots, List<AdRules.Rule> rules, Object key) {
        if (!(path instanceof File) || !(key instanceof String)) {
            return false;
        }
        File file = (File) path;
        for (AdRules.Rule rule : rules) {
            if (rule.matches(file.getName(), key)) {
                try {
                    File canonical = file.getCanonicalFile();
                    return file.getName().equals(canonical.getName()) && roots.contains(canonical.getParentFile());
                } catch (IOException unavailable) {
                    return false;
                }
            }
        }
        return false;
    }

    private static void installBundle(List<AdRules.Rule> rules) throws Exception {
        Method read = target(BaseBundle.class, "getBoolean", boolean.class, false, String.class, boolean.class);
        Method simple = target(BaseBundle.class, "getBoolean", boolean.class, false, String.class);
        Method write = target(BaseBundle.class, "putBoolean", void.class, false, String.class, boolean.class);
        Predicate<Object> keys = k -> rules.stream().anyMatch(r -> r.matches(null, k));
        install(java.util.Arrays.asList(new Binding(read, suppress(keys, false)), new Binding(simple, suppress(keys, false)),
                new Binding(write, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) {
                        if (keys.test(param.args[0])) {
                            param.args[1] = false;
                        }
                    }
                })));
    }

    private static void installSystemAds(Context context, ClassLoader loader) throws Exception {
        Class<?> api = Class.forName("android.provider.MiuiSettings$Ad", false, loader);
        Method read = target(api, "isPersonalizedAdEnabled", boolean.class, true, ContentResolver.class);
        Method write = target(api, "setPersonalizedAdEnable", void.class, true, ContentResolver.class, boolean.class);
        ContentResolver resolver = context.getContentResolver();
        installSystemPolicy(() -> (Boolean) read.invoke(null, resolver), value -> write.invoke(null, resolver, value),
                () -> install(java.util.Arrays.asList(new Binding(read, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) { param.setResult(false); }
                }), new Binding(write, new XC_MethodHook() {
                    @Override protected void beforeHookedMethod(MethodHookParam param) { param.args[1] = false; }
                }))));
    }

    @FunctionalInterface interface ReadBoolean { boolean read() throws Exception; }
    @FunctionalInterface interface WriteBoolean { void write(boolean value) throws Exception; }

    static void installSystemPolicy(ReadBoolean read, WriteBoolean write, Runnable register) throws Exception {
        boolean original = read.read();
        try {
            if (original) {
                write.write(false);
            }
            if (read.read()) {
                throw new IllegalStateException("System provider did not verify off");
            }
            register.run();
        } catch (Exception | Error failure) {
            if (original) {
                try {
                    write.write(true);
                    if (!read.read()) {
                        throw new IllegalStateException("System preference rollback did not verify");
                    }
                } catch (Exception | Error cleanup) {
                    if (cleanup != failure) {
                        failure.addSuppressed(cleanup);
                    }
                }
            }
            throw failure;
        }
    }

    private static void installAssistantOnCreate(Application app, XC_LoadPackage.LoadPackageParam pkg,
            List<AdRules.Rule> rules) throws Exception {
        Class<?> config = Class.forName("com.miui.personalassistant.utils.n", false, pkg.classLoader);
        List<Field> carriers = new ArrayList<>();
        for (Field field : config.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || !field.getType().isInterface()) {
                continue;
            }
            try {
                if (field.getType().getMethod("getBoolean", String.class, boolean.class).getReturnType() == boolean.class
                        && field.getType().getMethod("putBoolean", String.class, boolean.class).getReturnType() == void.class) {
                    carriers.add(field);
                }
            } catch (NoSuchMethodException unrelated) {
                // Other config providers are unrelated.
            }
        }
        if (carriers.size() != 1) {
            throw new IllegalStateException("Missing or ambiguous assistant settings provider");
        }
        Field provider = carriers.get(0);
        provider.setAccessible(true);
        XC_MethodHook callback = new XC_MethodHook() {
            private boolean done;
            @Override protected void afterHookedMethod(MethodHookParam param) {
                if (done || param.hasThrowable() || param.thisObject != app) {
                    return;
                }
                done = true;
                try {
                    Object backend = provider.get(null);
                    if (backend == null) {
                        throw new IllegalStateException("Assistant settings provider not initialized");
                    }
                    Method read = instanceMethod(backend.getClass(), "getBoolean", boolean.class, String.class, boolean.class);
                    Method write = instanceMethod(backend.getClass(), "putBoolean", void.class, String.class, boolean.class);
                    Predicate<Object> keys = k -> rules.stream().anyMatch(r -> r.matches(null, k));
                    install(java.util.Arrays.asList(new Binding(read, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            if (backend == param.thisObject && keys.test(param.args[0])) {
                                param.setResult(false);
                            }
                        }
                    }), new Binding(write, new XC_MethodHook() {
                        @Override protected void beforeHookedMethod(MethodHookParam param) {
                            if (backend == param.thisObject && keys.test(param.args[0])) {
                                param.setResult(null);
                            }
                        }
                    })));
                    installUi(pkg, rules);
                    logActive(pkg.packageName, rules);
                } catch (Exception | LinkageError unavailable) {
                    XposedBridge.log(PREFIX + pkg.packageName + " assistant settings skipped: " + unavailable);
                }
            }
        };
        java.util.Objects.requireNonNull(XposedBridge.hookMethod(app.getClass().getMethod("onCreate"), callback),
                "Assistant startup hook returned no handle");
    }

    private static XC_MethodHook suppress(Predicate<Object> keys, Object result) {
        return new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) {
                if (keys.test(param.args[0])) {
                    param.setResult(result);
                }
            }
        };
    }

    private static void logActive(String pkg, Collection<AdRules.Rule> rules) {
        List<String> names = new ArrayList<>();
        for (AdRules.Rule rule : rules) {
            names.add(rule.uiKey);
        }
        XposedBridge.log(PREFIX + pkg + " verified backend locks=" + names);
    }

    private static void installUi(XC_LoadPackage.LoadPackageParam pkg, List<AdRules.Rule> rules) {
        Set<String> keys = new LinkedHashSet<>();
        for (AdRules.Rule rule : rules) {
            if (rule.screens.stream().noneMatch(s -> s.startsWith(">") || s.startsWith("!"))) {
                keys.add(rule.uiKey);
            }
        }
        if (keys.isEmpty()) {
            return;
        }
        for (String namespace : new String[] {"androidx.preference.", "android.preference."}) {
            try {
                installRows(pkg.classLoader, namespace, keys, pkg.packageName);
                XposedBridge.log(PREFIX + pkg.packageName + " verified preference rows=" + keys);
                return;
            } catch (Exception | LinkageError noBinding) {
                XposedBridge.log(PREFIX + pkg.packageName + " row binding skipped " + namespace + noBinding);
            }
        }
    }

    private interface RowKey {
        Object read(Object row) throws Exception;
    }

    private static void installRows(ClassLoader loader, String namespace, Set<String> keys, String pkg)
            throws Exception {
        Class<?> preference = Class.forName(namespace + "Preference", false, loader);
        Class<?> state = Class.forName(namespace + "TwoStatePreference", false, loader);
        if (!preference.isAssignableFrom(state)) {
            throw new IllegalStateException("Not a two-state preference API");
        }
        Method checked = instanceMethod(state, "setChecked", void.class, boolean.class);
        String[] binding = null;
        if ("androidx.preference.".equals(namespace)) {
            switch (pkg) {
                case "com.android.quicksearchbox": binding = new String[] {"l", "D", "e"}; break;
                case "com.miui.personalassistant": binding = new String[] {"l", "D", "f"}; break;
                case "com.miui.cleanmaster": binding = new String[] {"n", "t0", "g"}; break;
                case "com.android.calendar": binding = new String[] {"m", "v0", "g"}; break;
                default: break;
            }
        }
        RowKey key;
        try {
            Method method = instanceMethod(preference, "getKey", String.class);
            key = row -> method.invoke(row);
        } catch (NoSuchMethodException missing) {
            if (binding == null) {
                throw missing;
            }
            Field field = preference.getDeclaredField(binding[0]);
            if (field.getType() != String.class || Modifier.isStatic(field.getModifiers())) {
                throw new IllegalStateException("Invalid preference key field");
            }
            field.setAccessible(true);
            key = field::get;
        }
        Method enabled = namedOrAlias(preference, "setEnabled", binding == null ? null : binding[1],
                void.class, boolean.class);
        Method listener = namedOrAlias(preference, "callChangeListener", binding == null ? null : binding[2],
                boolean.class, Object.class);
        RowKey rowKey = key;
        List<Binding> plan = new ArrayList<>();
        plan.add(new Binding(checked, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws Exception {
                if (keys.contains(rowKey.read(param.thisObject))) {
                    param.args[0] = false;
                    enabled.invoke(param.thisObject, false);
                }
            }
        }));
        plan.add(new Binding(enabled, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws Exception {
                if (state.isInstance(param.thisObject) && keys.contains(rowKey.read(param.thisObject))) {
                    param.args[0] = false;
                }
            }
        }));
        plan.add(new Binding(listener, new XC_MethodHook() {
            @Override protected void beforeHookedMethod(MethodHookParam param) throws Exception {
                if (state.isInstance(param.thisObject) && keys.contains(rowKey.read(param.thisObject))) {
                    param.setResult(false);
                }
            }
        }));
        install(plan);
    }

    private static Method namedOrAlias(Class<?> owner, String name, String alias, Class<?> result,
                                       Class<?>... args) throws Exception {
        try {
            return hierarchyMethod(owner, name, result, args);
        } catch (NoSuchMethodException missing) {
            if (alias == null) {
                throw missing;
            }
            return target(owner, alias, result, false, args);
        }
    }

    private static Method hierarchyMethod(Class<?> owner, String name, Class<?> result, Class<?>... args) throws Exception {
        for (Class<?> type = owner; type != null; type = type.getSuperclass()) {
            try {
                return target(type, name, result, false, args);
            } catch (NoSuchMethodException missing) {
                // Only walk ancestors when this name/signature is absent.
            }
        }
        throw new NoSuchMethodException(name);
    }

    private static Method instanceMethod(Class<?> owner, String name, Class<?> result, Class<?>... args) throws Exception {
        Method method = owner.getMethod(name, args);
        if (Modifier.isStatic(method.getModifiers()) || Modifier.isAbstract(method.getModifiers())
                || method.getReturnType() != result) {
            throw new IllegalStateException("Unexpected method " + method);
        }
        method.setAccessible(true);
        return method;
    }

    private static Method target(Class<?> type, String name, Class<?> result, boolean isStatic, Class<?>... args)
            throws ReflectiveOperationException {
        Method method = type.getDeclaredMethod(name, args);
        if (method.getReturnType() != result || Modifier.isStatic(method.getModifiers()) != isStatic
                || Modifier.isAbstract(method.getModifiers())) {
            throw new IllegalStateException("Unexpected method " + method);
        }
        method.setAccessible(true);
        return method;
    }

    private static Field uniqueField(Class<?> type, Class<?> fieldType) {
        Field match = null;
        for (Field field : type.getDeclaredFields()) {
            if (field.getType() == fieldType && !Modifier.isStatic(field.getModifiers())) {
                if (match != null) {
                    throw new IllegalStateException("Ambiguous field on " + type.getName());
                }
                match = field;
            }
        }
        if (match == null) {
            throw new IllegalStateException("Missing field on " + type.getName());
        }
        match.setAccessible(true);
        return match;
    }

    static Field livePreferenceFile(Class<?> type) throws NoSuchFieldException {
        try {
            Field named = type.getDeclaredField("mFile");
            if (named.getType() != File.class || Modifier.isStatic(named.getModifiers())) {
                throw new IllegalStateException("Invalid live preference file field");
            }
            named.setAccessible(true);
            return named;
        } catch (NoSuchFieldException renamed) {
            return uniqueField(type, File.class);
        }
    }

    private static void install(List<Binding> plan) {
        HookBatch.install(plan, b -> XposedBridge.hookMethod(b.method, b.callback), XC_MethodHook.Unhook::unhook);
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
