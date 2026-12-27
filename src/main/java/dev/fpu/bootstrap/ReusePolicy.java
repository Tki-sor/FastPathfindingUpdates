package dev.fpu.bootstrap;

import java.lang.reflect.Method;
import java.util.Collection;
import java.util.ConcurrentModificationException;
import java.util.HashSet;
import java.util.Optional;
import java.util.Set;

/** Called once during mixin selection. Unknown code may write between two queries in a tick. */
final class ReusePolicy {
    private static final String SELF = "fastpathfindingupdates";

    static boolean allowed(String loader) {
        try {
            if ("fabric".equals(loader)) return fabric();
            if ("forge".equals(loader) || "neoforge".equals(loader)) return fml(loader);
            return fallback("unknown loader " + loader);
        } catch (ReflectiveOperationException | SecurityException | LinkageError | ConcurrentModificationException e) {
            return fallback("cannot enumerate " + loader + " mods: " + e);
        }
    }

    private static boolean fml(String loader) throws ReflectiveOperationException {
        String pkg = ("forge".equals(loader) ? "net.minecraftforge" : "net.neoforged") + ".fml.loading.";
        Class<?> api = Class.forName(pkg + "LoadingModList");
        Object list = api.getMethod("get").invoke(null);
        if (list == null || !(api.getMethod("getMods").invoke(list) instanceof Collection<?> mods)) {
            return fallback("unavailable " + loader + " mod list");
        }
        Method getId = Class.forName(pkg + "moddiscovery.ModInfo").getMethod("getModId");
        var missing = new HashSet<>(Set.of("minecraft", loader, SELF));
        for (Object mod : mods) {
            if (!getId.getDeclaringClass().isInstance(mod)) return fallback("unknown " + loader + " mod entry");
            Object id = getId.invoke(mod);
            if (!missing.remove(id)) return fallback("extra or duplicate mod " + id);
        }
        return missing.isEmpty() || fallback("incomplete mod list, missing " + missing);
    }

    private static boolean fabric() throws ReflectiveOperationException {
        Class<?> api = Class.forName("net.fabricmc.loader.api.FabricLoader");
        Object loader = api.getMethod("getInstance").invoke(null);
        if (loader == null || !(api.getMethod("getAllMods").invoke(loader) instanceof Collection<?> mods)) {
            return fallback("unavailable Fabric mod list");
        }
        Class<?> container = Class.forName("net.fabricmc.loader.api.ModContainer");
        Method metadata = container.getMethod("getMetadata");
        Method getId = metadata.getReturnType().getMethod("getId");
        var missing = new HashSet<>(Set.of("minecraft", "java", "fabricloader", SELF));
        boolean extras = false;
        for (Object mod : mods) {
            if (!container.isInstance(mod)) return fallback("unknown Fabric mod entry");
            Object info = metadata.invoke(mod);
            if (info == null) return fallback("missing Fabric mod metadata");
            Object id = getId.invoke(info);
            // Fabric Loader 0.20.1 bundles MixinExtras. A standalone copy is a different input.
            if ("mixinextras".equals(id) && !extras) {
                Object parent = container.getMethod("getContainingMod").invoke(mod);
                if (!(parent instanceof Optional<?> owner) || !container.isInstance(owner.orElse(null))) {
                    return fallback("unverified MixinExtras origin");
                }
                Object parentInfo = metadata.invoke(owner.get());
                if (parentInfo == null || !"fabricloader".equals(getId.invoke(parentInfo))) {
                    return fallback("external MixinExtras");
                }
                extras = true;
            } else if (!missing.remove(id)) {
                return fallback("extra or duplicate mod " + id);
            }
        }
        return missing.isEmpty() || fallback("incomplete mod list, missing " + missing);
    }

    private static boolean fallback(String reason) {
        System.out.println("[FPU] same-tick reuse disabled, synchronizing each query: " + reason);
        return false;
    }

    private ReusePolicy() {}
}
