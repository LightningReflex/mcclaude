package com.mcclaude.plugin.worldedit;

import com.google.gson.JsonArray;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class FeatureCapabilitiesTest {
    private static final WorldEditSupport.PluginState FAWE = new WorldEditSupport.PluginState("2.16.3", true);
    private static final WorldEditSupport.PluginState WE = new WorldEditSupport.PluginState("7.4.6", true);

    @Test void refusesMissingDisabledAndConflictingPlugins() {
        assertEquals("worldedit_not_installed", WorldEditSupport.detect(true, "tested-only", null, null, false, false, false).reason());
        assertEquals("worldedit_plugin_disabled", WorldEditSupport.detect(true, "tested-only",
                new WorldEditSupport.PluginState("2.16.3", false), null, false, false, false).reason());
        assertEquals("worldedit_conflicting_plugins", WorldEditSupport.detect(true, "tested-only", FAWE, WE, false, false, false).reason());
        assertFalse(WorldEditSupport.detect(true, "tested-only", FAWE, WE, true, false, false).available());
    }

    @Test void testedVersionsRequireLinkageAndRespectGlobalToggle() {
        for (var pair : new WorldEditSupport.PluginState[] { FAWE, WE }) {
            var fawe = pair == FAWE ? pair : null;
            var we = pair == WE ? pair : null;
            var blocked = WorldEditSupport.detect(true, "tested-only", fawe, we, false, false, false);
            assertEquals("worldedit_api_unavailable", blocked.reason());
            assertFalse(blocked.available());
            var ready = WorldEditSupport.detect(true, "tested-only", fawe, we, true, false, false);
            assertEquals("tested", ready.supportStatus());
            assertTrue(ready.available());
            var disabled = WorldEditSupport.detect(false, "tested-only", fawe, we, true, false, false);
            assertEquals("worldedit_disabled", disabled.reason());
            assertFalse(disabled.available());
        }
        assertTrue(WorldEditSupport.detect(true, "tested-only",
                new WorldEditSupport.PluginState("2.16.3+44adc13", true), null, true, false, false).available());
    }

    @Test void compatiblePolicyStillProbesAndReportsUntested() {
        var future = new WorldEditSupport.PluginState("2.16.4", true);
        assertEquals("worldedit_version_unsupported", WorldEditSupport.detect(true, "tested-only", future, null, true, false, false).reason());
        var linked = WorldEditSupport.detect(true, "compatible-api", future, null, true, false, false);
        assertTrue(linked.available());
        assertEquals("untested", linked.supportStatus());
        assertEquals("worldedit_api_unavailable", WorldEditSupport.detect(true, "compatible-api", future, null, false, false, false).reason());
        assertEquals("worldedit_version_unsupported", WorldEditSupport.detect(true, "compatible-api",
                new WorldEditSupport.PluginState("2.15.9", true), null, true, false, false).reason());
        assertEquals("worldedit_version_unsupported", WorldEditSupport.detect(true, "compatible-api",
                new WorldEditSupport.PluginState("2.16.4-beta", true), null, true, false, false).reason());
        assertEquals("worldedit_conflicting_plugins", WorldEditSupport.detect(true, "tested-only",
                FAWE, null, true, true, false).reason());
        assertEquals("worldedit_jar_inventory_unavailable", WorldEditSupport.detect(true, "tested-only",
                FAWE, null, true, false, true).reason());
    }

    @Test void stableReleaseGrammarUsesImplementationSpecificBuildMetadata() {
        assertVersion("2.16.3+44adc13", true, "tested");
        assertVersion("7.4.6+7648-00664b0", false, "tested");
        assertVersion("2.16.4+ab12cd3", true, "untested");
        assertVersion("7.4.7+7649-ab12cd3", false, "untested");
        assertVersion("7.4.7", false, "untested");
        assertVersion("2.16.2147483647", true, "untested");
        for (String invalid : new String[] {"2.16.4.0-beta", "2.16.4.0", "2.16.4-rc.1+44adc13",
                "2.16.4+", "2.16.4+arbitrary", "2.16.3+arbitrary", "2.16.4+7648-00664b0",
                "2.16.04", "2.16.4\n", "2.16.2147483648", "2147483648.16.4", "2.2147483648.4"}) {
            assertVersion(invalid, true, "unsupported");
        }
        for (String invalid : new String[] {"7.4.7.0-rc", "7.4.7-rc.1", "7.4.7+00664b0", "7.5.0"}) {
            assertVersion(invalid, false, "unsupported");
        }
    }

    private static void assertVersion(String version, boolean fawe, String expected) {
        var installed = new WorldEditSupport.PluginState(version, true);
        var result = WorldEditSupport.detect(true, "compatible-api", fawe ? installed : null,
                fawe ? null : installed, true, false, false);
        assertEquals(expected, result.supportStatus(), version);
        if (expected.equals("unsupported")) {
            assertFalse(result.available(), version);
            assertEquals("worldedit_version_unsupported", result.reason(), version);
        } else {
            assertTrue(result.available(), version);
        }
    }

    @Test void outputRemainsBoundedAndMarksFutureToolsUnavailable() {
        var result = WorldEditSupport.detect(true, "tested-only", FAWE, null, true, false, false).json("tested-only", new JsonArray(), false, 32768, 1);
        assertEquals(0, result.getAsJsonObject("resource_limits").get("max_operation_volume").getAsInt() - 32768);
        assertEquals(0, result.get("active_operations").getAsInt());
        assertFalse(result.getAsJsonObject("per_tool").getAsJsonObject("worldedit_paste").get("available").getAsBoolean());
        assertFalse(result.getAsJsonObject("patterns").get("available").getAsBoolean());
    }

    @Test void blueMapDetectionNeverClaimsCapture() {
        assertEquals("bluemap_not_installed", BlueMapSupport.detect(null, false, false, true, null)
                .get("unavailable_reason").getAsString());
        assertEquals("bluemap_plugin_disabled", BlueMapSupport.detect("5.31", false, false, true, null)
                .get("unavailable_reason").getAsString());
        assertEquals("bluemap_api_unavailable", BlueMapSupport.detect("5.31", true, false, false, null)
                .get("unavailable_reason").getAsString());
        assertEquals("bluemap_api_not_ready", BlueMapSupport.detect("5.31", true, false, true, null)
                .get("unavailable_reason").getAsString());
        var ready = BlueMapSupport.detect("5.31", true, true, true, "2.8.4");
        assertTrue(ready.get("api_available").getAsBoolean());
        assertFalse(ready.getAsJsonObject("private_renderer").get("available").getAsBoolean());
    }
}
