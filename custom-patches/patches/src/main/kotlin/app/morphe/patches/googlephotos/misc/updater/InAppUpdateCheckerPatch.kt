package app.morphe.patches.googlephotos.misc.updater

import app.morphe.patcher.extensions.InstructionExtensions.addInstructions
import app.morphe.patcher.patch.bytecodePatch
import app.morphe.patcher.patch.resourcePatch
import app.morphe.patcher.patch.stringOption
import app.morphe.patches.googlephotos.misc.extension.sharedExtensionPatch
import app.morphe.patches.shared.compat.AppCompatibilities
import org.w3c.dom.Element

val inAppUpdateCheckerResourcePatch = resourcePatch {
    execute {
        document("AndroidManifest.xml").use { document ->
            val manifestNode = document.getElementsByTagName("manifest").item(0)
            val existingPermissions = document.getElementsByTagName("uses-permission")
            fun hasPermission(name: String): Boolean {
                return (0 until existingPermissions.length).any { i ->
                    (existingPermissions.item(i) as? Element)?.getAttribute("android:name") == name
                }
            }
            fun addPermission(name: String) {
                if (!hasPermission(name)) {
                    val permissionNode = document.createElement("uses-permission")
                    permissionNode.setAttribute("android:name", name)
                    manifestNode.appendChild(permissionNode)
                }
            }
            addPermission("android.permission.REQUEST_INSTALL_PACKAGES")
            // Background silent downloads (JobScheduler, survives reboot):
            // the persisted periodic job needs RECEIVE_BOOT_COMPLETED.
            addPermission("android.permission.RECEIVE_BOOT_COMPLETED")
            // Overlay popup over the home screen / any app (UpdateOverlayPopup):
            // the popup needs "Display over other apps", i.e.
            // SYSTEM_ALERT_WINDOW. Declaring it only lists the permission;
            // the user still grants it once in Settings. The overlay feature
            // is OFF by default (no prompt), so without the grant the popup
            // can only appear when the app is opened.
            addPermission("android.permission.SYSTEM_ALERT_WINDOW")

            // UpdateCheckJobService must be declared in the manifest, or the
            // system refuses to run the background job. Added idempotently.
            val applicationNode = document.getElementsByTagName("application").item(0)
            if (applicationNode != null) {
                val existingServices = document.getElementsByTagName("service")
                val serviceAlreadyAdded = (0 until existingServices.length).any { i ->
                    (existingServices.item(i) as? Element)?.getAttribute("android:name") ==
                        "app.morphe.extension.shared.updater.UpdateCheckJobService"
                }
                if (!serviceAlreadyAdded) {
                    val serviceNode = document.createElement("service")
                    serviceNode.setAttribute("android:name", "app.morphe.extension.shared.updater.UpdateCheckJobService")
                    serviceNode.setAttribute("android:permission", "android.permission.BIND_JOB_SERVICE")
                    serviceNode.setAttribute("android:exported", "false")
                    applicationNode.appendChild(serviceNode)
                }
            }
        }
    }
}

@Suppress("unused")
val inAppUpdateCheckerPatch = bytecodePatch(
    name = "Enable in-app update checker",
    description = "Checks for newer patched Google Photos releases on GitHub and prompts to update.",
    default = true,
) {
    compatibleWith(AppCompatibilities.GOOGLE_PHOTOS)
    dependsOn(inAppUpdateCheckerResourcePatch)
    dependsOn(sharedExtensionPatch)


    val releaseApiUrl by stringOption(
        key = "releaseApiUrl",
        default = "https://api.github.com/repos/codeiva11/GooglePhotos-Patched/releases/latest",
        title = "GitHub Release API URL",
        description = "Endpoint to check for the latest patched Google Photos APK release.",
        required = true,
    )

    execute {
        HomeActivityOnCreateFingerprint.method.addInstructions(
            0,
            """
                const-string v0, "$releaseApiUrl"
                invoke-static {p0, v0}, Lapp/morphe/extension/shared/updater/GitHubReleaseChecker;->checkUpdateOnStartup(Landroid/content/Context;Ljava/lang/String;)V
            """.trimIndent()
        )
    }
}

