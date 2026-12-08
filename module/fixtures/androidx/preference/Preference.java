package androidx.preference;

/** Host stand-in for the registered settings hook contract. */
public class Preference {
    private final String key;

    public Preference(String key) { this.key = key; }
    public String getKey() { return key; }
    public void setEnabled(boolean enabled) {}
    protected boolean getPersistedBoolean(boolean fallback) { return fallback; }
    protected boolean persistBoolean(boolean value) { return true; }
    public boolean callChangeListener(Object value) { return true; }
}
