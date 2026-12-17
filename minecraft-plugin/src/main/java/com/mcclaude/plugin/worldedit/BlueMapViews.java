package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonObject;
import com.mcclaude.plugin.rpc.ToolResponse;
import de.bluecolored.bluemap.api.BlueMapAPI;
import de.bluecolored.bluemap.api.BlueMapMap;
import org.bukkit.Bukkit;
import org.bukkit.World;

import java.util.UUID;
import java.util.regex.Pattern;

import static com.mcclaude.plugin.worldedit.WorldEditPlan.*;

/** Resolves a signed view on the server thread. The private webapp and browser live on the MCP host. */
final class BlueMapViews {
    static final String VERSION = "5.31";
    private static final Pattern MAP_ID = Pattern.compile("[a-zA-Z0-9][a-zA-Z0-9_-]{0,63}");
    private static final int MAX_DISTANCE = 160;
    private static final int MIN_DISTANCE = 24;
    private static final int MAX_SPAN = 160;

    private BlueMapViews() {}

    static JsonObject resolve(WorldEditPlanService plans, String owner, JsonObject input) {
        try {
            if (input.has("map_id")) fields(input, "view", "map_id", "width", "height");
            else fields(input, "view", "width", "height");
            var view = object(input.get("view"));
            int width = integer(input.get("width"), 256, 960);
            int height = integer(input.get("height"), 256, 640);
            String requestedMap = input.has("map_id") ? string(input, "map_id") : null;
            if (requestedMap != null && !MAP_ID.matcher(requestedMap).matches()) throw invalid("Use a supported map ID.");
            World world;
            Bounds coverage = null;
            Point focus;
            int distance, yaw, pitch;
            switch (string(view, "kind")) {
                case "camera" -> {
                    fields(view, "kind", "world_id", "focus", "distance", "yaw", "pitch");
                    String worldId = string(view, "world_id");
                    if (!worldId.matches(WorldEditOperationRegistry.UUID_TEXT)) throw invalid("Use a world UUID.");
                    world = Bukkit.getWorld(UUID.fromString(worldId));
                    focus = point(view.get("focus"), COORDINATE_LIMIT);
                    distance = integer(view.get("distance"), MIN_DISTANCE, MAX_DISTANCE);
                    yaw = integer(view.get("yaw"), -179, 179);
                    pitch = integer(view.get("pitch"), 25, 85);
                }
                case "operation" -> {
                    fields(view, "kind", "operation_id");
                    String id = string(view, "operation_id");
                    if (!WorldEditOperationRegistry.validId(id)) throw invalid("Use a valid operation ID.");
                    var frame = plans.viewFrame(owner, id);
                    if (frame == null || !(frame.world() instanceof BukkitTarget target) || !target.loaded()) {
                        return error("bluemap_operation_unavailable", "No retained viewable changes are available to this installation.");
                    }
                    world = target.world();
                    coverage = frame.bounds();
                    var a = coverage.min();
                    var b = coverage.max();
                    int span = Math.max(b.x() - a.x(), Math.max(b.y() - a.y(), b.z() - a.z())) + 1;
                    if (span > MAX_SPAN) throw invalid("Retained changes exceed the automatic camera span. Supply an explicit camera.");
                    focus = a.offset((b.x() - a.x()) / 2, (b.y() - a.y()) / 2, (b.z() - a.z()) / 2);
                    distance = Math.clamp(span + 12, MIN_DISTANCE, MAX_DISTANCE);
                    yaw = 35;
                    pitch = 55;
                }
                default -> throw invalid("Choose an explicit camera or a retained operation.");
            }
            if (world == null) return error("bluemap_world_unavailable", "The requested world is unavailable.");
            if (focus.y() < world.getMinHeight() || focus.y() >= world.getMaxHeight() || !insideBorder(world, focus)) {
                throw invalid("Camera focus is outside the world's height or border.");
            }
            var plugin = Bukkit.getPluginManager().getPlugin("BlueMap");
            if (plugin == null) return error("bluemap_not_installed", "BlueMap is optional and is absent on this server.");
            if (!plugin.isEnabled()) return error("bluemap_plugin_disabled", "BlueMap is disabled.");
            if (!VERSION.equals(plugin.getDescription().getVersion())) {
                return error("bluemap_capture_version_unsupported", "The private capture adapter supports BlueMap 5.31.");
            }
            return resolveMap(world, requestedMap, focus, distance, yaw, pitch, width, height, coverage);
        } catch (IllegalArgumentException ex) {
            return error("bluemap_view_invalid", ex.getMessage());
        } catch (RuntimeException | LinkageError ex) {
            return error("bluemap_api_unavailable", "Could not verify the supported BlueMap API or world.");
        }
    }

    private static JsonObject resolveMap(World world, String requestedMap, Point focus, int distance, int yaw,
                                         int pitch, int width, int height, Bounds coverage) {
        var api = BlueMapAPI.getInstance().orElse(null);
        if (api == null || api.getRenderManager() == null) return error("bluemap_api_not_ready", "The BlueMap API is not ready.");
        var mapWorld = api.getWorld(world).orElse(null);
        if (mapWorld == null) return error("bluemap_map_unavailable", "BlueMap has no loaded map for this world.");
        BlueMapMap map;
        if (requestedMap != null) {
            map = api.getMap(requestedMap).orElse(null);
            if (map != null && !map.getWorld().getId().equals(mapWorld.getId())) map = null;
        } else {
            var maps = mapWorld.getMaps();
            if (maps.size() > 1) return error("bluemap_map_ambiguous", "This world has multiple maps. Supply the intended map_id.");
            map = maps.isEmpty() ? null : maps.iterator().next();
        }
        if (map == null || !MAP_ID.matcher(map.getId()).matches()) {
            return error("bluemap_map_unavailable", "The selected world does not have that supported map.");
        }
        var result = new JsonObject();
        result.addProperty("success", true);
        result.addProperty("world_id", world.getUID().toString());
        result.addProperty("world_name", world.getName());
        result.addProperty("map_id", map.getId());
        result.addProperty("version", VERSION);
        var camera = new JsonObject();
        camera.add("focus", focus.json());
        camera.addProperty("distance", distance);
        camera.addProperty("yaw", yaw);
        camera.addProperty("pitch", pitch);
        result.add("camera", camera);
        result.addProperty("width", width);
        result.addProperty("height", height);
        if (coverage != null) result.add("framed_change_bounds", coverage.json());
        return result;
    }

    private static JsonObject error(String code, String message) { return ToolResponse.error(code, message); }
}
