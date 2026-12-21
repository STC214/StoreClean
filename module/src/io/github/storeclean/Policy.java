package io.github.storeclean;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.HashSet;
import java.util.Set;

/** Structurally selected, read-only overrides. A null result always means pass-through. */
public final class Policy {
    public static final String TARGET = "com.xiaomi.market";
    public static final String SECURITY_KEY = "pref_key_app_security_check";
    public static final String VIDEO_KEY = "pref_key_five_image_video_play";
    public static final String PERSONALIZED_KEY = "pref_key_personalized_recommend";
    static final String NEW_USER_HELP_KEY = "pref_key_notification_new_user_help";
    static final String PERSONALIZED_GETTER = "shouldShowPersonalizedRecommend";
    public static final Map<String, Boolean> PREFERENCES;
    public static final Map<String, Boolean> GETTERS;
    private static final Map<String, Boolean> SNAPSHOT_PREFERENCES;
    private static final Map<String, Boolean> SNAPSHOT_GETTERS;

    static {
        Map<String, Boolean> preferences = new LinkedHashMap<>();
        String[] off = {
            "pref_key_short_play", "pref_key_h5_topic", "pref_key_global_net",
            "pref_key_quick_app", "pref_key_cloud_game_icon", "pref_key_support_game_lottery",
            "pref_key_mini_game", "pref_key_mini_program_switch", "pref_key_need_welfare",
            "pref_key_child_mode_setting", "pref_key_orchard"
        };
        for (String key : off) {
            preferences.put(key, false);
        }
        String[] on = {
            "pref_key_phone_clean", "pref_key_app_lock", "pref_key_permission_management",
            "pref_key_milink_service"
        };
        for (String key : on) {
            preferences.put(key, true);
        }
        PREFERENCES = Collections.unmodifiableMap(preferences);

        Map<String, Boolean> getters = new LinkedHashMap<>();
        String[] disabled = {
            "isH5TopicEnabled", "isGlobalNetEnabled", "isQuickAppEnabled",
            "needAutoAddCloudGameIcon", "needAutoAddCloudGameIconForCloud", "supportGameLottery",
            "isQuickAppGameEnabled", "isMiniProgramRevisitEnabled", "isChildModeSettingCheck",
            "isOrchardEnabled"
        };
        for (String method : disabled) {
            getters.put(method, false);
        }
        String[] enabled = {
            "needBlockWelfare", "needPhoneClean", "isAppLockCheck",
            "isPermissionManagementCheck", "isMilinkServiceCheck"
        };
        for (String method : enabled) {
            getters.put(method, true);
        }
        GETTERS = Collections.unmodifiableMap(getters);

        // 4.131.10: captured off switches plus the user's explicitly disabled features.
        Map<String, Boolean> snapshotPreferences = new LinkedHashMap<>(preferences);
        snapshotPreferences.values().removeAll(Collections.singleton(true));
        snapshotPreferences.put(VIDEO_KEY, false);
        snapshotPreferences.put(PERSONALIZED_KEY, false);
        SNAPSHOT_PREFERENCES = Collections.unmodifiableMap(snapshotPreferences);

        Map<String, Boolean> snapshotGetters = new LinkedHashMap<>(getters);
        for (String method : new String[] {"needPhoneClean", "isAppLockCheck",
                "isPermissionManagementCheck", "isMilinkServiceCheck"}) {
            snapshotGetters.remove(method);
        }
        // needBlockWelfare has inverse polarity: true corresponds to its switch being off.
        snapshotGetters.put(PERSONALIZED_GETTER, false);
        SNAPSHOT_GETTERS = Collections.unmodifiableMap(snapshotGetters);
    }

    private Policy() {}

    public static Map<String, Boolean> preferences(boolean snapshot) {
        return snapshot ? SNAPSHOT_PREFERENCES : PREFERENCES;
    }

    public static Map<String, Boolean> getters(boolean snapshot) {
        return snapshot ? SNAPSHOT_GETTERS : GETTERS;
    }

    public static int settingsGroup(String key) {
        if (SECURITY_KEY.equals(key) || Boolean.TRUE.equals(preference(key))) {
            return 2;
        }
        if ("pref_key_short_play".equals(key) || "pref_key_h5_topic".equals(key)
                || "pref_key_global_net".equals(key) || "pref_key_quick_app".equals(key)) {
            return 0;
        }
        if ("pref_key_cloud_game_icon".equals(key) || "pref_key_support_game_lottery".equals(key)
                || "pref_key_mini_game".equals(key) || "pref_key_mini_program_switch".equals(key)) {
            return 1;
        }
        return preference(key) == null ? -1 : 3;
    }

    public static boolean matchesSettingsSchema(List<String> keys, List<Integer> groups) {
        return matchesSettingsSchema(keys, groups, false);
    }

    public static boolean matchesSettingsSchema(List<String> keys, List<Integer> groups, boolean snapshot) {
        if (keys.size() != (snapshot ? 17 : 16) || groups.size() != keys.size()) {
            return false;
        }
        Set<String> seen = new HashSet<>();
        for (int index = 0; index < keys.size(); index++) {
            String key = keys.get(index);
            int expectedGroup = snapshot && VIDEO_KEY.equals(key) ? 3 : settingsGroup(key);
            if (!seen.add(key) || expectedGroup < 0 || !Integer.valueOf(expectedGroup).equals(groups.get(index))) {
                return false;
            }
        }
        return seen.containsAll(PREFERENCES.keySet()) && seen.contains(SECURITY_KEY)
                && (!snapshot || seen.contains(VIDEO_KEY));
    }

    public static Boolean preference(String key) {
        return PREFERENCES.get(key);
    }
}
