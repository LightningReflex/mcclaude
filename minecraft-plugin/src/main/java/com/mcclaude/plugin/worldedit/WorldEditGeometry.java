package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.BitSet;
import java.util.HashSet;
import java.util.List;
import java.util.function.Predicate;

import static com.mcclaude.plugin.worldedit.WorldEditPlan.*;

/** Integer block-center rasterization. Bounds and raster cost are checked before scanning. */
final class WorldEditGeometry {
    static final int MAX_VERTICES = 16;
    static final int MAX_RASTER_WORK = 131_072;
    static final List<String> TYPES = List.of("cuboid", "walls", "floor", "sphere", "ellipsoid",
            "cylinder", "cone", "pyramid", "polyline", "spline", "polygon");

    record Geometry(Bounds bounds, BitSet selected, int work) {}
    private record Solid(Bounds bounds, Predicate<Point> contains, int cost) {}

    private WorldEditGeometry() {}

    static Geometry raster(JsonObject shape, String fill, long remainingVisits, long remainingWork) {
        String type = string(shape, "type");
        boolean shell = switch (fill) {
            case "solid" -> false;
            case "shell" -> true;
            default -> throw invalid("Shape fill must be solid or shell.");
        };
        if (shell && List.of("walls", "floor", "polyline", "spline").contains(type)) {
            throw invalid("These shapes are already thin and require solid fill.");
        }
        if (type.equals("polyline") || type.equals("spline")) return curve(shape, type, remainingVisits, remainingWork);
        Solid solid = switch (type) {
            case "cuboid", "walls", "floor" -> rectilinear(shape, type);
            case "sphere", "ellipsoid" -> round(shape, type);
            case "cylinder", "cone", "pyramid" -> vertical(shape, type);
            case "polygon" -> polygon(shape);
            default -> throw invalid("Unsupported shape.");
        };
        long work = solid.bounds.volume() * solid.cost * (shell ? 7L : 1L);
        if (type.equals("polygon")) work += square(solid.cost);
        checkBudget(solid.bounds, work, remainingVisits, remainingWork);
        var selected = new BitSet();
        for (int i = 0; i < solid.bounds.volume(); i++) {
            Point p = solid.bounds.at(i);
            if (solid.contains.test(p) && (!shell || boundary(solid, p))) selected.set(i);
        }
        if (selected.isEmpty()) throw invalid("Geometry contains no blocks.");
        return new Geometry(solid.bounds, selected, (int) work);
    }

    private static boolean boundary(Solid solid, Point p) {
        for (var direction : DIRECTIONS) {
            Point neighbor = p.offset(direction.x(), direction.y(), direction.z());
            if (!solid.bounds.contains(neighbor) || !solid.contains.test(neighbor)) return true;
        }
        return false;
    }

    private static Solid rectilinear(JsonObject shape, String type) {
        fields(shape, "type", "bounds");
        var b = bounds(shape.get("bounds"));
        return switch (type) {
            case "floor" -> new Solid(new Bounds(b.min(), new Point(b.max().x(), b.min().y(), b.max().z())), p -> true, 1);
            case "walls" -> new Solid(b, p -> p.x() == b.min().x() || p.x() == b.max().x()
                    || p.z() == b.min().z() || p.z() == b.max().z(), 1);
            default -> new Solid(b, p -> true, 1);
        };
    }

    private static Solid round(JsonObject shape, String type) {
        boolean sphere = type.equals("sphere");
        fields(shape, "type", "center", sphere ? "radius" : "radii");
        Point center = point(shape.get("center"), COORDINATE_LIMIT);
        int radius = sphere ? integer(shape.get("radius"), 1, 31) : 0;
        Point axes = sphere ? new Point(radius, radius, radius) : point(shape.get("radii"), 31);
        if (axes.x() <= 0 || axes.y() <= 0 || axes.z() <= 0) throw invalid("Ellipsoid radii must be 1–31.");
        long a = square(axes.x()), b = square(axes.y()), c = square(axes.z());
        var box = new Bounds(center.offset(-axes.x(), -axes.y(), -axes.z()), center.offset(axes.x(), axes.y(), axes.z()));
        return new Solid(box, p -> square(p.x() - center.x()) * b * c + square(p.y() - center.y()) * a * c
                + square(p.z() - center.z()) * a * b <= a * b * c, 1);
    }

    private static Solid vertical(JsonObject shape, String type) {
        fields(shape, "type", "base", "radius", "height");
        Point base = point(shape.get("base"), COORDINATE_LIMIT);
        int r = integer(shape.get("radius"), 1, 31);
        boolean cylinder = type.equals("cylinder");
        int layers = integer(shape.get("height"), cylinder ? 1 : 2, MAX_AXIS);
        var box = new Bounds(base.offset(-r, 0, -r), base.offset(r, layers - 1, r));
        return new Solid(box, p -> {
            int x = p.x() - base.x(), z = p.z() - base.z();
            if (cylinder) return square(x) + square(z) <= square(r);
            int run = layers - 1, rise = p.y() - base.y();
            if (type.equals("pyramid")) return Math.max(Math.abs(x), Math.abs(z)) * run <= r * (run - rise);
            return (square(x) + square(z)) * square(run) <= square(r * (run - rise));
        }, 1);
    }

