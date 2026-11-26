package ru.sink_q.ppltrades.compat.litematica;

import net.fabricmc.loader.api.FabricLoader;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;

import java.util.List;
import java.util.Set;

/** Keep external types and mixins out of the game when the optional mods are absent. */
public final class LitematicaMixinPlugin implements IMixinConfigPlugin {
    public static boolean supported() {
        return FabricLoader.getInstance().isModLoaded("malilib")
                && FabricLoader.getInstance().getModContainer("litematica")
                .map(mod -> mod.getMetadata().getVersion().getFriendlyString().startsWith("0.29."))
                .orElse(false);
    }

    public static boolean rawMaterialsSupported() {
        return supported() && FabricLoader.getInstance().getModContainer("rawmats")
                .map(mod -> mod.getMetadata().getVersion().getFriendlyString().startsWith("0.5."))
                .orElse(false);
    }

    @Override public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return targetClassName.startsWith("io.github.naari3.rawmats.") ? rawMaterialsSupported() : supported();
    }
    @Override public void onLoad(String mixinPackage) {}
    @Override public String getRefMapperConfig() { return null; }
    @Override public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {}
    @Override public List<String> getMixins() { return null; }
    @Override public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
    @Override public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {}
}
