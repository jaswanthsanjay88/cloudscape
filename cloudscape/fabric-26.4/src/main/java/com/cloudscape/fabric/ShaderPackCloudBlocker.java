package com.cloudscape.fabric;

import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * Automatically disables built-in clouds on active Iris shader packs when PixlSky
 * renders under shaders, preventing double-cloud stacking and keeping user pack
 * settings intact when Iris writes its properties file.
 */
public final class ShaderPackCloudBlocker {
    private static final Logger LOGGER = LoggerFactory.getLogger("PixlSky");
    private static final Pattern WORD = Pattern.compile("[A-Z]?[a-z]+|[A-Z]+(?![a-z])|[0-9]+");
    private static final Pattern OFF = Pattern.compile("(?i)\\s*(off|none|disabled?|no clouds?)\\s*");
    private static final Pattern VANILLA = Pattern.compile("(?i)\\s*vanilla\\s*");
    private static final Set<String> KINDS = Set.of(
            "CLOUD", "CLOUDS", "VOLUMETRIC", "PLANAR", "VANILLA", "BLOCKY",
            "CUMULUS", "ALTOCUMULUS", "CIRRUS", "CIRROCUMULUS", "CIRROSTRATUS",
            "CONGESTUS", "STRATUS", "ALTOSTRATUS", "STRATOCUMULUS", "NIMBOSTRATUS",
            "CUMULONIMBUS", "NOCTILUCENT", "LAYER", "LAYERS", "SHADOW", "SHADOWS",
            "ENABLE", "ENABLED", "STYLE", "TYPE", "MODE", "DEFINE", "SKY"
    );

    private static final ThreadLocal<Path> CURRENT_PACK_ROOT = new ThreadLocal<>();
    private static final Map<String, String> OWN_VALUES = Collections.synchronizedMap(new HashMap<>());
    private static final Set<String> BROKEN_PACKS = Collections.synchronizedSet(new HashSet<>());
    private static volatile String appliedPackUri;

    private ShaderPackCloudBlocker() {
    }

    public static void pushPackRoot(Path root) {
        CURRENT_PACK_ROOT.set(root);
    }

    public static void popPackRoot() {
        CURRENT_PACK_ROOT.remove();
    }

    /**
     * Constructs Iris's ShaderPackOptions, scans visible cloud options, and if
     * PixlSky is configured to replace shader-pack clouds, re-evaluates with those
     * pack cloud options switched off.
     */
    public static Object createOptionsWithCloudsOff(
            Object includes,
            Map<String, String> overrides,
            Properties realtimeProperties,
            String shaderPropertiesSource) throws ReflectiveOperationException {
        Class<?> optionsClass = Class.forName("net.irisshaders.iris.shaderpack.option.ShaderPackOptions");
        Class<?> includeGraphClass = Class.forName("net.irisshaders.iris.shaderpack.include.IncludeGraph");
        Constructor<?> ctor = optionsClass.getConstructor(includeGraphClass, Map.class, Properties.class, String.class);

        Object options = ctor.newInstance(includes, overrides, realtimeProperties, shaderPropertiesSource);
        Path packRoot = CURRENT_PACK_ROOT.get();
        if (packRoot == null || !shouldSuppressShaderClouds()) {
            OWN_VALUES.clear();
            appliedPackUri = null;
            return options;
        }

        String packUri = packRoot.toUri().toString();
        if (BROKEN_PACKS.contains(packUri)) {
            OWN_VALUES.clear();
            appliedPackUri = null;
            return options;
        }

        Object optionSet = optionsClass.getMethod("getOptionSet").invoke(options);
        Object optionValues = optionsClass.getMethod("getOptionValues").invoke(options);
        Class<?> optionValuesClass = Class.forName("net.irisshaders.iris.shaderpack.option.values.OptionValues");
        Method getBoolVal = optionValuesClass.getMethod("getBooleanValueOrDefault", String.class);
        Method getStrVal = optionValuesClass.getMethod("getStringValueOrDefault", String.class);

        @SuppressWarnings("unchecked")
        Map<String, ?> boolOpts = (Map<String, ?>) optionSet.getClass().getMethod("getBooleanOptions").invoke(optionSet);
        Map<String, Boolean> flags = new HashMap<>();
        for (String name : boolOpts.keySet()) {
            flags.put(name, (Boolean) getBoolVal.invoke(optionValues, name));
        }

        @SuppressWarnings("unchecked")
        Map<String, ?> strOpts = (Map<String, ?>) optionSet.getClass().getMethod("getStringOptions").invoke(optionSet);
        Map<String, String> picks = new HashMap<>();
        Map<String, List<String>> choices = new HashMap<>();
        for (Map.Entry<String, ?> entry : strOpts.entrySet()) {
            String name = entry.getKey();
            picks.put(name, (String) getStrVal.invoke(optionValues, name));
            Object opt = entry.getValue().getClass().getMethod("getOption").invoke(entry.getValue());
            @SuppressWarnings("unchecked")
            List<String> allowed = (List<String>) opt.getClass().getMethod("getAllowedValues").invoke(opt);
            choices.put(name, allowed);
        }

        Map<String, String> off = computeOffValues(packUri, packRoot, flags, picks, choices, overrides);
        if (off.isEmpty()) {
            return options;
        }

        Map<String, String> merged = overrides == null ? new HashMap<>() : new HashMap<>(overrides);
        merged.putAll(off);
        return ctor.newInstance(includes, merged, realtimeProperties, shaderPropertiesSource);
    }

