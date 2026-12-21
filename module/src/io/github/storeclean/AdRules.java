package io.github.storeclean;

import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.function.BiPredicate;

/** Only evidenced, package-local keys. Resource variants are alternatives, not extra switches. */
final class AdRules {
    enum Backend { PREFERENCES, BUNDLE, ASSISTANT, SYSTEM_AD }

    static final class Rule {
        final Backend backend;
        final String uiKey;
        final List<String> screens;
        final List<String> keys;
        final String file;

        Rule(Backend backend, String uiKey, String file, String screens, String... keys) {
            this.backend = backend;
            this.uiKey = uiKey;
            this.file = file;
            this.screens = Collections.unmodifiableList(Arrays.asList(screens.split(" ")));
            this.keys = Collections.unmodifiableList(Arrays.asList(keys));
        }

        boolean hasAnchor(BiPredicate<String, String> probe) {
            for (String screen : screens) {
                if (probe.test(screen, uiKey)) {
                    return true;
                }
            }
            return false;
        }

        boolean matches(String preferenceFile, Object key) {
            return key instanceof String && (file == null || file.equals(preferenceFile)) && keys.contains(key);
        }
    }

    static final String SETTINGS = "com.android.settings";
    static final String GUARD = "com.miui.securitycenter";
    static final String CLEANER = "com.miui.cleanmaster";
    static final String DOWNLOADS = "com.android.providers.downloads.ui";
    static final String THEMES = "com.android.thememanager";
    static final String SEARCH = "com.android.quicksearchbox";
    static final String SEARCH_WIDGET = "miui_widget_hotword_open";
    static final String ASSISTANT = "com.miui.personalassistant";
    static final String CALENDAR = "com.android.calendar";

    private AdRules() {}

    private static Rule pref(String ui, String file, String screens, String... keys) {
        return new Rule(Backend.PREFERENCES, ui, file, screens, keys);
    }

    static List<Rule> forPackage(String pkg) {
        switch (pkg) {
            case SETTINGS:
                return Arrays.asList(new Rule(Backend.SYSTEM_AD, "personalized_ad_switch", null, "ad_service_settings"));
            case GUARD:
                return Arrays.asList(new Rule(Backend.BUNDLE, "privacy_recommend_title", null, "m_settings_privacy",
                        "key_sc_setting_news_recommend"));
            case CLEANER:
                return Arrays.asList(pref("key_information_setting_close", CLEANER + "_preferences.xml",
                        "op_settings op_settings_12", "key_information_setting_close"));
            case DOWNLOADS:
                return Arrays.asList(pref("pref_info_flow_show", DOWNLOADS + "_preferences.xml", "prefs_info_flow",
                                "pref_info_flow_show", "info_flow_show", "Banner_show"),
                        pref("pref_rank_show", DOWNLOADS + "_preferences.xml", "prefs_info_flow",
                                "pref_rank_show", "key_rank_show"),
                        pref("pref_minigame_show", DOWNLOADS + "_preferences.xml", "prefs_info_flow",
                                "key_minigame_show"));
            case THEMES:
                return Arrays.asList(pref("theme_user_agreement_remind_again", THEMES + "_preferences.xml", "preferences",
                                "theme_user_agreement_remind_again"),
                        pref("theme_recommend_trigger", THEMES + "_preferences.xml", "@recommend_trigger",
                                "theme_recommend_trigger"));
            case SEARCH:
                return Arrays.asList(pref("common_hint", "SearchSettings.xml", "preferences_home_module", "common_hint"),
                        pref("app_suggestion_download_ad", "SearchSettings.xml", "preferences_recent_apps_newstyle",
                                "app_suggestion_download_ad"),
                        pref("common_hot", "SearchSettings.xml", ">preferences_home_module", "common_hot"),
                        pref(SEARCH_WIDGET, "kv_prefs.xml", "!com.android.quicksearchbox.widget.Miui13SearchWidget",
                                SEARCH_WIDGET));
            case ASSISTANT:
                return Arrays.asList(new Rule(Backend.ASSISTANT, "pref_key_recommend_card", null,
                                "pa_settings_preference_os4 pa_settings_preference pa_settings_preference_lite",
                                "recommend_card_switch_status"),
                        new Rule(Backend.ASSISTANT, "pref_key_operation_card", null,
                                "pa_settings_preference_os4 pa_settings_preference pa_settings_preference_lite",
                                "operation_card_on"),
                        new Rule(Backend.ASSISTANT, "pref_key_personalized_recommendation", null,
                                "pa_pref_privacy_setting", "picker_personalized_recommendation"));
            case CALENDAR:
                return Arrays.asList(pref("key_content_promotion", CALENDAR + "_preferences.xml",
                        "user_experience_preferences", "key_content_promotion"));
            default:
                return Collections.emptyList();
        }
    }
}
