package ru.sink_q.ppltrades.sign;

import net.fabricmc.fabric.api.tag.convention.v2.ConventionalBlockTags;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.core.BlockPos;
import net.minecraft.util.Mth;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.StainedGlassBlock;
import net.minecraft.world.level.block.StainedGlassPaneBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.List;

/** Clips beam faces against the camera-facing shadows of loaded glass shapes. */
final class BeamGlassOcclusion {
    private static final double EPSILON = 1.0e-8;
    static final int MAX_GLASS_BOXES = 256;
    static final int MAX_FACE_POLYGONS = 32;
    private static final int MAX_FACE_POLYGON_CLIPS = 1024;

    record Point(double u, double height) {}

    private record Plane(Vec3 normal, double offset) {
        Line onFace(Vec3 bottom, Vec3 width) {
            return new Line(normal.dot(width), normal.y, normal.dot(bottom) - offset);
        }
    }

    private record Line(double u, double height, double offset) {
        double value(Point point) {
            return u * point.u + height * point.height + offset;
        }
    }

    private final Vec3 eye;
    private final List<List<Plane>> shadows = new ArrayList<>();

    BeamGlassOcclusion(Vec3 eye) {
        this.eye = eye;
    }

    static BeamGlassOcclusion capture(ClientLevel level, Frustum frustum, Vec3 eye, Vec3 origin,
                                      double radius, double height, int viewDistance) {
        var clip = new BeamGlassOcclusion(eye);
        int minX = Mth.floor(Math.max(eye.x - viewDistance, Math.min(eye.x, origin.x - radius)));
        int maxX = Mth.floor(Math.min(eye.x + viewDistance, Math.max(eye.x, origin.x + radius)));
        int minZ = Mth.floor(Math.max(eye.z - viewDistance, Math.min(eye.z, origin.z - radius)));
        int maxZ = Mth.floor(Math.min(eye.z + viewDistance, Math.max(eye.z, origin.z + radius)));
        int minY = Math.max(level.getMinY(), Mth.floor(Math.min(eye.y, origin.y)));
        int maxY = Math.min(level.getMaxY(), Mth.floor(Math.max(eye.y, origin.y + height)));
        if (minY > maxY) {
            return clip;
        }
        var pos = new BlockPos.MutableBlockPos();
        for (int chunkX = minX >> 4; chunkX <= maxX >> 4; chunkX++) {
            for (int chunkZ = minZ >> 4; chunkZ <= maxZ >> 4; chunkZ++) {
                var chunk = level.getChunkSource().getChunk(chunkX, chunkZ, ChunkStatus.FULL, false);
                if (chunk == null) {
                    continue;
                }
                int x0 = Math.max(minX, chunkX << 4), x1 = Math.min(maxX, (chunkX << 4) + 15);
                int z0 = Math.max(minZ, chunkZ << 4), z1 = Math.min(maxZ, (chunkZ << 4) + 15);
                for (int sectionY = minY >> 4; sectionY <= maxY >> 4; sectionY++) {
                    int y0 = Math.max(minY, sectionY << 4), y1 = Math.min(maxY, (sectionY << 4) + 15);
                    var section = chunk.getSection(chunk.getSectionIndexFromSectionY(sectionY));
                    if (section.hasOnlyAir() || !frustum.isVisible(new AABB(x0, y0, z0, x1 + 1, y1 + 1, z1 + 1))
                            || !section.maybeHas(BeamGlassOcclusion::isGlass)) {
                        continue;
                    }
                    for (int x = x0; x <= x1; x++) {
                        for (int z = z0; z <= z1; z++) {
                            if (nearBeamSightline(eye, origin, radius, x, z)) {
                                clip.scanColumn(level, frustum, section, pos, x, z, y0, y1);
                                if (clip.shadows.size() == MAX_GLASS_BOXES) {
                                    return clip;
                                }
                            }
                        }
                    }
                }
            }
        }
        return clip;
    }

