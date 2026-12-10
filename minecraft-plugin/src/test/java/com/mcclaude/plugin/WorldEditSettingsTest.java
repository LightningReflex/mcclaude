package com.mcclaude.plugin;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class WorldEditSettingsTest {
    @Test void defaultsAndExplicitPolicy() {
        var defaults = WorldEditSettings.parse(null, null, null, null);
        assertTrue(defaults.enabled());
        assertEquals("tested-only", defaults.versionPolicy());
        assertEquals(32768, defaults.maxVolume());
        assertEquals(1, defaults.maxConcurrent());
        assertFalse(defaults.invalid());
        var configured = WorldEditSettings.parse(false, "compatible-api", 65536, 2);
        assertFalse(configured.enabled());
        assertEquals("compatible-api", configured.versionPolicy());
        assertEquals(65536, configured.maxVolume());
    }

    @Test void malformedToggleDeniesAndInvalidLimitsStayConservative() {
        var settings = WorldEditSettings.parse("true", "accept-all", Integer.MAX_VALUE, -1);
        assertFalse(settings.enabled());
        assertTrue(settings.invalid());
        assertEquals("tested-only", settings.versionPolicy());
        assertEquals(32768, settings.maxVolume());
        assertEquals(1, settings.maxConcurrent());
    }
}
