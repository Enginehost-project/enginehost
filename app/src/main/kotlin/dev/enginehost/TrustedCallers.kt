package dev.enginehost

import android.content.pm.PackageManager
import android.os.Build
import java.security.MessageDigest

/**
 * One identity check for Enginehost's launch contract and application-interface
 * broker. OniiDroid's normal APK changed package name; the explicitly supported
 * legacy build keeps the old name. Both still need the same pinned current APK
 * signer. A name alone, an older certificate in a signing lineage, or one
 * trusted signer among several is not sufficient.
 */
object TrustedCallers {
    const val DROIDTOP_PACKAGE = "com.oniimediaworks.oniidroid"
    const val LEGACY_DROIDTOP_PACKAGE = "dev.droidtop.app"
    private val packages = listOf(DROIDTOP_PACKAGE, LEGACY_DROIDTOP_PACKAGE)

    // The existing DroidTop release signing certificate, unchanged by the
    // package rename (also present on the published OniiDroid build 4809).
    internal const val DROIDTOP_CERT_SHA256 =
        "38b1ef4bc47fa8cd62ffcbb43fa85d7f450e9c2d4a8b690776d2218b23f0749f"

    internal fun trustedIdentity(packageName: String, signers: Set<String>): Boolean =
        packageName in packages && signers.isNotEmpty() && signers.all { it == DROIDTOP_CERT_SHA256 }

    /** Prefer the authentic current APK; accept the legacy APK on its own. */
    internal fun selectPackage(candidates: Collection<String>, signers: (String) -> Set<String>): String? =
        packages.firstOrNull { it in candidates && trustedIdentity(it, signers(it)) }

    fun preferredPackage(pm: PackageManager): String? =
        selectPackage(packages) { currentSigners(pm, it) }

    /** The actual Binder UID must own the authenticated package. */
    fun callerPackage(pm: PackageManager, uid: Int): String? = runCatching {
        selectPackage(pm.getPackagesForUid(uid).orEmpty().toList()) { currentSigners(pm, it) }
    }.getOrNull()

    fun isDroidtop(pm: PackageManager, packageName: String): Boolean =
        packageName in packages && trustedIdentity(packageName, currentSigners(pm, packageName))

    @Suppress("DEPRECATION")
    private fun currentSigners(pm: PackageManager, packageName: String): Set<String> = runCatching {
        val signatures = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            val info = pm.getPackageInfo(packageName, PackageManager.GET_SIGNING_CERTIFICATES).signingInfo
                ?: return@runCatching emptySet<String>()
            info.apkContentsSigners
        } else {
            pm.getPackageInfo(packageName, PackageManager.GET_SIGNATURES).signatures
        }
        signatures.orEmpty().map { signature ->
            MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).joinToString("") { "%02x".format(it) }
        }.toSet()
    }.getOrDefault(emptySet())
}
