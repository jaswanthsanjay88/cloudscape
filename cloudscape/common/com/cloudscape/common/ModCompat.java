package com.cloudscape.common;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Reflection-only compatibility probes for optional visual/LOD mods:
 * OptiFine, Iris / Oculus shaders, Distant Horizons, and Voxy.
 * <p>
 * No external mod jars are linked at compile time; missing classes or changed
 * internal signatures degrade gracefully to safe no-ops.
 */
public final class ModCompat {
    private static volatile Boolean optiFineLoaded;
    private static volatile Boolean voxyLoaded;
    private static volatile Boolean dhLoaded;

    private static volatile boolean irisInit;
    private static Object irisApiInstance;
    private static Method irisIsShaderPackInUse;
    private static Method irisIsShadowPass;
    private static Method irisAssignPipeline;
    private static Method irisGetPipelineManager;
    private static Method irisGetPipelineNullable;
    private static Method irisGetCloudSetting;
    private static Object irisProgramClouds;
    private static Object irisProgramBasic;
    private static volatile Object irisCloudsVertexFormat;
    private static volatile boolean irisCloudsFormatChecked;

    private static volatile boolean dhInit;
    private static Object dhDelayedConfigs;
    private static Object dhDelayedRenderProxy;
    private static volatile boolean dhCloudsSynced;
    private static volatile boolean dhLastDisabledState;

    private ModCompat() {
    }

    // ---------- OptiFine ----------

    public static boolean isOptiFineDetected() {
        Boolean cached = optiFineLoaded;
        if (cached == null) {
            synchronized (ModCompat.class) {
                if (optiFineLoaded == null) {
                    optiFineLoaded = anyClassPresent("Config", "optifine.OptiFineTweaker");
                }
                cached = optiFineLoaded;
            }
        }
        return cached;
    }

    // ---------- Iris / Oculus Shaders ----------

    public static boolean isShaderModLoaded() {
        ensureIrisInit();
        return irisApiInstance != null;
    }