    private void scanColumn(ClientLevel level, Frustum frustum, LevelChunkSection section, BlockPos.MutableBlockPos pos,
                            int x, int z, int minY, int maxY) {
        int y = minY;
        while (y <= maxY && shadows.size() < MAX_GLASS_BOXES) {
            var state = section.getBlockState(x & 15, y & 15, z & 15);
            if (isFullGlass(state)) {
                int bottom = y++;
                while (y <= maxY && isFullGlass(section.getBlockState(x & 15, y & 15, z & 15))) {
                    y++;
                }
                addIfVisible(frustum, new AABB(x, bottom, z, x + 1, y, z + 1));
                continue;
            }
            if (isGlassPane(state) || isTaggedGlass(state)) {
                for (AABB part : state.getShape(level, pos.set(x, y, z)).toAabbs()) {
                    addIfVisible(frustum, part.move(x, y, z));
                    if (shadows.size() == MAX_GLASS_BOXES) {
                        return;
                    }
                }
            }
            y++;
        }
    }

    private static boolean nearBeamSightline(Vec3 eye, Vec3 origin, double radius, int x, int z) {
        double dx = origin.x - eye.x, dz = origin.z - eye.z;
        double xFromEye = x + 0.5 - eye.x, zFromEye = z + 0.5 - eye.z;
        double lengthSquared = dx * dx + dz * dz;
        double along = lengthSquared == 0 ? 0 : Math.clamp((dx * xFromEye + dz * zFromEye) / lengthSquared, 0, 1);
        double offX = xFromEye - along * dx, offZ = zFromEye - along * dz;
        // Include blocks whose corners can cross the corridor even when their centers are outside it.
        double paddedRadius = radius + 0.75;
        return offX * offX + offZ * offZ <= paddedRadius * paddedRadius;
    }

    private static boolean isGlass(BlockState state) {
        return isFullGlass(state) || isGlassPane(state) || isTaggedGlass(state);
    }

    private static boolean isTaggedGlass(BlockState state) {
        return state.is(ConventionalBlockTags.GLASS_BLOCKS) || state.is(ConventionalBlockTags.GLASS_PANES);
    }

    private static boolean isFullGlass(BlockState state) {
        return state.is(Blocks.GLASS) || state.is(Blocks.TINTED_GLASS) || state.getBlock() instanceof StainedGlassBlock;
    }

    private static boolean isGlassPane(BlockState state) {
        return state.is(Blocks.GLASS_PANE) || state.getBlock() instanceof StainedGlassPaneBlock;
    }

    private void addIfVisible(Frustum frustum, AABB box) {
        if (frustum.isVisible(box)) {
            add(box);
        }
    }

    boolean add(AABB worldBox) {
        if (shadows.size() == MAX_GLASS_BOXES) {
            return false;
        }
        AABB box = worldBox.move(-eye.x, -eye.y, -eye.z);
        List<Plane> shadow = new ArrayList<>();
        // Outside-facing box planes bound where a ray first enters the glass.
        addNearPlane(shadow, new Vec3(1, 0, 0), box.minX, box.maxX);
        addNearPlane(shadow, new Vec3(0, 1, 0), box.minY, box.maxY);
        addNearPlane(shadow, new Vec3(0, 0, 1), box.minZ, box.maxZ);
        // Each silhouette edge and the eye define one side of the shadow volume.
        for (int corner = 0; corner < 8; corner++) {
            Vec3 a = corner(box, corner);
            for (int axis = 1; axis <= 4; axis <<= 1) {
                if ((corner & axis) != 0) {
                    continue;
                }
                Vec3 normal = a.cross(corner(box, corner | axis)).normalize();
                if (normal.lengthSqr() > EPSILON) {
                    if (minimumDot(box, normal) >= -EPSILON) {
                        shadow.add(new Plane(normal, 0));
                    } else if (minimumDot(box, normal.scale(-1)) >= -EPSILON) {
                        shadow.add(new Plane(normal.scale(-1), 0));
                    }
                }
            }
        }
        shadows.add(shadow);
        return true;
    }

    private static void addNearPlane(List<Plane> shadow, Vec3 direction, double min, double max) {
        if (min >= 0) {
            shadow.add(new Plane(direction, min));
        } else if (max <= 0) {
            shadow.add(new Plane(direction.scale(-1), -max));
        }
    }

