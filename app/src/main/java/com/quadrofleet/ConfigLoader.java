package com.quadrofleet;

import java.io.InputStream;
import java.util.Properties;

public class ConfigLoader {

    private static final ConfigLoader INSTANCE = new ConfigLoader();

    private final Properties properties = new Properties();

    private ConfigLoader() {
        try (InputStream input = getClass().getClassLoader().getResourceAsStream("application.properties")) {
            if (input != null) {
                properties.load(input);
            }
        } catch (Exception e) {
            e.printStackTrace();
        }
    }

    public static ConfigLoader getInstance() {
        return INSTANCE;
    }

    public String getProperty(String key) {
        return properties.getProperty(key);
    }

    public Integer getPropertyAsInteger(String key) {
        // Backwards-compatible: keep the same signature, but be safer.
        return getInt(key, 0);
    }

    /**
     * Parse an integer property with a default.
     * This avoids NumberFormatException crashes and makes missing keys explicit.
     */
    public int getInt(String key, int defaultValue) {
        String val = properties.getProperty(key);
        if (val == null || val.trim().isEmpty()) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(val.trim());
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    /**
     * Parse an integer property and clamp to a range.
     */
    public int getIntClamped(String key, int defaultValue, int minInclusive, int maxInclusive) {
        int v = getInt(key, defaultValue);
        if (v < minInclusive) return minInclusive;
        if (v > maxInclusive) return maxInclusive;
        return v;
    }
    public void setProperty(String key, String value) {
        properties.setProperty(key, value);
    }
}