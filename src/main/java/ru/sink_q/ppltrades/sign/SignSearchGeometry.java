package ru.sink_q.ppltrades.sign;

import net.minecraft.client.gui.navigation.ScreenRectangle;
import net.minecraft.core.BlockPos;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.joml.Matrix4fc;
import org.joml.Matrix3x2f;
import org.joml.Vector4f;
import ru.sink_q.ppltrades.BarrelHudHighlight;
import ru.sink_q.ppltrades.TradeScreenTheme;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.stream.Stream;

final class SignSearchGeometry {
    static final int MAX_MARKERS = 48;
    static final int PANEL_WIDTH = 96;
    static final int PANEL_HEIGHT = 48;
    private static final int PANEL_SIDE_INSET = 5;
    private static final int PANEL_VERTICAL_INSET = 4;
    private static final float NEAR_PLANE = 0.05f;
    private static final double BOARD_MARGIN = 0.028;

    record Point(float x, float y) {
        Point towards(Point to, float fraction) {
            return new Point(x + (to.x - x) * fraction, y + (to.y - y) * fraction);
        }
    }

    record Segment(Point start, Point end) {}

    record PanelRect(Point topLeft, Point bottomLeft, Point bottomRight, Point topRight, int color) {}

    record Board(AABB bounds, boolean alongX, double plane) {
        private Vec3 point(double across, double y) {
            return alongX ? new Vec3(across, y, plane) : new Vec3(plane, y, across);
        }

        List<Vec3> corners() {
            double left = (alongX ? bounds.minX : bounds.minZ) - BOARD_MARGIN;
            double right = (alongX ? bounds.maxX : bounds.maxZ) + BOARD_MARGIN;
            double top = bounds.maxY + BOARD_MARGIN;
            double bottom = bounds.minY - BOARD_MARGIN;
            return List.of(point(left, top), point(right, top), point(right, bottom), point(left, bottom));
        }

        Vec3 surface(double u, double v) {
            double left = alongX ? bounds.minX : bounds.minZ;
            double right = alongX ? bounds.maxX : bounds.maxZ;
            return point(left + (right - left) * u, bounds.maxY - (bounds.maxY - bounds.minY) * v);
        }

        Vec3 anchor() {
            return surface(0.5, 0).add(0, BOARD_MARGIN, 0);
        }
    }

    record Projected(SignSearchSession.Marker marker, List<Segment> corners, Panel panel, Point anchor,
                     BarrelHudHighlight.Fill barrel) {}

    record LabelBox(float left, float top, float right, float bottom) {
        boolean overlaps(LabelBox other) {
            return left < other.right && other.left < right && top < other.bottom && other.top < bottom;
        }
    }

    /** A fixed sign plane. Each side can be read with its own horizontal orientation. */
    record Panel(Frame frame, Board board, boolean reverse, ScreenRectangle bounds) {
        Point point(float x, float y) {
            float u = x / PANEL_WIDTH;
            return frame.screen(board.surface(reverse ? 1 - u : u, y / PANEL_HEIGHT));
        }

        List<PanelRect> surface(int border) {
            List<PanelRect> rectangles = new ArrayList<>();
            TradeScreenTheme.surface(
                    (left, top, right, bottom, color) -> rectangles.add(new PanelRect(point(left, top),
                            point(left, bottom), point(right, bottom), point(right, top), color)),
                    PANEL_SIDE_INSET, PANEL_VERTICAL_INSET, PANEL_WIDTH - 2 * PANEL_SIDE_INSET,
                    PANEL_HEIGHT - 2 * PANEL_VERTICAL_INSET, TradeScreenTheme.PANEL, border);
            return rectangles;
        }

        /** Fit a row onto its projected horizontal span and vertical centerline. */
        Matrix3x2f rowPose(int contentWidth, int contentHeight, float centerY) {
            float scale = Math.min(1, (PANEL_WIDTH - 2f * (PANEL_SIDE_INSET + 4)) / contentWidth);
            float halfWidth = contentWidth * scale / 2;
            float halfHeight = contentHeight * scale / 2;
            float centerX = PANEL_WIDTH / 2f;
            Point left = point(centerX - halfWidth, centerY), right = point(centerX + halfWidth, centerY);
            Point top = point(centerX, centerY - halfHeight), bottom = point(centerX, centerY + halfHeight);
            float xx = (right.x - left.x) / contentWidth, xy = (right.y - left.y) / contentWidth;
            float yx = (bottom.x - top.x) / contentHeight, yy = (bottom.y - top.y) / contentHeight;
            return new Matrix3x2f(xx, xy, yx, yy, left.x - yx * contentHeight / 2, left.y - yy * contentHeight / 2);
        }
    }

    private SignSearchGeometry() {}

    static Board board(AABB bounds, BlockPos sign, BlockPos support) {
        if (sign.getX() != support.getX()) {
            return new Board(bounds, false, sign.getX() > support.getX() ? bounds.maxX : bounds.minX);
        }
        return new Board(bounds, true, sign.getZ() > support.getZ() ? bounds.maxZ : bounds.minZ);
    }

    record Frame(Vec3 camera, Matrix4fc viewProjection, int width, int height) {
        List<Projected> visible(List<SignSearchSession.Marker> snapshot, int limit,
                                Function<SignSearchSession.Marker, Projected> project) {
            return byPriority(snapshot, camera).map(project).filter(projected -> projected != null).limit(limit)
                    .sorted(Comparator.comparing(Projected::marker, nearestFirst(camera))).toList();
        }

