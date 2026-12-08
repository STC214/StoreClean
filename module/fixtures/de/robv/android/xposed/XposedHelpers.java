package de.robv.android.xposed;

/** Host-test reflection adapter, not a replacement shipped to Android. */
public final class XposedHelpers {
    private XposedHelpers() {}

    public static Object callMethod(Object receiver, String name, Object... args) {
        try {
            for (java.lang.reflect.Method method : receiver.getClass().getMethods()) {
                Class<?>[] types = method.getParameterTypes();
                if (!name.equals(method.getName()) || types.length != args.length) {
                    continue;
                }
                boolean compatible = true;
                for (int i = 0; i < types.length; i++) {
                    Class<?> type = types[i] == boolean.class ? Boolean.class : types[i];
                    compatible &= type.isInstance(args[i]);
                }
                if (compatible) {
                    return method.invoke(receiver, args);
                }
            }
            throw new NoSuchMethodException(receiver.getClass().getName() + "." + name);
        } catch (ReflectiveOperationException failure) {
            throw new AssertionError(failure);
        }
    }
}
