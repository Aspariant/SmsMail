package app.smsmail

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.util.Log
import java.io.IOException

/**
 * Makes SmsMail a privileged system app on a rooted SIM phone, which Android
 * requires before an app may use a call's audio (RootAudio).
 *
 * It writes a small module for Magisk (KernelSU and APatch use the same folder)
 * that shows Android a copy of this app in /system/priv-app from the next
 * restart. The system partition itself is never changed, and removing the
 * module undoes everything. Root is only used while setting up or removing.
 */
object RootSetup {
    /**
     * Every privileged permission in AndroidManifest.xml. They must all be here:
     * many phones refuse to start if a privileged app asks for one that its
     * allowlist doesn't name (RootSetupTest checks this).
     */
    val PRIVILEGED = listOf(
        "android.permission.CAPTURE_AUDIO_OUTPUT",
        "android.permission.CALL_AUDIO_INTERCEPTION",
        "android.permission.MODIFY_PHONE_STATE",
    )

    enum class State {
        OFF,
        /** Installed; takes effect at the next restart. */
        RESTART_TO_FINISH,
        /** Installed and restarted, but Android didn't grant the permissions. */
        NO_EFFECT,
        ON,
        /** Removed; still active until the next restart. */
        RESTART_TO_REMOVE,
    }

    private const val PREFS = "root_setup"
    private const val MODULES = "/data/adb/modules"
    private const val DONE = "SMSMAIL_DONE"
    private const val NO_ROOT = "SMSMAIL_NO_ROOT"
    private const val NO_MODULES = "SMSMAIL_NO_MODULES"

    fun state(ctx: Context): State {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val booted = System.currentTimeMillis() - SystemClock.elapsedRealtime()
        val on = Compat.hasPermission(ctx, "android.permission.CAPTURE_AUDIO_OUTPUT") &&
            Compat.hasPermission(ctx, "android.permission.MODIFY_PHONE_STATE")
        val installed = prefs.getLong("installed", 0L)
        return when {
            on -> if (prefs.getLong("removed", 0L) > booted) State.RESTART_TO_REMOVE else State.ON
            installed == 0L -> State.OFF
            installed > booted -> State.RESTART_TO_FINISH
            else -> State.NO_EFFECT
        }
    }

