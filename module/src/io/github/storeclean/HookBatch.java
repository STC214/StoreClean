package io.github.storeclean;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;
import java.util.function.Function;

/** Install one independent hook group, rolling back its partial installation on failure. */
final class HookBatch {
    private HookBatch() {}

    static <Binding, Handle> int install(List<Binding> plan, Function<Binding, Handle> register,
            Consumer<Handle> unregister) {
        List<Handle> installed = new ArrayList<>(plan.size());
        try {
            for (Binding binding : plan) {
                Handle handle = register.apply(binding);
                if (handle == null) {
                    throw new IllegalStateException("Hook registration returned no rollback handle");
                }
                installed.add(handle);
            }
            return installed.size();
        } catch (RuntimeException | Error failure) {
            for (int i = installed.size() - 1; i >= 0; i--) {
                try {
                    unregister.accept(installed.get(i));
                } catch (RuntimeException | Error cleanup) {
                    if (cleanup != failure) {
                        failure.addSuppressed(cleanup);
                    }
                }
            }
            throw failure;
        }
    }
}
