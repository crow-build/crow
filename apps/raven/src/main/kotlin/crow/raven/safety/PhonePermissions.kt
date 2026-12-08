package crow.raven.safety

import crow.agent.Capability
import crow.runtime.AppHost
import crow.runtime.PermissionStatus
import crow.system.Permissions
import crow.system.SpecialAccess

/**
 * Pure-JVM mapping between OS-backed [Capability] values (runtime permissions and [SpecialAccess]
 * settings) and Android permission/settings controls (`RAVEN-R8.md` §6.2).
 *
 * Kept free of `android.*` imports so status derivation, button labels, and request-list rules run
 * in fast JVM tests as well as UI screens.
 */
internal object PhonePermissions {
    const val ACCESS_COARSE_LOCATION: String = "android.permission.ACCESS_COARSE_LOCATION"
    const val ACCESS_FINE_LOCATION: String = "android.permission.ACCESS_FINE_LOCATION"
    const val READ_CONTACTS: String = "android.permission.READ_CONTACTS"
    const val READ_CALENDAR: String = "android.permission.READ_CALENDAR"

    /**
     * OS-backed capabilities shown as chips in the "Phone permissions" card on
     * `PermissionsMatrixScreen` (`RAVEN-R8.md` §6.2).
     */
    val CHIP_CAPABILITIES: List<Capability> =
        listOf(
            Capability.NotificationListener,
            Capability.ScreenContext,
            Capability.Location,
            Capability.Contacts,
            Capability.Calendar,
        )

    /** Display label for one Phone permissions chip on `PermissionsMatrixScreen`. */
    fun chipLabel(capability: Capability): String =
        when (capability) {
            Capability.ScreenContext -> "Assistant"
            else -> CapabilityMeta.info(capability).shortLabel
        }

    /** Android [SpecialAccess] page backing [capability], or `null` if not a special-access gate. */
    fun specialAccessFor(capability: Capability): SpecialAccess? =
        when (capability) {
            Capability.NotificationListener -> SpecialAccess.NotificationListener
            Capability.ScreenContext -> SpecialAccess.AssistantRole
            else -> null
        }

    /** Android runtime permission identifiers backing [capability], or empty if none. */
    fun runtimePermissionsFor(capability: Capability): List<String> =
        when (capability) {
            // Android 12+ requires requesting coarse alongside fine so the person can choose
            // Approximate or Precise.
            Capability.Location -> listOf(ACCESS_COARSE_LOCATION, ACCESS_FINE_LOCATION)
            Capability.Contacts -> listOf(READ_CONTACTS)
            Capability.Calendar -> listOf(READ_CALENDAR)
            else -> emptyList()
        }

    /** Reactive [PermissionStatus] for [capability] read from [permissions] (tracked). */
    fun status(capability: Capability, permissions: Permissions): PermissionStatus {
        val special = specialAccessFor(capability)
        if (special != null) {
            return if (permissions.special(special).value) PermissionStatus.Granted else PermissionStatus.Denied
        }
        val perms = runtimePermissionsFor(capability)
        if (perms.isEmpty()) return PermissionStatus.Granted
        return combineStatuses(perms.map { permissions.status(it).value })
    }

    /** Untracked snapshot of [PermissionStatus] for [capability] read from [permissions]. */
    fun statusPeek(capability: Capability, permissions: Permissions): PermissionStatus {
        val special = specialAccessFor(capability)
        if (special != null) {
            return if (permissions.special(special).peek()) PermissionStatus.Granted else PermissionStatus.Denied
        }
        val perms = runtimePermissionsFor(capability)
        if (perms.isEmpty()) return PermissionStatus.Granted
        return combineStatuses(perms.map { permissions.status(it).peek() })
    }

