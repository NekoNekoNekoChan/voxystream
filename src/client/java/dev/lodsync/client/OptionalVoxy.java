package dev.lodsync.client;

import java.util.*;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.CustomValue;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.*;

public final class OptionalVoxy implements IMixinConfigPlugin {
    private static final Map<String, String> SUPPORTED_COMMITS = Map.of(
            "0.2.11-alpha", "136381a",
            "0.2.12-alpha", "1f993f8",
            "0.2.13-alpha", "3eda859081bfeef786804a92645d4ba8d010ecae",
            "0.2.15-beta", "f5b6a9ab6ebf965b7761f029c08cc0692e046d61",
            "0.2.16-beta", "59b62bee821518e06612e1d5c2c58c487bda761d"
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
