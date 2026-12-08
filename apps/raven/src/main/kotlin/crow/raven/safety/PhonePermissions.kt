package crow.raven.safety

import crow.agent.Capability
import crow.runtime.AppHost
import crow.runtime.PermissionStatus
import crow.system.Permissions

/**
 * Pure-JVM mapping between OS-backed runtime-permission [Capability] values and Android runtime
 * permission names (`RAVEN-R8.md` §6.2).
 *
 * Kept free of `android.*` imports so status derivation and request-list rules run in fast JVM
 * tests as well as UI screens.
 */
internal object PhonePermissions {
    const val ACCESS_COARSE_LOCATION: String = "android.permission.ACCESS_COARSE_LOCATION"
    const val ACCESS_FINE_LOCATION: String = "android.permission.ACCESS_FINE_LOCATION"
    const val READ_CONTACTS: String = "android.permission.READ_CONTACTS"
    const val READ_CALENDAR: String = "android.permission.READ_CALENDAR"

    /**
     * OS-backed capabilities shown as chips in the "Phone permissions" card on
     * `PermissionsMatrixScreen` (`RAVEN-R8.md` §6.2). Notifications and Assistant chips join with
     * R8b3 and R8c2.
     */
    val CHIP_CAPABILITIES: List<Capability> =
        listOf(
            Capability.Location,
            Capability.Contacts,
            Capability.Calendar,
        )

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
        val perms = runtimePermissionsFor(capability)
        if (perms.isEmpty()) return PermissionStatus.Granted
        return combineStatuses(perms.map { permissions.status(it).value })
    }

    /** Untracked snapshot of [PermissionStatus] for [capability] read from [permissions]. */
    fun statusPeek(capability: Capability, permissions: Permissions): PermissionStatus {
        val perms = runtimePermissionsFor(capability)
        if (perms.isEmpty()) return PermissionStatus.Granted
        return combineStatuses(perms.map { permissions.status(it).peek() })
    }

    /**
     * Handles a tap on one Phone permissions chip (`RAVEN-R8.md` §6.2):
     * - [PermissionStatus.Granted] ("On") -> opens App Settings so the person can inspect/revoke.
     * - [PermissionStatus.PermanentlyDenied] ("Off") -> opens App Settings.
     * - [PermissionStatus.Denied] ("Off") -> requests the runtime permission(s) via [appHost].
     */
    fun onChipClick(
        capability: Capability,
        permissions: Permissions,
        appHost: AppHost?,
    ) {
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
     * if any missing runtime capability is [PermissionStatus.PermanentlyDenied], opens App Settings;
     * otherwise requests every ungranted runtime permission across [missingCapabilities].
     */
    fun grantMissingOrOpenSettings(
        missingCapabilities: Collection<Capability>,
        permissions: Permissions,
        appHost: AppHost?,
    ) {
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
