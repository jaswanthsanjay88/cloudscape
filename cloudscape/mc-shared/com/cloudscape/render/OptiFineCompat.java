package com.cloudscape.render;

/**
 * Best-effort OptiFine detection. OptiFine is not a mod loader and cannot load
 * third-party mods; when it is present we stand aside by default so its own
 * custom-cloud renderer keeps working instead of both of us drawing over
 * each other. Detection is class-name probing only — no OptiFine code is
 * linked, copied, or modified.
 */
public final class OptiFineCompat {
    private static volatile Boolean detected;

    private OptiFineCompat() {
    }

    public static boolean detected() {
        Boolean d = detected;
        if (d == null) {
            synchronized (OptiFineCompat.class) {
                if (detected == null) {
                    detected = probe();
                }
                d = detected;
            }
        }
        return d;
    }

    private static boolean probe() {
        for (String name : new String[]{"Config", "optifine.OptiFineTweaker"}) {
            try {
                Class.forName(name, false, OptiFineCompat.class.getClassLoader());
                return true;
            } catch (Throwable ignored) {
                // not present
            }
        }
        return false;
    }
}
