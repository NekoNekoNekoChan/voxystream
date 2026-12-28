package dev.lodsync.client;

import java.util.*;
import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.*;

public final class OptionalVoxy implements IMixinConfigPlugin {
    private static final Map<String, String> SUPPORTED_COMMITS = Map.of(
            "0.2.18-beta", "4643445ea36efe4069a8839037ce40f435d88766",
            "0.2.14-alpha", "41dd201d3d676ce697ada40f5a3c13b25845d32b"
    );

    public static boolean supported() {
        return FabricLoader.getInstance().getModContainer("voxy").map(mod -> {
            var metadata = mod.getMetadata();
            String expectedCommit = SUPPORTED_COMMITS.get(metadata.getVersion().getFriendlyString());
            if (expectedCommit == null) return false;
            var commit = metadata.getCustomValue("commit");
            return commit != null
                    && commit.getType() == net.fabricmc.loader.api.metadata.CustomValue.CvType.STRING
                    && expectedCommit.equals(commit.getAsString());
        }).orElse(false);
    }

    public boolean shouldApplyMixin(String target, String mixin) { return supported(); }
    public void onLoad(String pkg) {}
    public String getRefMapperConfig() { return null; }
    public void acceptTargets(Set<String> own, Set<String> others) {}
    public List<String> getMixins() { return null; }
    public void preApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
    public void postApply(String name, ClassNode target, String mixin, IMixinInfo info) {}
}
