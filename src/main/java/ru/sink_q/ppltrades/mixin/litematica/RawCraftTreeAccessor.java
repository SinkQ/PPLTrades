package ru.sink_q.ppltrades.mixin.litematica;

import fi.dy.masa.litematica.materials.MaterialListBase;
import io.github.naari3.rawmats.materials.CraftTree;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;

@Mixin(value = CraftTree.class, remap = false)
public interface RawCraftTreeAccessor {
    @Accessor("source")
    MaterialListBase ppltrades$source();
}
