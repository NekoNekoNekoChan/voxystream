package dev.lodsync.client;

import java.util.*;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.CustomValue;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.*;

public final class OptionalVoxy implements IMixinConfigPlugin {
    private static final Map<String, String> SUPPORTED_COMMITS = Map.of(
            "0.2.5-alpha", "72d1fcc",
            "0.2.6-alpha", "1c9ef1e",
            "0.2.9-alpha", "2045c3c"
    );

    public static boolean supported() {
        return FabricLoader.getInstance().getModContainer("voxy").map(mod -> {
            var metadata = mod.getMetadata();
            return supported(metadata.getVersion().getFriendlyString(), metadata.getCustomValue("commit"));
        }).orElse(false);
    }

    static boolean supported(String version, CustomValue commit) {
        String expected = version == null ? null : SUPPORTED_COMMITS.get(version);
        return expected != null && commit != null && commit.getType() == CustomValue.CvType.STRING
                && expected.equals(commit.getAsString());
    }

    public boolean shouldApplyMixin(String target, String mixin) { return supported(); }
    public void onLoad(String pkg) {}
    public String getRefMapperConfig() { return null; }
    public void acceptTargets(Set<String> own, Set<String> others) {}
    public List<String> getMixins() { return null; }
    public void preApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
    public void postApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
}
