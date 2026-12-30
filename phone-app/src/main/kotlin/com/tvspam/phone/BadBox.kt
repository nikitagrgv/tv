package com.tvspam.phone

/**
 * BadBox proxy-malware scan & cleanup, driven over adb from the phone.
 * Same approach that worked by hand on the H713 projector: the components live in
 * read-only /system so they can't be deleted without a reflash, but disabling +
 * clearing them (as the shell user, no root needed) neutralizes them and survives
 * reboot. yiyou is only ever DISABLED, never fully uninstalled: a full uninstall
 * trips an anti-tamper check that breaks the Settings app.
 */
object BadBox {

    /** Indicators of compromise to report on. */
    val IOC = listOf(
        "com.android.umanalytics.yiyou",
        "com.android.umanalytics.kege",
        "com.android.sysapp",
        "com.cloudmedia.testapk",
        "com.google.adtest",
        "com.fotas.wanapp",
    )

    /** System apps (UID 1000): disable for user 0 + clear data. */
    private val DISABLE = listOf(
        "com.android.umanalytics.yiyou",
        "com.android.umanalytics.kege",
        "com.android.sysapp",
        "com.cloudmedia.testapk",
    )

    /** Loader / planted apps in /data: full uninstall. */
    private val UNINSTALL = listOf(
        "com.google.adtest",
        "com.fotas.wanapp",
        "com.disney.disneyplus",
    )

    enum class Status { ACTIVE, DISABLED, ABSENT }

    data class Report(
        val model: String,
        val spoof: Boolean,
        val items: List<Pair<String, Status>>,
        val verdict: String,
    )

    suspend fun scan(tv: TvClient): Report {
        val all = tv.run("pm list packages")
        val disabled = tv.run("pm list packages -d")
        val model = tv.run("getprop ro.product.model").trim()

        val items = IOC.map { pkg ->
            val st = when {
                !all.contains("package:$pkg") -> Status.ABSENT
                disabled.contains("package:$pkg") -> Status.DISABLED
                else -> Status.ACTIVE
            }
            pkg to st
        }

        val anyActive = items.any { it.second == Status.ACTIVE }
        val anyDisabled = items.any { it.second == Status.DISABLED }
        val spoof = model.equals("ADT-3", ignoreCase = true)
        val verdict = when {
            anyActive -> "BADBOX ACTIVE"
            anyDisabled -> "present but DISABLED (neutralized)"
            else -> "clean — no known indicators"
        }
        return Report(model, spoof, items, verdict)
    }

    /** Neutralize everything found; returns a human-readable action log. */
    suspend fun clean(tv: TvClient): String {
        val sb = StringBuilder()
        val all = tv.run("pm list packages")
        val disabled = tv.run("pm list packages -d")

        for (pkg in DISABLE) {
            if (!all.contains("package:$pkg")) continue
            if (disabled.contains("package:$pkg")) {
                sb.append("• $pkg already disabled\n")
                continue
            }
            tv.run("am force-stop $pkg")
            tv.run("pm disable-user --user 0 $pkg")
            tv.run("pm clear $pkg")
            sb.append("• disabled + cleared $pkg\n")
        }
        for (pkg in UNINSTALL) {
            if (!all.contains("package:$pkg")) continue
            val r = tv.run("pm uninstall $pkg").trim()
            sb.append("• uninstalled $pkg ($r)\n")
        }
        if (sb.isEmpty()) sb.append("nothing to neutralize\n")
        return sb.toString()
    }
}