    /** Restores user values before Iris writes shaderpack options back to disk. */
    public static void restoreUserValues(Properties out) {
        if (out == null) {
            return;
        }
        synchronized (OWN_VALUES) {
            for (Map.Entry<String, String> e : OWN_VALUES.entrySet()) {
                if (e.getValue() == null) {
                    out.remove(e.getKey());
                } else {
                    out.setProperty(e.getKey(), e.getValue());
                }
            }
        }
    }

    /** If a shaderpack failed to compile with clouds off, mark it and trigger one clean reload. */
    public static void onPackLoadResult(boolean success) {
        if (success) {
            return;
        }
        String uri = appliedPackUri;
        if (uri != null && BROKEN_PACKS.add(uri)) {
            appliedPackUri = null;
            LOGGER.warn("[PixlSky] Shader pack could not load with its built-in clouds suppressed; reloading with pack clouds enabled.");
            Minecraft.getInstance().execute(() -> {
                try {
                    Class<?> irisClass = Class.forName("net.irisshaders.iris.Iris");
                    irisClass.getMethod("reload").invoke(null);
                } catch (Throwable t) {
                    LOGGER.warn("[PixlSky] Failed to reload Iris shader pack", t);
                }
            });
        }
    }

    private static boolean shouldSuppressShaderClouds() {
        var s = CloudscapeFabricClient.SETTINGS;
        return s.enabled && s.shaderSupport && s.disableShaderPackClouds
                && !s.yieldToShaderClouds && !s.yieldToVolumetricShaderClouds;
    }

    private static Map<String, String> computeOffValues(
            String packUri,
            Path packRoot,
            Map<String, Boolean> flags,
            Map<String, String> picks,
            Map<String, List<String>> choices,
            Map<String, String> overrides) {
        OWN_VALUES.clear();
        appliedPackUri = null;

        Map<String, String> off = new TreeMap<>();
        Map<String, String> lang = loadLang(packRoot);
        Set<String> shown = loadShownOptions(packRoot, lang);

        for (Map.Entry<String, Boolean> e : flags.entrySet()) {
            String name = e.getKey();
            if (Boolean.TRUE.equals(e.getValue()) && isCloudOption(name) && shown.contains(name)) {
                off.put(name, "false");
            }
        }

        for (Map.Entry<String, String> e : picks.entrySet()) {
            String name = e.getKey();
            String current = e.getValue();
            if (!isCloudOption(name) || !shown.contains(name)) {
                continue;
            }
            List<String> allowed = choices.getOrDefault(name, List.of());
            String target = findMatchingValue(name, allowed, lang, OFF);
            if (target == null) {
                target = findMatchingValue(name, allowed, lang, VANILLA);
            }
            if (target != null && !target.equals(current)) {
                off.put(name, target);
            }
        }

        if (overrides != null) {
            for (String key : off.keySet()) {
                OWN_VALUES.put(key, overrides.get(key));
            }
        } else {
            for (String key : off.keySet()) {
                OWN_VALUES.put(key, null);
            }
        }

        if (!off.isEmpty()) {
            appliedPackUri = packUri;
            LOGGER.info("[PixlSky] Disabled shader pack clouds ({}) so PixlSky renders cleanly without double clouds.",
                    String.join(", ", off.keySet()));
        }
        return off;
    }

