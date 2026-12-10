package com.mcclaude.plugin;

/** Fail-closed parsing for the one enable toggle; limits remain conservative on invalid input. */
record WorldEditSettings(boolean enabled, String versionPolicy, int maxVolume, int maxConcurrent,
                         boolean invalid) {
    static WorldEditSettings parse(Object toggle, Object policy, Object volume, Object concurrent) {
        boolean invalid = false;
        boolean enabled;
        if (toggle == null) enabled = true;
        else if (toggle instanceof Boolean value) enabled = value;
        else { enabled = false; invalid = true; }
        String versionPolicy;
        if (policy == null) versionPolicy = "tested-only";
        else if (policy.equals("tested-only") || policy.equals("compatible-api")) versionPolicy = (String) policy;
        else { versionPolicy = "tested-only"; invalid = true; }
        int maxVolume = bounded(volume, 32768, 1, 1000000);
        int maxConcurrent = bounded(concurrent, 1, 1, 8);
        invalid |= volume != null && !validNumber(volume, 1, 1000000)
                || concurrent != null && !validNumber(concurrent, 1, 8);
        return new WorldEditSettings(enabled, versionPolicy, maxVolume, maxConcurrent, invalid);
    }

    private static int bounded(Object raw, int fallback, int min, int max) {
        return validNumber(raw, min, max) ? ((Number) raw).intValue() : fallback;
    }

    private static boolean validNumber(Object raw, int min, int max) {
        if (!(raw instanceof Number number)) return false;
        long value = number.longValue();
        return value >= min && value <= max && number.doubleValue() == value;
    }
}
