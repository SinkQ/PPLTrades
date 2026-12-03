package ru.sink_q.ppltrades;

import net.minecraft.client.gui.Font;
import net.minecraft.network.chat.Component;

/** Обрезка текста по ширине с «…» для всех экранов мода. */
public final class TextFit {
    private static final String ELLIPSIS = "…";

    private TextFit() {
    }

    /** Строка не шире {@code width}; длинная обрезается с «…», совсем узкое место — пустая строка. */
    public static String plain(Font font, String text, int width) {
        if (font.width(text) <= width) {
            return text;
        }
        int space = width - font.width(ELLIPSIS);
        return space < 0 ? "" : font.plainSubstrByWidth(text, space) + ELLIPSIS;
    }

    public static String plain(Font font, Component text, int width) {
        return plain(font, text.getString(), width);
    }

    /** То же для компонента: стиль всей строки сохраняется, цвета отдельных частей при обрезке теряются. */
    public static Component styled(Font font, Component text, int width) {
        if (font.width(text) <= width) {
            return text;
        }
        return Component.literal(plain(font, text.getString(), width)).withStyle(text.getStyle());
    }
}
