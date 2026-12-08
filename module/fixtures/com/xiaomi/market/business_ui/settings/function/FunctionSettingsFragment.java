package com.xiaomi.market.business_ui.settings.function;

import android.os.Bundle;
import androidx.preference.Preference;

public final class FunctionSettingsFragment {
    public Preference findPreference(CharSequence key) { return null; }
    public boolean onPreferenceChange(Preference row, Object value) { return true; }
    public void onCreatePreferences(Bundle state, String root) {}
}