    /**
     * Reactive primary button label for a `PhonePoolMissing` approval card (`RAVEN-R8.md` §6.2):
     * - `"Open Settings"` when a missing capability requires an Android [SpecialAccess] page.
     * - `"Open app settings"` when a missing runtime capability is [PermissionStatus.PermanentlyDenied].
     * - `"Grant permission"` otherwise.
     */
    fun grantLabel(
        missingCapabilities: Collection<Capability>,
        permissions: Permissions,
    ): String {
        val hasMissingSpecial =
            missingCapabilities.any { cap ->
                val special = specialAccessFor(cap)
                special != null && !permissions.special(special).value
            }
        if (hasMissingSpecial) return "Open Settings"
        val permanentlyDenied =
            missingCapabilities
                .filter { runtimePermissionsFor(it).isNotEmpty() }
                .any { status(it, permissions) == PermissionStatus.PermanentlyDenied }
        return if (permanentlyDenied) "Open app settings" else "Grant permission"
    }

    /**
     * Handles a tap on one Phone permissions chip (`RAVEN-R8.md` §6.2):
     * - Special-access capabilities (e.g. Notifications) -> always open that [SpecialAccess] page.
     * - Runtime [PermissionStatus.Granted] ("On") -> opens App Settings so the person can inspect/revoke.
     * - Runtime [PermissionStatus.PermanentlyDenied] ("Off") -> opens App Settings.
     * - Runtime [PermissionStatus.Denied] ("Off") -> requests the runtime permission(s) via [appHost].
     */
    fun onChipClick(
        capability: Capability,
        permissions: Permissions,
        appHost: AppHost?,
    ) {
        val special = specialAccessFor(capability)
        if (special != null) {
            permissions.openSettings(special)
            return
        }
        val perms = runtimePermissionsFor(capability)
        if (perms.isEmpty()) return
        when (statusPeek(capability, permissions)) {
            PermissionStatus.Granted,
            PermissionStatus.PermanentlyDenied -> permissions.openAppSettings()
            PermissionStatus.Denied -> appHost?.requestPermissions(perms) { _ -> }
        }
    }

    /**
     * Handles a tap on the primary action of a `PhonePoolMissing` approval card (`RAVEN-R8.md` §6.2):
     * - If any missing capability is backed by a [SpecialAccess] page and still off, opens that
     *   system Settings page via [Permissions.openSettings].
     * - Else if any missing runtime capability is [PermissionStatus.PermanentlyDenied], opens App Settings.
     * - Otherwise requests every ungranted runtime permission across [missingCapabilities].
     */
    fun grantMissingOrOpenSettings(
        missingCapabilities: Collection<Capability>,
        permissions: Permissions,
        appHost: AppHost?,
    ) {
        val missingSpecial =
            missingCapabilities
                .mapNotNull { cap ->
                    specialAccessFor(cap)?.takeIf { !permissions.special(it).peek() }
                }
                .firstOrNull()
        if (missingSpecial != null) {
            permissions.openSettings(missingSpecial)
            return
        }
        val runtimeCaps = missingCapabilities.filter { runtimePermissionsFor(it).isNotEmpty() }
        if (runtimeCaps.isEmpty()) return
        val anyPermanentlyDenied =
            runtimeCaps.any { statusPeek(it, permissions) == PermissionStatus.PermanentlyDenied }
        if (anyPermanentlyDenied) {
            permissions.openAppSettings()
            return
        }
        val toRequest =
            runtimeCaps
                .filter { statusPeek(it, permissions) != PermissionStatus.Granted }
                .flatMap(::runtimePermissionsFor)
                .distinct()
        if (toRequest.isNotEmpty()) {
            appHost?.requestPermissions(toRequest) { _ -> }
        }
    }

    private fun combineStatuses(statuses: List<PermissionStatus>): PermissionStatus =
        when {
            statuses.any { it == PermissionStatus.Granted } -> PermissionStatus.Granted
            statuses.any { it == PermissionStatus.PermanentlyDenied } ->
                PermissionStatus.PermanentlyDenied
            else -> PermissionStatus.Denied
        }
}