    /** Installs the module. Blocks (the root app may ask the user); returns null or what went wrong. */
    fun install(ctx: Context): String? {
        val err = run(installScript(ctx.applicationInfo.sourceDir, ctx.packageName, versionCode(ctx), MODULES))
        if (err == null) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong("installed", System.currentTimeMillis()).remove("removed").apply()
        }
        return err
    }

    /** Marks the module for removal at the next restart. */
    fun remove(ctx: Context): String? {
        val err = run(removeScript(MODULES))
        if (err == null) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong("removed", System.currentTimeMillis()).remove("installed").apply()
        }
        return err
    }

    fun restartPhone(): String? = run("$ROOT_CHECK\necho $DONE\nsync\nsvc power reboot </dev/null || reboot\n")

    private const val ROOT_CHECK = "case \"\$(id)\" in *uid=0*) ;; *) echo $NO_ROOT; exit 1;; esac"

    fun allowlistXml(pkg: String): String = buildString {
        append("<?xml version=\"1.0\" encoding=\"utf-8\"?>\n<permissions>\n")
        append("    <privapp-permissions package=\"$pkg\">\n")
        PRIVILEGED.forEach { append("        <permission name=\"$it\"/>\n") }
        append("    </privapp-permissions>\n</permissions>\n")
    }

    // In these scripts $ is written as ${'$'} where the phone's shell, not Kotlin, must expand it.

    /**
     * Turns the module off if the phone didn't finish its last start with it on.
     * Runs early in every start; SERVICE runs once the phone is up.
     */
    private val POST_FS_DATA = """
#!/system/bin/sh
MODDIR=${'$'}{0%/*}
if [ -f "${'$'}MODDIR/starting" ]; then
    rm -f "${'$'}MODDIR/starting"
    echo > "${'$'}MODDIR/skip_mount"
    echo > "${'$'}MODDIR/disable"
else
    echo > "${'$'}MODDIR/starting"
fi
""".trim()

    private val SERVICE = """
#!/system/bin/sh
MODDIR=${'$'}{0%/*}
while [ "${'$'}(getprop sys.boot_completed)" != "1" ]; do sleep 2; done
rm -f "${'$'}MODDIR/starting"
""".trim()

    private fun moduleProp(version: Int) = """
id=smsmail
name=SmsMail call audio
version=$version
versionCode=$version
author=SmsMail
description=Makes SmsMail a system app so it can carry phone calls to your other phone.
""".trim()

    fun installScript(apk: String, pkg: String, version: Int, modules: String): String {
        val m = "$modules/smsmail"
        val allowlist = "$m/system/etc/permissions/privapp-permissions-smsmail.xml"
        // No here-documents (<<EOF): Android 6's shell needs a temporary file for them that it
        // often can't create, and then writes an empty file and carries on.
        fun put(path: String, text: String) = "echo ${quote(text)} > $path || fail \"write files\""
        return """
$ROOT_CHECK
[ -d $modules ] || { echo $NO_MODULES; exit 1; }
# Copied out first: the app may be running from the module that is being replaced.
TMP=$modules/../smsmail.apk.tmp
cat ${quote(apk)} > ${'$'}TMP && [ -s ${'$'}TMP ] || { rm -f ${'$'}TMP; echo "failed: copy app"; exit 1; }
# A half-written module must never be there when the phone starts.
fail() { rm -rf $m; rm -f ${'$'}TMP; echo "failed: ${'$'}1"; exit 1; }
rm -rf $m
mkdir -p $m/system/priv-app/SmsMail $m/system/etc/permissions || fail "create module"
echo > $m/disable || fail "create module"
mv ${'$'}TMP $m/system/priv-app/SmsMail/SmsMail.apk || fail "place app"
${put(allowlist, allowlistXml(pkg).trim())}
${put("$m/module.prop", moduleProp(version))}
${put("$m/post-fs-data.sh", POST_FS_DATA)}
${put("$m/service.sh", SERVICE)}
for d in $m $m/system $m/system/priv-app $m/system/priv-app/SmsMail $m/system/etc $m/system/etc/permissions; do
    chmod 755 ${'$'}d || fail "permissions"
done
chmod 644 $m/module.prop $m/system/priv-app/SmsMail/SmsMail.apk $allowlist || fail "permissions"
chmod 755 $m/post-fs-data.sh $m/service.sh || fail "permissions"
chcon -R u:object_r:system_file:s0 $m/system 2>/dev/null
# Without a complete allowlist many phones don't start, so look at what was really written.
for p in ${PRIVILEGED.joinToString(" ")} "</permissions>"; do
    grep "${'$'}p" $allowlist >/dev/null || fail "check allowlist"
done
grep "id=smsmail" $m/module.prop >/dev/null || fail "check module"
grep "skip_mount" $m/post-fs-data.sh >/dev/null || fail "check module"
grep "boot_completed" $m/service.sh >/dev/null || fail "check module"
[ -s $m/system/priv-app/SmsMail/SmsMail.apk ] || fail "check app"
sync
rm -f $m/disable
echo $DONE
""".trimStart()
    }

    fun removeScript(modules: String): String = """
$ROOT_CHECK
[ ! -d $modules/smsmail ] || echo > $modules/smsmail/remove || exit 1
echo $DONE
""".trimStart()

    private fun quote(s: String) = "'" + s.replace("'", "'\\''") + "'"

    private fun versionCode(ctx: Context): Int = try {
        @Suppress("DEPRECATION")
        ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionCode
    } catch (_: Exception) { 1 }

    /** Runs [script] in a root shell; null if it got to the end. */
    @SuppressLint("NewApi")
    private fun run(script: String): String? {
        val p = try {
            ProcessBuilder("su").redirectErrorStream(true).start()
        } catch (_: IOException) {
            return "This phone isn't rooted, or the root app doesn't let SmsMail use root"
        }
        val out = StringBuffer()
        val reader = Thread {
            try { p.inputStream.bufferedReader().forEachLine { out.append(it).append('\n') } } catch (_: IOException) { }
        }.apply { isDaemon = true; start() }
        try {
            p.outputStream.use { it.write((script + "\nexit\n").toByteArray()) }
        } catch (_: IOException) {
            // Refused: su closed the pipe. The output says so below.
        }
        // Long enough to answer the root app's question on screen.
        reader.join(90_000)
        val stuck = reader.isAlive
        p.destroy()
        val text = out.toString()
        Log.i(CallBridge.TAG, "root setup (Android ${Build.VERSION.SDK_INT}): ${text.trim()}")
        return when {
            text.contains(DONE) -> null
            text.contains(NO_MODULES) -> "This needs Magisk, KernelSU or APatch: no modules folder found"
            stuck -> "The root app didn't answer. Unlock the phone and try again"
            text.contains("failed: ") -> "Root setup " + text.substringAfter("failed: ").substringBefore('\n').let { "stopped at: $it" }
            else -> "Root was refused. Allow SmsMail in your root app (Magisk → Superuser) and try again"
        }
    }
}