    private static String findMatchingValue(String optionName, List<String> allowed, Map<String, String> lang, Pattern labelPattern) {
        for (String value : allowed) {
            String label = lang.get("value." + optionName + "." + value);
            if (label != null && labelPattern.matcher(label).matches()) {
                return value;
            }
        }
        return null;
    }

    static boolean isCloudOption(String name) {
        boolean hasCloud = false;
        Matcher m = WORD.matcher(name);
        while (m.find()) {
            String w = m.group().toUpperCase(Locale.ROOT);
            boolean digitsOnly = w.chars().allMatch(Character::isDigit);
            if (!KINDS.contains(w) && !digitsOnly && w.length() > 1) {
                return false;
            }
            if ("CLOUD".equals(w) || "CLOUDS".equals(w)) {
                hasCloud = true;
            }
        }
        return hasCloud;
    }

    private static Set<String> loadShownOptions(Path packRoot, Map<String, String> lang) {
        Set<String> shown = new HashSet<>();
        boolean hasScreens = false;
        String props = readUtf8(packRoot.resolve("shaders.properties"));
        if (props != null) {
            String[] lines = props.replaceAll("\\\\\\R", "").split("\\R");
            for (String line : lines) {
                int eq = line.indexOf('=');
                if (eq < 0 || line.trim().startsWith("#")) {
                    continue;
                }
                String key = line.substring(0, eq).trim();
                boolean isScreen = "screen".equals(key) || (key.startsWith("screen.") && !key.endsWith(".columns"));
                if (!isScreen && !"sliders".equals(key)) {
                    continue;
                }
                hasScreens |= isScreen;
                for (String token : line.substring(eq + 1).trim().split("\\s+")) {
                    if (!token.isEmpty() && !token.startsWith("[") && !token.startsWith("<") && !"*".equals(token)) {
                        shown.add(token);
                    }
                }
            }
        }
        if (!hasScreens) {
            for (String key : lang.keySet()) {
                if (key.startsWith("option.") && key.indexOf('.', 7) < 0) {
                    shown.add(key.substring(7));
                }
            }
        }
        return shown;
    }

    private static Map<String, String> loadLang(Path packRoot) {
        Map<String, String> map = new HashMap<>();
        Path langDir = packRoot.resolve("lang");
        if (!Files.isDirectory(langDir)) {
            return map;
        }
        try (Stream<Path> files = Files.list(langDir)) {
            String raw = files
                    .filter(p -> "en_us.lang".equalsIgnoreCase(p.getFileName().toString()))
                    .findFirst()
                    .map(ShaderPackCloudBlocker::readUtf8)
                    .orElse(null);
            if (raw != null) {
                for (String line : raw.split("\\R")) {
                    int eq = line.indexOf('=');
                    if (eq > 0 && !line.startsWith("#")) {
                        String key = line.substring(0, eq).trim();
                        String val = line.substring(eq + 1).replaceAll("§.", "").trim();
                        map.put(key, val);
                    }
                }
            }
        } catch (IOException ignored) {
        }
        return map;
    }

    private static String readUtf8(Path path) {
        try {
            return Files.isRegularFile(path) ? Files.readString(path, StandardCharsets.UTF_8) : null;
        } catch (IOException e) {
            return null;
        }
    }
}