    private static Geometry curve(JsonObject shape, String type, long visits, long remaining) {
        fields(shape, "type", "points");
        var points = points(shape, "points", MAX_VERTICES);
        boolean spline = type.equals("spline");
        if (points.size() < 2 || spline && points.size() != 3) throw invalid("Polyline needs 2–16 points and spline needs three.");
        var box = enclosing(points);
        int work = 0;
        for (int i = 1; i < points.size(); i++) {
            int distance = span(points.get(i - 1), points.get(i));
            if (distance == 0) throw invalid("Curve contains a zero-length segment.");
            work += distance + 1;
        }
        if (spline) {
            var a = points.get(0);
            var b = points.get(1);
            var c = points.get(2);
            int x = b.x() - a.x(), y = b.y() - a.y(), z = b.z() - a.z();
            int u = c.x() - a.x(), v = c.y() - a.y(), w = c.z() - a.z();
            if (y * w == z * v && z * u == x * w && x * v == y * u) {
                throw invalid("Spline control points must define a curve.");
            }
        }
        checkBudget(box, 2L * work + 1, visits, remaining);
        var cells = new BitSet();
        if (spline) {
            int n = 2 * work;
            for (int i = 0; i <= n; i++) {
                var a = points.get(0);
                var b = points.get(1);
                var c = points.get(2);
                long u = square(n - i), v = 2L * i * (n - i), w = square(i);
                cells.set(box.index(new Point(rounded(u * a.x() + v * b.x() + w * c.x(), square(n)),
                        rounded(u * a.y() + v * b.y() + w * c.y(), square(n)),
                        rounded(u * a.z() + v * b.z() + w * c.z(), square(n)))));
            }
        } else {
            for (int segment = 1; segment < points.size(); segment++) {
                var a = points.get(segment - 1);
                var b = points.get(segment);
                int n = span(a, b);
                for (int i = 0; i <= n; i++) {
                    cells.set(box.index(new Point(rounded((long) (n-i) * a.x() + (long) i * b.x(), n),
                            rounded((long) (n-i) * a.y() + (long) i * b.y(), n),
                            rounded((long) (n-i) * a.z() + (long) i * b.z(), n))));
                }
            }
        }
        return new Geometry(box, cells, spline ? 2 * work + 1 : work);
    }

    private static Solid polygon(JsonObject shape) {
        fields(shape, "type", "vertices", "height");
        var vertices = points(shape, "vertices", MAX_VERTICES);
        int n = vertices.size();
        if (n < 3 || new HashSet<>(vertices).size() != n) throw invalid("Polygon needs 3–16 distinct vertices.");
        Bounds flat = enclosing(vertices);
        if (flat.min().y() != flat.max().y()) throw invalid("Polygon vertices must share a Y level.");
        for (int i = 0; i < n; i++) {
            var a = vertices.get(i);
            var b = vertices.get((i + 1) % n);
            if (cross(a, b, vertices.get((i + 2) % n)) == 0) throw invalid("Polygon has a collinear corner.");
            for (int j = i + 2; j < n; j++) {
                if (i == 0 && j == n - 1) continue;
                var c = vertices.get(j);
                var d = vertices.get((j + 1) % n);
                if (intersects(a, b, c, d)) throw invalid("Polygon edges intersect.");
            }
        }
        int height = integer(shape.get("height"), 1, MAX_AXIS);
        return new Solid(new Bounds(flat.min(), flat.max().offset(0, height - 1, 0)), p -> inside(vertices, p), n);
    }

    private static boolean intersects(Point a, Point b, Point c, Point d) {
        long abC = cross(a, b, c), abD = cross(a, b, d), cdA = cross(c, d, a), cdB = cross(c, d, b);
        if (abC == 0 && between(a, b, c) || abD == 0 && between(a, b, d)
                || cdA == 0 && between(c, d, a) || cdB == 0 && between(c, d, b)) return true;
        return abC * abD < 0 && cdA * cdB < 0;
    }

    private static boolean inside(List<Point> vertices, Point p) {
        boolean selected = false;
        var a = vertices.getLast();
        for (var b : vertices) {
            long cross = cross(a, b, p);
            if (cross == 0 && between(a, b, p)) return true;
            if ((a.z() > p.z()) != (b.z() > p.z()) && (cross > 0) == (b.z() > a.z())) selected = !selected;
            a = b;
        }
        return selected;
    }

    private static long cross(Point a, Point b, Point p) {
        return (long) (b.x() - a.x()) * (p.z() - a.z()) - (long) (b.z() - a.z()) * (p.x() - a.x());
    }

    private static boolean between(Point a, Point b, Point p) {
        return p.x() >= Math.min(a.x(), b.x()) && p.x() <= Math.max(a.x(), b.x())
                && p.z() >= Math.min(a.z(), b.z()) && p.z() <= Math.max(a.z(), b.z());
    }

    private static List<Point> points(JsonObject shape, String property, int limit) {
        var result = new ArrayList<Point>();
        for (var entry : array(shape.get(property), limit)) result.add(point(entry, COORDINATE_LIMIT));
        return result;
    }

    private static Bounds enclosing(List<Point> points) {
        var box = new Bounds(points.getFirst(), points.getFirst());
        for (var point : points) box = box.merge(new Bounds(point, point));
        validateBounds(box, MAX_AXIS);
        return box;
    }

    private static void checkBudget(Bounds box, long work, long visits, long remaining) {
        validateBounds(box, MAX_AXIS);
        if (box.volume() > visits || work > MAX_RASTER_WORK || work > remaining) {
            throw invalid("Geometry exceeds the candidate or raster work budget.");
        }
    }

    private static long square(int n) { return (long) n * n; }
    private static int rounded(long value, long divisor) { return Math.toIntExact(Math.floorDiv(2 * value + divisor, 2 * divisor)); }
    private static int span(Point a, Point b) {
        return Math.max(Math.abs(a.x() - b.x()), Math.max(Math.abs(a.y() - b.y()), Math.abs(a.z() - b.z())));
    }
}
