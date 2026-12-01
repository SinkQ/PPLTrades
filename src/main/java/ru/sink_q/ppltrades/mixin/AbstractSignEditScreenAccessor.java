package ru.sink_q.ppltrades.mixin;

import net.minecraft.client.gui.font.TextFieldHelper;
import net.minecraft.client.gui.screens.inventory.AbstractSignEditScreen;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.properties.WoodType;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

/** Доступ к тексту редактируемой таблички для подсказок по цене. */
@Mixin(AbstractSignEditScreen.class)
public interface AbstractSignEditScreenAccessor {
    @Accessor("sign")
    SignBlockEntity ppltrades$getSign();

    @Accessor("messages")
    String[] ppltrades$getMessages();

    @Accessor("line")
    int ppltrades$getLine();

    @Accessor("line")
    void ppltrades$setLine(int line);

    @Accessor("slot")
    SignTextSlot ppltrades$getSlot();

    @Accessor("woodType")
    WoodType ppltrades$getWoodType();

    @Accessor("signField")
    TextFieldHelper ppltrades$getSignField();

    /** Записывает строку {@code line} так же, как ввод с клавиатуры. */
    @Invoker("setMessage")
    void ppltrades$setMessage(String message);
}
