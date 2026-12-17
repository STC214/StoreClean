package io.github.storeclean;

import java.util.Map;

public final class PolicyTest {
    public static void main(String[] args) {
        int off = 0;
        int on = 0;
        for (Boolean value : Policy.PREFERENCES.values()) {
            if (value) {
                on++;
            } else {
                off++;
            }
        }
        require(off == 11 && on == 4, "all controlled menu options");
        require(Policy.preference(Policy.SECURITY_KEY) == null, "security exclusion");
        require(Policy.preference("unrelated") == null, "unknown key pass-through");
        require(Policy.preference(null) == null, "null key pass-through");
        require(Policy.GETTERS.size() == 15, "all getter candidates");
        require(Policy.GETTERS.get("needBlockWelfare"), "inverted welfare getter");
        require(!Policy.GETTERS.containsKey("isSupportAppSecurityCheck"), "security getter exclusion");
        java.util.List<String> keys = new java.util.ArrayList<>(Policy.PREFERENCES.keySet());
        keys.add(Policy.SECURITY_KEY);
        java.util.List<Integer> groups = new java.util.ArrayList<>();
        for (String key : keys) {
            groups.add(Policy.settingsGroup(key));
        }
        require(Policy.matchesSettingsSchema(keys, groups), "complete 16-key schema");
        require(!Policy.matchesSettingsSchema(keys, groups, true), "snapshot requires new schema");
        keys.add(Policy.VIDEO_KEY);
        groups.add(3);
        require(Policy.matchesSettingsSchema(keys, groups, true), "complete 17-key schema");
        require(!Policy.matchesSettingsSchema(keys, groups), "legacy does not accept new schema");
        keys.remove(keys.size() - 1);
        groups.remove(groups.size() - 1);
        groups.set(0, 3);
        require(!Policy.matchesSettingsSchema(keys, groups), "wrong category rejected");
        groups.set(0, Policy.settingsGroup(keys.get(0)));
        keys.set(0, "new_uncontrolled_option");
        require(!Policy.matchesSettingsSchema(keys, groups), "new setting rejected");
        keys.set(0, keys.get(1));
        require(!Policy.matchesSettingsSchema(keys, groups), "duplicate setting rejected");
        keys.remove(0);
        require(!Policy.matchesSettingsSchema(keys, groups), "missing setting rejected");
        Map<String, Boolean> before = new java.util.HashMap<>(Policy.PREFERENCES);
        Policy.preference("pref_key_short_play");
        require(before.equals(Policy.PREFERENCES), "reads do not mutate policy");
        require(Policy.preferences(true).size() == 13 && !Policy.preferences(true).containsValue(true),
                "snapshot locks only off");
        require(Boolean.FALSE.equals(Policy.preferences(true).get(Policy.VIDEO_KEY))
                        && Boolean.FALSE.equals(Policy.preferences(true).get("pref_key_orchard")),
                "explicitly disabled hidden switches");
        require(Policy.preference(Policy.PERSONALIZED_KEY) == null
                        && Boolean.FALSE.equals(Policy.preferences(true).get(Policy.PERSONALIZED_KEY))
                        && Boolean.FALSE.equals(Policy.getters(true).get(Policy.PERSONALIZED_GETTER))
                        && !Policy.GETTERS.containsKey(Policy.PERSONALIZED_GETTER)
                        && Policy.settingsGroup(Policy.PERSONALIZED_KEY) == -1,
                "4.131.10 personalized service is off, separate from the feature settings schema");
        require(Policy.getters(true).size() == 12 && Boolean.TRUE.equals(Policy.getters(true).get("needBlockWelfare"))
                        && Boolean.FALSE.equals(Policy.getters(true).get("isOrchardEnabled")),
                "snapshot only hooks getters for locked keys, preserving inverted welfare polarity");
        try {
            Policy.PREFERENCES.put("unrelated", true);
            throw new AssertionError("mutable policy");
        } catch (UnsupportedOperationException expected) {
            // Expected immutable configuration.
        }
        System.out.println("PASS: 11 off, 4 on, exclusions, complete schema checks, immutable policy");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            throw new AssertionError(message);
        }
    }
}
