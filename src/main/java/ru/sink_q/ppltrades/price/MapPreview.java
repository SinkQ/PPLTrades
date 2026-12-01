package ru.sink_q.ppltrades.price;

import net.minecraft.world.level.material.MapColor;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Base64;

/** Encodes already-known, locked map colors as a small optional report preview. */
final class MapPreview {
    static final int SIZE = 128;
    static final int MAX_BASE64_CHARS = 32_768;
    private static final int PIXELS = SIZE * SIZE;

    private MapPreview() {
    }

    static String encodeLockedColors(byte[] colors, boolean locked) {
        if (!locked || colors == null || colors.length != PIXELS) {
            return null;
        }
        boolean nonblank = false;
        for (byte color : colors) {
            if (color != 0) {
                nonblank = true;
                break;
            }
        }
        if (!nonblank) {
            return null;
        }

        BufferedImage image = new BufferedImage(SIZE, SIZE, BufferedImage.TYPE_INT_ARGB);
        for (int i = 0; i < PIXELS; i++) {
            image.setRGB(i % SIZE, i / SIZE, MapColor.getColorFromPackedId(colors[i] & 0xff));
        }
        try (ByteArrayOutputStream png = new ByteArrayOutputStream()) {
            if (!ImageIO.write(image, "png", png)) {
                return null;
            }
            String encoded = Base64.getEncoder().encodeToString(png.toByteArray());
            return encoded.length() <= MAX_BASE64_CHARS ? encoded : null;
        } catch (IOException e) {
            return null;
        }
    }
}
