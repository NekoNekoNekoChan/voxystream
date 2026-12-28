package dev.lodsync.client;

import java.util.*;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.loader.api.metadata.CustomValue;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.*;

public final class OptionalVoxy implements IMixinConfigPlugin {
    private static final Map<String, String> SUPPORTED_COMMITS = Map.of(
            "0.2.18-beta", "4643445ea36efe4069a8839037ce40f435d88766",
            "0.2.16-beta", "c9f50587bebe5dc7260aba9f915b5456f0907411",
            "0.2.15-beta", "76169a0057f2ac4eec73e59d4f8cc4342068fb2a",
            "0.2.14-alpha", "41dd201d3d676ce697ada40f5a3c13b25845d32b"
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
