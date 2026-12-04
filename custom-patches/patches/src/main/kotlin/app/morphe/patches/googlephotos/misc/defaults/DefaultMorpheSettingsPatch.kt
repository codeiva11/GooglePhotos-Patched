package app.morphe.patches.googlephotos.misc.defaults

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patches.googlephotos.misc.extension.sharedExtensionPatch
import app.morphe.patches.googlephotos.misc.updater.HomeActivityOnCreateFingerprint
import app.morphe.patches.shared.compat.AppCompatibilities

@Suppress("unused")
val defaultMorpheSettingsPatch = bytecodePatch(
    name = "Default Morphe settings",
    description = "Applies Morphe Settings defaults on first launch: all 26 curated Photos feature flags " +
        "(via PhenotypeSeedData.ensureSeeded, which also restores the bundled official phenotype flags " +
        "and preserves manual overrides) and the Compact (Modern UI) floating menu bar style. " +
        "Defaults only — the user can still change the flags and the bar style in Morphe Settings afterwards.",
    default = true,
) {
    compatibleWith(AppCompatibilities.GOOGLE_PHOTOS)
    dependsOn(sharedExtensionPatch)

    execute {
        // Seed defaults in HomeActivity.onCreate (same pattern as DefaultBackupSettingsPatch).
        HomeActivityOnCreateFingerprint.methodOrNull?.let { method ->
            method.addInstructions(
                0,
                "invoke-static { p0 }, Lapp/morphe/extension/shared/patches/MorpheDefaultsSeeder;->seedDefaults(Landroid/content/Context;)V"
            )
        }
    }
}
