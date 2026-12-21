package io.github.storeclean;

import java.util.List;

public final class AdRulesTest {
    public static void main(String[] args) throws Throwable {
        check(AdRules.forPackage("com.android.browser").isEmpty()
                && AdRules.forPackage("com.miui.weather2").isEmpty()
                && AdRules.forPackage(Policy.TARGET).isEmpty(), "scope stays opt-in and package-specific");
        List<AdRules.Rule> search = AdRules.forPackage(AdRules.SEARCH);
        check(search.get(0).matches("SearchSettings.xml", "common_hint")
                && !search.get(0).matches("elsewhere.xml", "common_hint")
                && search.get(2).hasAnchor((resource, key) -> resource.equals(">preferences_home_module")
                        && key.equals("common_hot")), "settings file and hot-list navigation anchor");
        check(search.get(3).hasAnchor((anchor, key) -> anchor.endsWith(".Miui13SearchWidget")
                        && key.equals(AdRules.SEARCH_WIDGET))
                && search.get(3).matches("kv_prefs.xml", AdRules.SEARCH_WIDGET)
                && !search.get(3).matches("SearchSettings.xml", AdRules.SEARCH_WIDGET)
                && !search.get(3).matches("kv_prefs.xml", "pre_hotword_popup_view"), "separate widget rule");
        for (String untouched : new String[] {"common_scan", "ad_filtering", "common_recent_apps",
                "hotlist_qt_user_open", "hotlist_enabled", "pref_app_rec_app_game_box"}) {
            check(search.stream().noneMatch(r -> r.matches("SearchSettings.xml", untouched)), "untouched " + untouched);
        }
        List<AdRules.Rule> downloads = AdRules.forPackage(AdRules.DOWNLOADS);
        check(downloads.get(0).matches(AdRules.DOWNLOADS + "_preferences.xml", "Banner_show")
                && !downloads.get(0).matches("other.xml", "Banner_show")
                && downloads.get(1).matches(AdRules.DOWNLOADS + "_preferences.xml", "key_rank_show"), "download boundaries");
        check(downloads.stream().noneMatch(r -> r.matches(AdRules.DOWNLOADS + "_preferences.xml",
                "pref_info_flow_only_wifi_load")), "WLAN rule not changed");
        AdRules.Rule minigame = downloads.get(2);
        String downloadPrefs = AdRules.DOWNLOADS + "_preferences.xml";
        check(minigame.hasAnchor((screen, key) -> "prefs_info_flow".equals(screen) && "pref_minigame_show".equals(key))
                && minigame.matches(downloadPrefs, "key_minigame_show")
                && !minigame.matches("other.xml", "key_minigame_show")
                && !minigame.matches(downloadPrefs, "pref_minigame_show")
                && !minigame.matches(downloadPrefs, "minigame_dl_permanent_hide"),
                "download mini-games use a non-persistent row and an independent Boolean store key");
        List<AdRules.Rule> assistant = AdRules.forPackage(AdRules.ASSISTANT);
        check(assistant.get(0).hasAnchor((resource, key) -> resource.equals("pa_settings_preference_lite")
                        && key.equals("pref_key_recommend_card"))
                && !assistant.get(0).hasAnchor((resource, key) -> false)
                && assistant.get(0).matches(null, "recommend_card_switch_status"), "verified variants only");
        check(AdRules.forPackage(AdRules.THEMES).stream().noneMatch(r -> r.matches(
                AdRules.THEMES + "_preferences.xml", "key_local_mode")), "theme local mode must not change");
        check(!Policy.preferences(true).containsKey(Policy.NEW_USER_HELP_KEY)
                && Policy.preference("pref_key_update_notification") == null, "independent Market notification rule");
        check(ScopedAdHooks.livePreferenceFile(AndroidFiles.class).getName().equals("mFile"),
                "Android's separate backup file must not disable the live preference backend");
        check(ScopedAdHooks.livePreferenceFile(RenamedFile.class).getName().equals("location"),
                "a uniquely typed renamed field can be resolved");
        try {
            ScopedAdHooks.livePreferenceFile(AmbiguousFiles.class);
            throw new AssertionError("Ambiguous preference file resolved");
        } catch (IllegalStateException expected) {
            // No guessing which of two renamed files is live.
        }
        boolean[] systemEnabled = {true};
        IllegalStateException failedAfterWrite = new IllegalStateException("vendor setter threw after writing");
        try {
            ScopedAdHooks.installSystemPolicy(() -> systemEnabled[0], value -> {
                systemEnabled[0] = value;
                if (!value) {
                    throw failedAfterWrite;
                }
            }, () -> { throw new AssertionError("registered after failed write"); });
            throw new AssertionError("failed write reported success");
        } catch (IllegalStateException failure) {
            check(failure == failedAfterWrite && systemEnabled[0], "partial system write rolled back");
        }
        ScopedAdHooks.installSystemPolicy(() -> systemEnabled[0], value -> systemEnabled[0] = value,
                () -> check(!systemEnabled[0], "register only after system state verifies off"));
        check(!systemEnabled[0], "successful system policy keeps off");
        checkBooleanRead(downloads);
        System.out.println("PASS scoped ad rules: isolated packages, verified aliases, exact stores and preserved non-target settings");
    }

    private static void checkBooleanRead(List<AdRules.Rule> rules) throws Throwable {
        java.io.File root = new java.io.File(".").getCanonicalFile();
        AndroidFiles owner = new AndroidFiles();
        owner.mFile = new java.io.File(root, AdRules.DOWNLOADS + "_preferences.xml");
        de.robv.android.xposed.XC_MethodHook hook = ScopedAdHooks.booleanPreferenceRead(
                ScopedAdHooks.livePreferenceFile(AndroidFiles.class), java.util.Collections.singleton(root), rules);
        de.robv.android.xposed.XC_MethodHook.MethodHookParam call =
                new de.robv.android.xposed.XC_MethodHook.MethodHookParam();
        call.thisObject = owner;
        call.args = new Object[]{"key_minigame_show", true};
        call.result = true;
        hook.probeBefore(call);
        check(!call.skipped, "original Boolean getter must run to detect a type change");
        hook.probeAfter(call);
        check(Boolean.FALSE.equals(call.result), "confirmed Boolean result is forced off");
        call.skipped = false;
        call.result = null;
        ClassCastException failure = new ClassCastException("repurposed key");
        call.throwable = failure;
        hook.probeAfter(call);
        check(call.throwable == failure && !call.skipped, "non-Boolean preference retains native failure");
        call.throwable = null;
        call.result = true;
        owner.mFile = new java.io.File(root, "other.xml");
        hook.probeAfter(call);
        check(Boolean.TRUE.equals(call.result) && !call.skipped, "same key in another file is untouched");
    }

    private static void check(boolean value, String reason) {
        if (!value) {
            throw new AssertionError(reason);
        }
    }

    private static final class AndroidFiles {
        java.io.File mFile;
        java.io.File mBackupFile;
    }

    private static final class RenamedFile {
        java.io.File location;
    }

    private static final class AmbiguousFiles {
        java.io.File first;
        java.io.File second;
    }
}
