package de.robv.android.xposed;

/** Host-test fake only; never included in the module APK. */
public abstract class XC_MethodHook {
    protected void beforeHookedMethod(MethodHookParam param) throws Throwable {}

    protected void afterHookedMethod(MethodHookParam param) throws Throwable {}

    public final void probeBefore(MethodHookParam param) throws Throwable {
        beforeHookedMethod(param);
    }

    public final void probeAfter(MethodHookParam param) throws Throwable {
        afterHookedMethod(param);
    }

    public static final class MethodHookParam {
        public Object[] args;
        public Object thisObject;
        public boolean skipped;
        public Object result;
        public Throwable throwable;

        public boolean hasThrowable() { return throwable != null; }
        public Object getResult() { return result; }

        public void setResult(Object value) {
            result = value;
            throwable = null;
            skipped = true;
        }
    }
}
