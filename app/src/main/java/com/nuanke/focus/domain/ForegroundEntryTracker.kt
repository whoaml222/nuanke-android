package com.nuanke.focus.domain

data class ForegroundEntry(
    val previousPackage: String?,
    val packageName: String,
)

/** A single reminder per real visit, independent of polling rate or activity changes. */
class ForegroundEntryTracker(private val ignoredPackages: Set<String>) {
    private var activePackage: String? = null
    private var blockedPackageForEntry: String? = null

    fun observe(packageName: String): ForegroundEntry? {
        if (packageName in ignoredPackages || packageName == activePackage) return null
        val entry = ForegroundEntry(activePackage, packageName)
        activePackage = packageName
        blockedPackageForEntry = null
        return entry
    }

    fun markBlocked(packageName: String): Boolean {
        if (packageName != activePackage || blockedPackageForEntry == packageName) return false
        blockedPackageForEntry = packageName
        return true
    }

    fun isBlocked(packageName: String): Boolean = blockedPackageForEntry == packageName

    fun releaseBlock() { blockedPackageForEntry = null }

    fun reset() {
        activePackage = null
        blockedPackageForEntry = null
    }
}