    private static Vec3 corner(AABB box, int corner) {
        return new Vec3((corner & 1) == 0 ? box.minX : box.maxX, (corner & 2) == 0 ? box.minY : box.maxY,
                (corner & 4) == 0 ? box.minZ : box.maxZ);
    }

    private static double minimumDot(AABB box, Vec3 normal) {
        return normal.x * (normal.x >= 0 ? box.minX : box.maxX)
                + normal.y * (normal.y >= 0 ? box.minY : box.maxY)
                + normal.z * (normal.z >= 0 ? box.minZ : box.maxZ);
    }

    List<List<Point>> visibleSide(Vec3 bottomLeft, Vec3 bottomRight, double height) {
        List<List<Point>> visible = List.of(List.of(new Point(0, 0), new Point(0, height),
                new Point(1, height), new Point(1, 0)));
        Vec3 bottom = bottomLeft.subtract(eye);
        Vec3 width = bottomRight.subtract(bottomLeft);
        int remainingClips = MAX_FACE_POLYGON_CLIPS;
        for (var shadow : shadows) {
            if (visible.isEmpty()) {
                break;
            }
            var lines = faceShadow(shadow, bottom, width, height);
            if (lines == null) {
                continue;
            }
            if (visible.size() > remainingClips) {
                return visible;
            }
            remainingClips -= visible.size();
            List<List<Point>> remaining = new ArrayList<>();
            for (var polygon : visible) {
                subtract(polygon, lines, remaining);
                // Keep the last complete mask if adding this shadow would over-fragment the mesh.
                if (remaining.size() > MAX_FACE_POLYGONS) {
                    return visible;
                }
            }
            visible = remaining;
        }
        return visible;
    }

    private static List<Line> faceShadow(List<Plane> shadow, Vec3 bottom, Vec3 width, double height) {
        List<Line> lines = new ArrayList<>();
        for (Plane plane : shadow) {
            Line line = plane.onFace(bottom, width);
            double rise = line.height * height;
            double min = line.offset + Math.min(0, line.u) + Math.min(0, rise);
            if (min < -EPSILON) {
                double max = line.offset + Math.max(0, line.u) + Math.max(0, rise);
                if (max <= EPSILON) {
                    return null;
                }
                lines.add(line);
            }
        }
        return lines;
    }

    private static void subtract(List<Point> polygon, List<Line> shadow, List<List<Point>> output) {
        // A missed shadow leaves the polygon intact and creates no extra edges.
        List<Point> intersection = polygon;
        for (Line line : shadow) {
            intersection = clip(intersection, line, 1);
            if (intersection.size() < 3) {
                output.add(polygon);
                return;
            }
        }
        if (intersection == polygon) {
            return;
        }
        List<Point> inside = polygon;
        for (Line line : shadow) {
            if (inside.stream().anyMatch(point -> line.value(point) < -EPSILON)) {
                List<Point> outside = clip(inside, line, -1);
                if (outside.size() >= 3) {
                    output.add(outside);
                }
            }
            inside = clip(inside, line, 1);
        }
    }

    private static List<Point> clip(List<Point> polygon, Line line, int side) {
        boolean strictlyInside = false, strictlyOutside = false;
        for (Point point : polygon) {
            double value = side * line.value(point);
            strictlyInside |= value > EPSILON;
            strictlyOutside |= value < -EPSILON;
        }
        if (!strictlyOutside) {
            return polygon;
        }
        if (!strictlyInside) {
            return List.of();
        }
        List<Point> result = new ArrayList<>();
        Point previous = polygon.getLast();
        double last = side * line.value(previous);
        for (Point point : polygon) {
            double next = side * line.value(point);
            if (last < -EPSILON && next > EPSILON || last > EPSILON && next < -EPSILON) {
                double t = last / (last - next);
                result.add(new Point(Mth.lerp(t, previous.u, point.u), Mth.lerp(t, previous.height, point.height)));
            }
            if (next >= -EPSILON) {
                result.add(point);
            }
            previous = point;
            last = next;
        }
        return result;
    }
}
