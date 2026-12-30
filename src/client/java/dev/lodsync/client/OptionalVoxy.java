package dev.lodsync.client;

import java.util.*;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.CustomValue;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.*;

public final class OptionalVoxy implements IMixinConfigPlugin {
    private static final Map<String, String> SUPPORTED_COMMITS = Map.of(
            "0.2.20-beta", "5bf33350a1cc7bb7e2b5d947b236c56d878b8a7d",
            "0.2.21-beta", "1db539c05e86e9d655f4ba4af1a349ef239c938f"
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