        Projected classic(SignSearchSession.Marker marker, boolean highlights, Predicate<Vec3> cornerVisible) {
            Board board = marker.board();
            List<Segment> corners = new ArrayList<>(8);
            if (highlights) {
                List<Point> points = board.corners().stream().map(this::screen).toList();
                for (int i = 0; i < points.size(); i++) {
                    Point from = points.get(i);
                    if (from != null && cornerVisible.test(board.surface(i == 0 || i == 3 ? 0.06 : 0.94,
                            i < 2 ? 0.06 : 0.94))) {
                        addCorner(corners, from, points.get((i + 1) % points.size()));
                        addCorner(corners, from, points.get((i + points.size() - 1) % points.size()));
                    }
                }
            }
            Point anchor = marker.style() == SignSearchSession.Style.EMPTY ? null : screen(board.anchor());
            if (anchor != null && (anchor.x < 0 || anchor.x > width || anchor.y < 0 || anchor.y > height)) {
                anchor = null;
            }
            return corners.isEmpty() && anchor == null ? null
                    : new Projected(marker, List.copyOf(corners), null, anchor, null);
        }

        Panel panel(Board board) {
            double u = (double) PANEL_SIDE_INSET / PANEL_WIDTH, v = (double) PANEL_VERTICAL_INSET / PANEL_HEIGHT;
            Point a = screen(board.surface(u, v)), b = screen(board.surface(u, 1 - v));
            Point c = screen(board.surface(1 - u, 1 - v)), d = screen(board.surface(1 - u, v));
            if (a == null || b == null || c == null || d == null) {
                return null;
            }
            float winding = (b.x - a.x) * (d.y - a.y) - (b.y - a.y) * (d.x - a.x);
            if (Math.abs(winding) < 0.75f) {
                return null;
            }
            int left = (int) Math.floor(Math.min(Math.min(a.x, b.x), Math.min(c.x, d.x)));
            int top = (int) Math.floor(Math.min(Math.min(a.y, b.y), Math.min(c.y, d.y)));
            int right = (int) Math.ceil(Math.max(Math.max(a.x, b.x), Math.max(c.x, d.x)));
            int bottom = (int) Math.ceil(Math.max(Math.max(a.y, b.y), Math.max(c.y, d.y)));
            var bounds = new ScreenRectangle(left, top, right - left, bottom - top)
                    .intersection(new ScreenRectangle(0, 0, width, height));
            return bounds == null ? null : new Panel(this, board, winding > 0, bounds);
        }

        private void addCorner(List<Segment> corners, Point from, Point to) {
            if (to == null) {
                return;
            }
            float length = (float) Math.hypot(to.x - from.x, to.y - from.y);
            if (length < 0.45f) {
                return;
            }
            Point end = from.towards(to, Math.min(0.32f, 7.5f / length));
            if (Math.max(from.x, end.x) >= 0 && Math.min(from.x, end.x) <= width
                    && Math.max(from.y, end.y) >= 0 && Math.min(from.y, end.y) <= height) {
                corners.add(new Segment(from, end));
            }
        }

        Point screen(Vec3 point) {
            Vec3 offset = point.subtract(camera);
            Vector4f clip = viewProjection.transform(new Vector4f((float) offset.x, (float) offset.y, (float) offset.z, 1));
            if (clip.w < NEAR_PLANE || !clip.isFinite()) {
                return null;
            }
            return new Point((1 + clip.x / clip.w) * width * 0.5f, (1 - clip.y / clip.w) * height * 0.5f);
        }
    }

    static Stream<SignSearchSession.Marker> byPriority(List<SignSearchSession.Marker> snapshot, Vec3 camera) {
        return snapshot.stream()
                .filter(marker -> camera.distanceToSqr(marker.board().bounds().getCenter())
                        <= SignSearchSession.RANGE * SignSearchSession.RANGE)
                .sorted(Comparator.comparingInt((SignSearchSession.Marker marker) -> switch (marker.style()) {
                    case CHEAPEST -> 0;
                    case STANDARD -> 1;
                    case INSUFFICIENT -> 2;
                    case EMPTY -> 3;
                }).thenComparing(nearestFirst(camera)));
    }

    private static Comparator<SignSearchSession.Marker> nearestFirst(Vec3 camera) {
        return Comparator
                .comparingDouble((SignSearchSession.Marker marker) -> camera.distanceToSqr(marker.board().bounds().getCenter()))
                .thenComparing(SignSearchSession.Marker::pos, SignSearchSession.POSITION_ORDER);
    }

    static float labelScale(double distance) {
        return 0.50f + 0.50f * (float) (8.0 / (8.0 + Math.max(0, distance - 4.0)));
    }

    static LabelBox placeLabel(Point anchor, int width, int height, int labelWidth, int labelHeight,
                               float scale, List<LabelBox> occupied) {
        if (anchor == null) {
            return null;
        }
        float halfWidth = labelWidth * scale / 2;
        float bottom = anchor.y - 2;
        LabelBox box = new LabelBox(anchor.x - halfWidth, bottom - labelHeight * scale, anchor.x + halfWidth, bottom);
        return box.left < 0 || box.top < 0 || box.right > width || box.bottom > height
                || occupied.stream().anyMatch(box::overlaps) ? null : box;
    }
}
