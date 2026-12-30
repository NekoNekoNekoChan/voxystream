package dev.lodsync.client;

import java.util.*;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.CustomValue;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.*;

public final class OptionalVoxy implements IMixinConfigPlugin {
    private static final Map<String, String> SUPPORTED_COMMITS = Map.of(
            "0.2.17-alpha", "91c96528bc458be0646ddda2564aa90baaf639e2",
            "0.2.17-beta", "72fb44a1faff2b82a78a24ed0075fbc0fbd99e22",
            "0.2.18-beta", "b164a6d98c378ebb6bbb3e538770d76d527c001f",
            "0.2.19-beta", "02dfb1b7a91cddd02891a057cdd38478ea195c26"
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
