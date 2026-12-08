package io.github.storeclean;

import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/** Select only uniquely declared boolean settings that already have an explicit policy. */
final class AdaptiveTargets {
    private final Set<String> seen = new HashSet<>();
    private final Set<String> switches = new java.util.LinkedHashSet<>();

    void observe(String key, String tag) {
        if (key == null || key.isEmpty()) {
            return;
        }
        if (!seen.add(key)) {
            switches.remove(key);
            return;
        }
        if (isSwitchTag(tag)) {
            switches.add(key);
        }
    }

    static boolean isSwitchTag(String tag) {
        String type = tag.substring(tag.lastIndexOf('.') + 1);
        return "CheckBoxPreference".equals(type) || "SwitchPreference".equals(type)
                || "SwitchPreferenceCompat".equals(type);
    }

    Map<String, Boolean> preferences() {
        Map<String, Boolean> matches = new LinkedHashMap<>();
        for (String key : switches) {
            if (Policy.preferences(true).containsKey(key)) {
                matches.put(key, false);
            }
        }
        return Collections.unmodifiableMap(matches);
    }

    Set<String> switchKeys() {
        return Collections.unmodifiableSet(new java.util.LinkedHashSet<>(switches));
    }

    static String keyForGetter(String method) {
        switch (method) {
            case "isH5TopicEnabled": return "pref_key_h5_topic";
            case "isGlobalNetEnabled": return "pref_key_global_net";
            case "isQuickAppEnabled": return "pref_key_quick_app";
            case "needAutoAddCloudGameIcon":
            case "needAutoAddCloudGameIconForCloud": return "pref_key_cloud_game_icon";
            case "supportGameLottery": return "pref_key_support_game_lottery";
            case "isQuickAppGameEnabled": return "pref_key_mini_game";
            case "isMiniProgramRevisitEnabled": return "pref_key_mini_program_switch";
            case "isChildModeSettingCheck": return "pref_key_child_mode_setting";
            case "isOrchardEnabled": return "pref_key_orchard";
            case "needBlockWelfare": return "pref_key_need_welfare";
            case Policy.PERSONALIZED_GETTER: return Policy.PERSONALIZED_KEY;
            default: return null;
        }
    }
}
