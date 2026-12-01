package ru.sink_q.ppltrades;

import com.mojang.blaze3d.platform.NativeImage;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.DynamicTexture;
import net.minecraft.resources.Identifier;

import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Текстуры превью карт для «Галереи». Картинки декодируются лениво, только для видимых плиток, и не больше
 * нескольких за кадр; давно не показанные выгружаются. {@link #close()} освобождает всё (экран закрыт или
 * галерея перезагружается). Только из игрового потока.
 */
final class GalleryTextures implements AutoCloseable {
    private static final int CAPACITY = 96;
    private static final int DECODES_PER_FRAME = 4;
    private static int serial;

    private final Map<String, Identifier> loaded = new LinkedHashMap<>(16, 0.75f, true);
    private final Set<String> broken = new HashSet<>();
    private int budget = DECODES_PER_FRAME;
    private int usedThisFrame;

    /** В начале кадра: обновляет лимит декодирования. */
    void frame() {
        budget = DECODES_PER_FRAME;
        usedThisFrame = 0;
    }

    /** Текстура картинки или null, если она ещё не готова (появится в следующих кадрах) или битая. */
    Identifier get(String image) {
        usedThisFrame++;
        Identifier id = loaded.get(image);
        if (id != null || budget <= 0 || broken.contains(image)) {
            return id;
        }
        budget--;
        byte[] png = ItemPickerGallery.png(image);
        if (png == null) {
            broken.add(image);
            return null;
        }
        NativeImage pixels = null;
        try {
            pixels = NativeImage.read(png);
            if (pixels.getWidth() > ItemPickerGallery.MAP_SIZE || pixels.getHeight() > ItemPickerGallery.MAP_SIZE) {
                pixels.close();
                broken.add(image);
                return null;
            }
            Identifier next = Identifier.fromNamespaceAndPath(Ppltrades.MOD_ID, "gallery/art_" + serial++);
            DynamicTexture texture = new DynamicTexture(() -> "PPLTrades gallery " + next, pixels);
            pixels = null; // теперь изображением владеет текстура
            Minecraft.getInstance().getTextureManager().register(next, texture);
            loaded.put(image, next);
            evict();
            return next;
        } catch (Exception failure) {
            if (pixels != null) {
                pixels.close();
            }
            broken.add(image);
            Ppltrades.LOGGER.debug("Не удалось прочитать превью карты: {}", failure.toString());
            return null;
        }
    }

    /** Выгружает самые старые текстуры, не трогая показанные в этом кадре. */
    private void evict() {
        int limit = Math.max(CAPACITY, usedThisFrame);
        Iterator<Identifier> oldest = loaded.values().iterator();
        while (loaded.size() > limit && oldest.hasNext()) {
            Identifier id = oldest.next();
            oldest.remove();
            Minecraft.getInstance().getTextureManager().release(id);
        }
    }

    @Override
    public void close() {
        var manager = Minecraft.getInstance().getTextureManager();
        for (Identifier id : loaded.values()) {
            manager.release(id);
        }
        loaded.clear();
        broken.clear();
    }
}
