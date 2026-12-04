package app.morphe.extension.shared.patches;

import android.content.Context;
import android.content.SharedPreferences;
import app.morphe.extension.shared.Logger;

/**
 * Seeds Morphe Settings defaults on first launch (fresh install or upgrade).
 *
 * 1. All 26 curated Photos feature flags — via upstream's own
 *    PhenotypeSeedData.ensureSeeded(), which restores the bundled official
 *    phenotype flags, applies the 26 curated defaults from
 *    PhotoFlagsRegistry, preserves the user's manual overrides, and guards
 *    re-seeding with an asset CRC + curated-version marker. Upstream ships
 *    this mechanism but never calls it (ensureSeeded has no caller in the
 *    bundle), so without this hook the flags only apply when the user taps
 *    "Apply presets" in Morphe Settings.
 * 2. Floating menu bar style "Compact (Modern UI)" — writes
 *    morphe_floating_bar_mode = "compact" into the phenotype prefs, but only
 *    when the user has never chosen a style, so a later manual choice of
 *    Stock / Minimal is never overwritten.
 *
 * Everything here is a default, not a force: the user can still change the
 * flags and the bar style in Morphe Settings afterwards.
 */
public final class MorpheDefaultsSeeder {
    private MorpheDefaultsSeeder() {}

    private static final String PHENOTYPE_PREFS_FILE = "com.google.android.apps.photos.phenotype";

    /**
     * Called from HomeActivity.onCreate (index 0). Never throws — startup
     * must not fail because of a defaults seeder.
     */
    public static void seedDefaults(Context context) {
        if (context == null) return;
        try {
            seedFlags(context);
        } catch (Throwable t) {
            Logger.printException(() -> "Morphe: Failed to seed Morphe flag defaults", t);
        }
        try {
            seedBarMode(context);
        } catch (Throwable t) {
            Logger.printException(() -> "Morphe: Failed to seed floating bar mode default", t);
        }
    }

    /**
     * Applies the 26 curated Morphe flags (and restores the bundled official
     * phenotype flags) on first launch. Upstream's ensureSeeded() is
     * idempotent: it only re-seeds when the bundled phenotype asset changed
     * or the curated version bumped, and it preserves manual overrides.
     */
    private static void seedFlags(Context context) {
        PhenotypeSeedData.ensureSeeded(context);
    }

    /**
     * Defaults the floating menu bar style to Compact (Modern UI) — the style
     * marked "[Recommended]" in Morphe Settings — but only if the user has
     * never picked a style. An existing choice is never overwritten.
     */
    private static void seedBarMode(Context context) {
        SharedPreferences prefs = context.getSharedPreferences(
                PHENOTYPE_PREFS_FILE, Context.MODE_PRIVATE);
        if (!prefs.contains(FloatingTabBarHelper.PREF_BAR_MODE)) {
            FloatingTabBarHelper.setBarMode(context, FloatingTabBarHelper.MODE_COMPACT);
            Logger.printInfo(() -> "Morphe: Seeded floating bar mode default (compact)");
        }
    }
}
