package ru.sink_q.ppltrades.sign;

import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.network.chat.Component;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.WallSignBlock;
import net.minecraft.world.level.block.entity.SignBlockEntity;
import net.minecraft.world.level.block.entity.SignText;
import net.minecraft.world.level.block.entity.SignTextSlot;
import net.minecraft.world.level.block.state.BlockState;
import ru.sink_q.ppltrades.price.ListingJson;

import java.util.ArrayList;
import java.util.List;

/**
 * Настенные таблички на бочке и их текст. Одни правила для сборщика цен, панели сделки и подсветки:
 * табличка висит на боковой грани бочки лицом наружу; строка обрезается до {@link ListingJson#MAX_SIGN_LINE};
 * читается лицевая сторона, а если она пустая — оборотная.
 */
public final class BarrelSigns {
    private BarrelSigns() {
    }

    /** Табличка на бочке: где стоит, её блок и сущность. */
    public record Attached(BlockPos pos, BlockState state, SignBlockEntity sign) {
    }

    /** Бочка, на которой висит настенная табличка в {@code signPos}, или null. */
    public static BlockPos barrelBehind(Level level, BlockPos signPos, BlockState signState) {
        if (level == null || !(signState.getBlock() instanceof WallSignBlock)) {
            return null;
        }
        BlockPos behind = signPos.relative(signState.getValue(WallSignBlock.FACING).getOpposite());
        return level.getBlockState(behind).getBlock() instanceof BarrelBlock ? behind : null;
    }

    /** Таблички, прикреплённые к боковым граням бочки (незагруженные чанки пропускаются). */
    public static List<Attached> attached(Level level, BlockPos barrel) {
        List<Attached> out = new ArrayList<>(4);
        for (Direction dir : Direction.Plane.HORIZONTAL) {
            BlockPos pos = barrel.relative(dir);
            if (!level.hasChunkAt(pos)) {
                continue;
            }
            BlockState state = level.getBlockState(pos);
            if (!(state.getBlock() instanceof WallSignBlock) || state.getValue(WallSignBlock.FACING) != dir) {
                continue;
            }
            if (level.getBlockEntity(pos) instanceof SignBlockEntity sign) {
                out.add(new Attached(pos, state, sign));
            }
        }
        return out;
    }

    /** Строки одной стороны таблички как есть (4 штуки), каждая не длиннее {@link ListingJson#MAX_SIGN_LINE}. */
    public static List<String> lines(SignText text) {
        List<String> lines = new ArrayList<>(ListingJson.SIGN_LINES);
        for (Component message : text.getMessages(false)) {
            String line = message.getString();
            lines.add(line.length() > ListingJson.MAX_SIGN_LINE ? line.substring(0, ListingJson.MAX_SIGN_LINE) : line);
        }
        return List.copyOf(lines);
    }

    /** Строки лицевой стороны, а если она пустая — оборотной; null, если пусты обе. */
    public static List<String> visibleLines(SignBlockEntity sign) {
        for (SignTextSlot slot : new SignTextSlot[]{SignTextSlot.FRONT, SignTextSlot.BACK}) {
            List<String> lines = lines(sign.getText(slot));
            if (!lines.stream().allMatch(String::isBlank)) {
                return lines;
            }
        }
        return null;
    }

    /** Непустые таблички на бочке. */
    public static List<List<String>> read(Level level, BlockPos barrel) {
        List<List<String>> out = new ArrayList<>(4);
        for (Attached a : attached(level, barrel)) {
            List<String> lines = visibleLines(a.sign());
            if (lines != null) {
                out.add(lines);
            }
        }
        return out;
    }
}
