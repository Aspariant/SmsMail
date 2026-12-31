package app.smsmail

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.concurrent.TimeUnit

class RootSetupTest {

    /** A privileged app asking for a permission missing from its allowlist can stop a phone from starting. */
    @Test fun allowlistCoversEveryPrivilegedPermissionInTheManifest() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val asked = Regex("""<uses-permission\s+android:name="([^"]+)"\s+tools:ignore="ProtectedPermissions"""")
            .findAll(manifest).map { it.groupValues[1] }.toSet()
        assertEquals(asked, RootSetup.PRIVILEGED.toSet())
        val xml = RootSetup.allowlistXml("app.smsmail")
        RootSetup.PRIVILEGED.forEach { assertTrue(it, xml.contains("<permission name=\"$it\"/>")) }
    }

    /** Runs a script with the root check taken out, in a folder that stands in for /data/adb/modules. */
    private fun sh(script: String): String {
        val p = ProcessBuilder("sh").redirectErrorStream(true).start()
        val body = script.lines().filterNot { it.startsWith("case \"\$(id)\"") }.joinToString("\n")
        p.outputStream.use { it.write(body.toByteArray()) }
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor(10, TimeUnit.SECONDS)
        return out
    }

    private fun withModules(test: (modules: File, apk: File) -> Unit) {
        val dir = File.createTempFile("smsmail", "root").apply { delete(); mkdirs() }
        try {
            // Android puts apps in folders with names like this one.
            val apk = File(dir, "app~~x==/it's base.apk").apply { parentFile!!.mkdirs(); writeText("the app") }
            test(File(dir, "modules").apply { mkdirs() }, apk)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun installsACompleteModule() = withModules { modules, apk ->
        val m = File(modules, "smsmail")
        // Twice: installing over an old copy must work too, and clear its "off" marks.
        repeat(2) {
            assertTrue(sh(RootSetup.installScript(apk.path, "app.smsmail", 2, modules.path)).contains("SMSMAIL_DONE"))
            assertEquals("the app", File(m, "system/priv-app/SmsMail/SmsMail.apk").readText())
            assertEquals(RootSetup.allowlistXml("app.smsmail"), // echo ends it with the same newline
                File(m, "system/etc/permissions/privapp-permissions-smsmail.xml").readText())
            assertTrue(File(m, "module.prop").readText().startsWith("id=smsmail\n"))
            assertFalse(File(m, "disable").exists())
            File(m, "disable").writeText("")
        }
        assertFalse(File(modules.parentFile, "smsmail.apk.tmp").exists())
    }

    @Test fun failedCopyLeavesNoModule() = withModules { modules, _ ->
        val out = sh(RootSetup.installScript("/nonexistent.apk", "app.smsmail", 2, modules.path))
        assertFalse(out, out.contains("SMSMAIL_DONE"))
        assertFalse(File(modules, "smsmail").exists())
    }

    /** What Android 6's shell did with here-documents: files came out empty, and the script went on. */
    @Test fun incompleteFilesNeverBecomeAModule() = withModules { modules, apk ->
        val script = RootSetup.installScript(apk.path, "app.smsmail", 2, modules.path)
        assertFalse(script.contains("<<"))
        val out = sh("echo() { case \"\$1\" in *privapp*) command echo;; *) command echo \"\$1\";; esac; }\n$script")
        assertTrue(out, out.contains("failed: check allowlist"))
        assertFalse(out, out.contains("SMSMAIL_DONE"))
        assertFalse(File(modules, "smsmail").exists())
    }

    @Test fun moduleTurnsItselfOffAfterAStartThatDidNotFinish() = withModules { modules, apk ->
        sh(RootSetup.installScript(apk.path, "app.smsmail", 2, modules.path))
        val m = File(modules, "smsmail")
        val early = File(m, "post-fs-data.sh").path
        sh("sh '$early'")
        assertTrue(File(m, "starting").exists())
        assertFalse(File(m, "disable").exists())
        sh("sh '$early'") // started again without service.sh having seen the phone come up
        assertTrue(File(m, "disable").exists())
        assertTrue(File(m, "skip_mount").exists())
    }

    @Test fun removes() = withModules { modules, apk ->
        assertTrue(sh(RootSetup.removeScript(modules.path)).contains("SMSMAIL_DONE")) // nothing there: fine
        sh(RootSetup.installScript(apk.path, "app.smsmail", 2, modules.path))
        assertTrue(sh(RootSetup.removeScript(modules.path)).contains("SMSMAIL_DONE"))
        assertTrue(File(modules, "smsmail/remove").exists())
    }

    @Test fun picksTheRouteForThePhone() {
        val r = RootAudio.Route.values().associateBy { it.name }
        fun routes(vararg names: String) = names.map { r.getValue(it) }
        val off = "g_call_forwarding_enable=false"
        assertEquals(routes("MEDIATEK", "LISTEN_ONLY"), RootAudio.routesFor("mt6735", false, false, ""))
        assertEquals(routes("ANDROID", "MEDIATEK", "TELEPHONY", "LISTEN_ONLY"), RootAudio.routesFor("mt6877", true, true, ""))
        assertEquals(routes("SAMSUNG", "LISTEN_ONLY"), RootAudio.routesFor("s5e8835", false, false, off))
        assertEquals(routes("ANDROID", "TELEPHONY", "SAMSUNG", "LISTEN_ONLY"), RootAudio.routesFor("s5e8835", true, true, off))
        assertEquals(routes("BROADCOM", "LISTEN_ONLY"), RootAudio.routesFor("capri", false, false, "", rootPipe = true))
        assertEquals(routes("LISTEN_ONLY"), RootAudio.routesFor("capri", false, false, ""))
        // Drivers answer an unknown setting with nothing, or repeat its name.
        assertEquals(routes("LISTEN_ONLY"), RootAudio.routesFor("s5e8835", false, false, "g_call_forwarding_enable="))
    }
}
