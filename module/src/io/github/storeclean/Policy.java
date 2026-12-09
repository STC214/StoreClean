package io.github.storeclean;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.List;
import java.util.HashSet;
import java.util.Set;

/** Version-gated, read-only overrides. A null result always means pass-through. */
public final class Policy {
    public static final String TARGET = "com.xiaomi.market";
    public static final String SECURITY_KEY = "pref_key_app_security_check";
    public static final String VIDEO_KEY = "pref_key_five_image_video_play";
    public static final String PERSONALIZED_KEY = "pref_key_personalized_recommend";
    static final String PERSONALIZED_GETTER = "shouldShowPersonalizedRecommend";
    public static final Map<String, Boolean> PREFERENCES;
    public static final Map<String, Boolean> GETTERS;
    private static final String SNAPSHOT_VERSION = "4.131.10";
    private static final long SNAPSHOT_CODE = 40008800L;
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

    public static boolean supports(String name, long code) {
        return ("4.126.10".equals(name) && code == 40007640L)
                || ("4.126.s.1".equals(name) && code == 40007621L)
                || ("4.126.s.2".equals(name) && code == 40007622L)
                || ("4.127.11".equals(name) && code == 40007661L)
                || (usesSnapshot(name) && code == SNAPSHOT_CODE);
    }

    public static boolean usesSnapshot(String name) {
        return SNAPSHOT_VERSION.equals(name);
    }

    static boolean allowsUpdateOrdering(String name, long code) {
        if (usesSnapshot(name)) {
            return code == SNAPSHOT_CODE;
        }
        // Nearby builds on the same app branch are candidates, not verified matches.
        return name != null && name.matches("4\\.131\\.(?:1[1-9]|[2-9][0-9])")
                && code > SNAPSHOT_CODE && code <= SNAPSHOT_CODE + 999;
    }

    static boolean allowsUpdateConfirmation(String name, long code) {
        return usesSnapshot(name) && code == SNAPSHOT_CODE;
    }

    public static Map<String, Boolean> preferences(boolean snapshot) {
        return snapshot ? SNAPSHOT_PREFERENCES : PREFERENCES;
    }

    public static Map<String, Boolean> getters(boolean snapshot) {
        return snapshot ? SNAPSHOT_GETTERS : GETTERS;
    }

    /** Candidate only: the caller must validate the menu and every hook before registration. */
    public static boolean allowsStructuralProbe(String name, long code) {
        if (name == null || usesSnapshot(name) || code < 40000000L || code >= 50000000L) {
            return false;
        }
        for (String known : new String[] {"4.126.10", "4.126.s.1", "4.126.s.2", "4.127.11"}) {
            if (known.equals(name)) {
                return false; // A known name with the wrong code must not bypass its gate.
            }
        }
        return name.matches("4\\.\\d+\\.(?:s\\.)?\\d+");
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