    public static boolean isShaderPackInUse() {
        ensureIrisInit();
        if (irisApiInstance == null || irisIsShaderPackInUse == null) {
            return false;
        }
        try {
            Object res = irisIsShaderPackInUse.invoke(irisApiInstance);
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    public static boolean isRenderingShadowPass() {
        ensureIrisInit();
        if (irisApiInstance == null || irisIsShadowPass == null) {
            return false;
        }
        try {
            Object res = irisIsShadowPass.invoke(irisApiInstance);
            return Boolean.TRUE.equals(res);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Returns true when the active shader pack explicitly disables vanilla/geometry
     * clouds (CloudSetting.OFF in shaders.properties), which packs like Complementary
     * Unbound, BSL, and MakeUp set when they render their own volumetric clouds.
     */
    public static boolean isShaderPackDisablingClouds() {
        if (!isShaderPackInUse()) {
            return false;
        }
        if (irisGetPipelineManager == null) {
            return false;
        }
        try {
            Object mgr = irisGetPipelineManager.invoke(null);
            if (mgr == null) {
                return false;
            }
            if (irisGetPipelineNullable == null) {
                irisGetPipelineNullable = mgr.getClass().getMethod("getPipelineNullable");
            }
            Object pipeline = irisGetPipelineNullable.invoke(mgr);
            if (pipeline == null) {
                return false;
            }
            if (irisGetCloudSetting == null) {
                irisGetCloudSetting = pipeline.getClass().getMethod("getCloudSetting");
            }
            Object setting = irisGetCloudSetting.invoke(pipeline);
            return setting != null && "OFF".equals(setting.toString());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Returns Iris's {@code IrisVertexFormats.CLOUDS} (Position + Color + Normal) when
     * running under Iris on MC 26.x so {@code gbuffers_clouds} receives real normals.
     */
    public static Object getIrisCloudsVertexFormat() {
        if (!irisCloudsFormatChecked) {
            synchronized (ModCompat.class) {
                if (!irisCloudsFormatChecked) {
                    irisCloudsFormatChecked = true;
                    ClassLoader cl = ModCompat.class.getClassLoader();
                    for (String clsName : new String[]{
                            "net.irisshaders.iris.vertices.IrisVertexFormats",
                            "net.coderbot.iris.vertices.IrisVertexFormats"
                    }) {
                        try {
                            Class<?> fmtCls = Class.forName(clsName, false, cl);
                            Field cloudsField = fmtCls.getField("CLOUDS");
                            irisCloudsVertexFormat = cloudsField.get(null);
                            if (irisCloudsVertexFormat != null) {
                                break;
                            }
                        } catch (Throwable ignored) {
                            // Try next namespace or degrade gracefully when Iris is absent
                        }
                    }
                }
            }
        }
        return irisCloudsVertexFormat;
    }

    /**
     * Registers a MC 26.x RenderPipeline with Iris (v0.3+) so shaderpacks know
     * which gbuffer program to route custom cloud passes through instead of
     * rejecting unregistered pipelines.
     */
    public static boolean assignIrisPipeline(Object renderPipeline, boolean preferCloudsProgram) {
        if (renderPipeline == null) {
            return false;
        }
        ensureIrisInit();
        if (irisApiInstance == null || irisAssignPipeline == null) {
            return false;
        }
        Object program = preferCloudsProgram && irisProgramClouds != null
                ? irisProgramClouds
                : (irisProgramBasic != null ? irisProgramBasic : irisProgramClouds);
        if (program == null) {
            return false;
        }
        try {
            irisAssignPipeline.invoke(irisApiInstance, renderPipeline, program);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void ensureIrisInit() {
        if (irisInit) {
            return;
        }
        synchronized (ModCompat.class) {
            if (irisInit) {
                return;
            }
            irisInit = true;
            ClassLoader cl = ModCompat.class.getClassLoader();
            String[] apiClasses = {
                    "net.irisshaders.iris.api.v0.IrisApi",
                    "net.coderbot.iris.api.v0.IrisApi"
            };
            String[] programClasses = {
                    "net.irisshaders.iris.api.v0.IrisProgram",
                    "net.coderbot.iris.api.v0.IrisProgram"
            };
            for (int i = 0; i < apiClasses.length; i++) {
                try {
                    Class<?> apiCls = Class.forName(apiClasses[i], false, cl);
                    Method getInst = apiCls.getMethod("getInstance");
                    Object inst = getInst.invoke(null);
                    if (inst == null) {
                        continue;
                    }
                    irisApiInstance = inst;
                    irisIsShaderPackInUse = findNoArgBooleanMethod(apiCls, "isShaderPackInUse");
                    irisIsShadowPass = findNoArgBooleanMethod(apiCls, "isRenderingShadowPass");
                    try {
                        Class<?> progCls = Class.forName(programClasses[i], false, cl);
                        irisProgramClouds = findEnumConstant(progCls, "CLOUDS", "BASIC", "TERRAIN");
                        irisProgramBasic = findEnumConstant(progCls, "BASIC", "CLOUDS", "TERRAIN");
                        for (Method m : apiCls.getMethods()) {
                            if (m.getName().equals("assignPipeline") && m.getParameterCount() == 2) {
                                irisAssignPipeline = m;
                                break;
                            }
                        }
                    } catch (Throwable ignored) {
                        // Older Iris API (1.21.1) has no assignPipeline(RenderPipeline, IrisProgram)
                    }
                    try {
                        String irisMain = i == 0 ? "net.irisshaders.iris.Iris" : "net.coderbot.iris.Iris";
                        Class<?> irisCls = Class.forName(irisMain, false, cl);
                        irisGetPipelineManager = irisCls.getMethod("getPipelineManager");
                    } catch (Throwable ignored) {
                        // Optional pipeline cloud-setting probe
                    }
                    break;
                } catch (Throwable ignored) {
                    // Try next namespace (Oculus / Iris legacy)
                }
            }
        }
    }

    // ---------- Distant Horizons ----------

    public static boolean isDistantHorizonsLoaded() {
        Boolean cached = dhLoaded;
        if (cached == null) {
            synchronized (ModCompat.class) {
                if (dhLoaded == null) {
                    dhLoaded = anyClassPresent(
                            "com.seibel.distanthorizons.api.DhApi",
                            "com.seibel.distanthorizons.core.api.internal.ClientApi",
                            "com.seibel.distanthorizons.common.wrappers.McObjectConverter"
                    );
                }
                cached = dhLoaded;
            }
        }
        return cached;
    }

    public static boolean isDistantHorizonsActive() {
        if (!isDistantHorizonsLoaded()) {
            return false;
        }
        ensureDhInit();
        if (dhDelayedConfigs == null) {
            return true;
        }
        try {
            Object graphics = dhDelayedConfigs.getClass().getMethod("graphics").invoke(dhDelayedConfigs);
            if (graphics == null) {
                return true;
            }
            Object renderingEntry = graphics.getClass().getMethod("renderingEnabled").invoke(graphics);
            if (renderingEntry != null) {
                Object val = renderingEntry.getClass().getMethod("getValue").invoke(renderingEntry);
                if (val instanceof Boolean b) {
                    return b;
                }
            }
        } catch (Throwable ignored) {
            // Fall back to loaded=true when DH config API differs across versions
        }
        return true;
    }

    /**
     * Suppresses Distant Horizons' built-in generic cloud layer so PixlSky
     * doesn't double-render alongside DH clouds. Restores when turned off.
     */
    public static void syncDistantHorizonsClouds(boolean disableDhClouds) {
        if (!isDistantHorizonsLoaded()) {
            return;
        }
        if (dhCloudsSynced && dhLastDisabledState == disableDhClouds) {
            return;
        }
        ensureDhInit();
        if (dhDelayedConfigs == null) {
            return;
        }
        try {
            Object graphics = dhDelayedConfigs.getClass().getMethod("graphics").invoke(dhDelayedConfigs);
            if (graphics == null) {
                return;
            }
            // Probe genericRendering() / cloudRendering() / fog() config groups across DH 2.x/3.x
            boolean updated = trySetBoolConfig(graphics, !disableDhClouds,
                    "cloudRendering", "cloudRenderingEnabled", "drawClouds");
            if (!updated) {
                for (String subName : new String[]{"genericRendering", "advanced"}) {
                    try {
                        Object sub = graphics.getClass().getMethod(subName).invoke(graphics);
                        if (sub != null && trySetBoolConfig(sub, !disableDhClouds,
                                "cloudRendering", "cloudRenderingEnabled", "drawClouds")) {
                            updated = true;
                            break;
                        }
                    } catch (Throwable ignored) {
                        // Optional sub-config
                    }
                }
            }
            dhCloudsSynced = true;
            dhLastDisabledState = disableDhClouds;
        } catch (Throwable ignored) {
            dhCloudsSynced = true;
            dhLastDisabledState = disableDhClouds;
        }
    }

    public static boolean hasDhRenderProxy() {
        if (!isDistantHorizonsLoaded()) {
            return false;
        }
        ensureDhInit();
        return dhDelayedRenderProxy != null;
    }

    private static void ensureDhInit() {
        if (dhInit) {
            return;
        }
        synchronized (ModCompat.class) {
            if (dhInit) {
                return;
            }
            dhInit = true;
            try {
                Class<?> delayedCls = Class.forName(
                        "com.seibel.distanthorizons.api.DhApi$Delayed",
                        false,
                        ModCompat.class.getClassLoader());
                Field configsField = delayedCls.getField("configs");
                dhDelayedConfigs = configsField.get(null);
                Field proxyField = delayedCls.getField("renderProxy");
                dhDelayedRenderProxy = proxyField.get(null);
            } catch (Throwable ignored) {
                // DH API Delayed singletons may initialize later in client startup; allow retry if both null
                if (dhDelayedConfigs == null && dhDelayedRenderProxy == null) {
                    dhInit = false;
                }
            }
        }
    }

    // ---------- Voxy ----------

    public static boolean isVoxyLoaded() {
        Boolean cached = voxyLoaded;
        if (cached == null) {
            synchronized (ModCompat.class) {
                if (voxyLoaded == null) {
                    voxyLoaded = anyClassPresent(
                            "me.cortex.voxy.client.VoxyClient",
                            "me.cortex.voxy.client.VoxyClientInstance",
                            "me.cortex.voxy.client.core.VoxyRenderSystem",
                            "me.cortex.voxy.commonImpl.VoxyCommon"
                    );
                }
                cached = voxyLoaded;
            }
        }
        return cached;
    }

    // ---------- Combined LOD horizon helper ----------

    public static boolean isLodModActive(CloudSettings s) {
        if (s == null) {
            return false;
        }
        return (s.distantHorizonsSupport && isDistantHorizonsActive())
                || (s.voxySupport && isVoxyLoaded());
    }

    public static float effectiveCloudDistance(CloudSettings s, float defaultLodMinDistance) {
        if (s == null) {
            return defaultLodMinDistance;
        }
        if (isLodModActive(s)) {
            if (s.lodCloudDistance > 0f) {
                return s.lodCloudDistance;
            }
            return Math.max(s.cloudDistance, defaultLodMinDistance);
        }
        return s.cloudDistance;
    }

    // ---------- Reflection utilities ----------

    private static boolean anyClassPresent(String... names) {
        ClassLoader cl = ModCompat.class.getClassLoader();
        for (String name : names) {
            try {
                Class.forName(name, false, cl);
                return true;
            } catch (Throwable ignored) {
                // not present
            }
        }
        return false;
    }

    private static Method findNoArgBooleanMethod(Class<?> type, String name) {
        try {
            Method m = type.getMethod(name);
            if (m.getParameterCount() == 0) {
                return m;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static Object findEnumConstant(Class<?> enumType, String... preferredNames) {
        Object[] constants = enumType.getEnumConstants();
        if (constants == null) {
            return null;
        }
        for (String name : preferredNames) {
            for (Object c : constants) {
                if (c.toString().equals(name)) {
                    return c;
                }
            }
        }
        return constants.length > 0 ? constants[0] : null;
    }

    private static boolean trySetBoolConfig(Object configGroup, boolean value, String... methodNames) {
        for (String name : methodNames) {
            try {
                Object entry = configGroup.getClass().getMethod(name).invoke(configGroup);
                if (entry == null) {
                    continue;
                }
                Method setMethod = entry.getClass().getMethod("set", Object.class);
                setMethod.invoke(entry, value);
                return true;
            } catch (Throwable ignored) {
                // Method signature or name not present on this DH version
            }
        }
        return false;
    }
}
