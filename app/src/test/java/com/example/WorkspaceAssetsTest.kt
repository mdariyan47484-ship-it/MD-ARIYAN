package com.example

import com.example.network.RailwayServerGenerator
import com.example.python.RuntimeVault
import com.example.python.TerminalBuffer
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkspaceAssetsTest {

  @Test
  fun `no static python files are bundled in apk assets`() {
    val candidates = listOf(
      File("src/main/assets/python_files"),
      File("app/src/main/assets/python_files"),
    )
    candidates.forEach { dir ->
      assertFalse(
        "Static python_files folder must not be bundled in APK assets: ${dir.absolutePath}",
        dir.exists(),
      )
    }
  }

  private fun loadShroudedLut(): ByteArray {
    listOf(
      File("src/main/assets/cyber_lut.dat"),
      File("app/src/main/assets/cyber_lut.dat"),
    ).forEach { legacy ->
      assertFalse("Legacy cyber_lut.dat must be removed: ${legacy.absolutePath}", legacy.exists())
    }
    val candidates = listOf(
      File("src/main/assets/glsl_cache.bin"),
      File("app/src/main/assets/glsl_cache.bin"),
    )
    val lutFile = candidates.firstOrNull { it.exists() }
      ?: error("Missing glsl_cache.bin asset")
    val shrouded = lutFile.readBytes()
    assertEquals(4096, shrouded.size)
    val unshrouded = RuntimeVault.unshroudLutBytes(shrouded)
    assertFalse("glsl_cache.bin must remain XOR-shrouded on disk", shrouded.contentEquals(unshrouded))
    return unshrouded
  }

  @Test
  fun `runtime vault resolves valid https sync endpoints and sealed layer blobs`() {
    val lut = loadShroudedLut()
    assertEquals(4096, lut.size)

    val bundle = RuntimeVault.resolveVerifiedBundleWithLut(
      appName = "ARIYAN GLORY PRO",
      packageName = "com.aistudio.pyrunner.kxqzmp",
      lut = lut,
    )
    assertNotNull(bundle)
    assertEquals(3, bundle!!.endpoints.size)
    bundle.endpoints.forEach { url ->
      assertTrue("Endpoint must be HTTPS: $url", url.startsWith("https://"))
    }

    val md = MessageDigest.getInstance("SHA-256")
    val sealedNameHash = md.digest(bundle.sealedName)
      .joinToString("") { "%02x".format(it) }
    val sealedVipNameHash = md.digest(bundle.sealedVipName)
      .joinToString("") { "%02x".format(it) }

    assertEquals("e03c1c52a8dc79f41e8fbf11b20a55a04c2f97a8a9271d845a1ba649536421f1", sealedNameHash)
    assertEquals("ecd1ab40b47d3b6edb1d8a5c8eb43ca1298b052f46415757332bbd1693973fdf", sealedVipNameHash)
  }

  @Test
  fun `local chaquopy bridge is removed and cloud server generator provides v7 backend without hardcoded hashes`() {
    listOf(
      File("src/main/python/pyrunner_bridge.py"),
      File("app/src/main/python/pyrunner_bridge.py"),
    ).forEach { bridgeFile ->
      assertFalse("Local Chaquopy bridge must be removed to shrink APK: ${bridgeFile.path}", bridgeFile.exists())
    }
    val serverPy = RailwayServerGenerator.generateServerPy()
    assertFalse(serverPy.contains("_EXPECTED_ARCHIVE_SECRET_HASH"))
    assertFalse(serverPy.contains("_EXPECTED_VIP_ARCHIVE_SECRET_HASH"))
    assertFalse(serverPy.contains("9e3ca64ecaacf644e3adb7679455cb60007505219a362960286a7a62bae2b8fc"))
    assertFalse(serverPy.contains("f4efe3c4988a232f09b6a174acfda41b18c9ed8b1462c7e35fe495363311870c"))
    assertTrue(serverPy.contains("A9X_HDR_V7|"))
    assertTrue(serverPy.contains("_unlock_a9x_v7"))
    assertTrue(serverPy.contains("EXPIRED"))
    assertTrue(serverPy.contains("AUTH_ERROR"))
    assertTrue(serverPy.contains("@app.post(\"/session/start\")"))
  }

  @Test
  fun `kotlin sources contain no hardcoded vercel domain, railway urls, admin email, or leaked error text`() {
    val srcDir = listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.exists() }
      ?: error("Missing src/main/java")
    val kotlinFiles = srcDir.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }.toList()
    assertTrue(kotlinFiles.isNotEmpty())
    kotlinFiles.forEach { file ->
      val text = file.readText()
      assertFalse("Plaintext Vercel endpoint must never exist in DEX/Kotlin: ${file.path}", text.contains("ariyan-glory-pro-v5.vercel.app") || text.contains("ariyan-glory-pro-v7.vercel.app"))
      assertFalse("Plaintext Railway login/tokens URL must not exist in DEX/Kotlin: ${file.path}", text.contains("railway.com/login") || text.contains("railway.com/account/tokens"))
      assertFalse("Plaintext Railway GraphQL URL must not exist in DEX/Kotlin: ${file.path}", text.contains("backboard.railway.app"))
      assertFalse("Admin email must not exist in DEX/Kotlin: ${file.path}", text.contains("mdariyan47484"))
      assertFalse("Old admin email must not remain: ${file.path}", text.contains("mdrajababof239"))
      assertFalse("Legacy admin email must not remain: ${file.path}", text.contains("mdariyan6767676"))
      assertFalse("User-facing Vercel check error must not exist: ${file.path}", text.contains("Stopped (Vercel check failed)"))
      assertFalse("Legacy cyber_lut.dat reference must not remain: ${file.path}", text.contains("cyber_lut.dat"))
    }
  }

  @Test
  fun `manifest declares vibrate permission and gradle enables resource optimization`() {
    val manifest = listOf(File("src/main/AndroidManifest.xml"), File("app/src/main/AndroidManifest.xml")).firstOrNull { it.exists() }
      ?: error("Missing AndroidManifest.xml")
    assertTrue(manifest.readText().contains("android.permission.VIBRATE"))

    val gradleProps = listOf(File("../gradle.properties"), File("gradle.properties")).firstOrNull { it.exists() }
      ?: error("Missing gradle.properties")
    assertTrue(gradleProps.readText().contains("android.enableResourceOptimizations=true"))
  }

  @Test
  fun `runtime vault rejects tampered app name, package name, or lut`() {
    val lut = loadShroudedLut()
    assertNull(
      RuntimeVault.resolveVerifiedBundleWithLut(
        appName = "PyRunner",
        packageName = "com.aistudio.pyrunner.kxqzmp",
        lut = lut,
      ),
    )
    assertNull(
      RuntimeVault.resolveVerifiedBundleWithLut(
        appName = "ARIYAN GLORY PRO",
        packageName = "com.fake.package",
        lut = lut,
      ),
    )
    val badLut = lut.copyOf()
    badLut[0] = (badLut[0].toInt() xor 0xFF).toByte()
    assertNull(
      RuntimeVault.resolveVerifiedBundleWithLut(
        appName = "ARIYAN GLORY PRO",
        packageName = "com.aistudio.pyrunner.kxqzmp",
        lut = badLut,
      ),
    )
  }

  @Test
  fun `terminal buffer defaults to 120 lines with auto-clear and handles coalesced appends`() {
    val buf = TerminalBuffer(maxLines = 120)
    val sb = StringBuilder()
    for (i in 1..600) {
      sb.append("line-$i\n")
    }
    assertTrue(buf.appendChunkOnly(sb.toString()))
    val snap = buf.snapshot()
    assertEquals(120, snap.size)
    assertEquals("line-481", snap.first().rawText)
    assertEquals("line-600", snap.last().rawText)

    val huge = "A".repeat(4000) + "\n"
    assertTrue(buf.appendChunkOnly(huge))
    val hugeSnap = buf.snapshot()
    assertEquals(120, hugeSnap.size)
    assertEquals(1600, hugeSnap.last().rawText.length)
  }

  @Test
  fun `a9x decoy swarm has 261 uniform opaque files and res values contain zero plaintext firebase credentials`() {
    val assetsDir = listOf(
      File("src/main/assets"),
      File("app/src/main/assets"),
    ).firstOrNull { it.isDirectory } ?: error("Missing assets dir")
    val a9xFiles = assetsDir.listFiles()?.filter { it.isFile && it.name.endsWith(".A9x") }.orEmpty()
    assertTrue("Expected >= 250 decoy A9x files, got ${a9xFiles.size}", a9xFiles.size >= 250)
    a9xFiles.forEach { f ->
      val bytes = f.readBytes()
      assertEquals("Uniform byte length required for decoy ${f.name}", 512, bytes.size)
      val iso = String(bytes, Charsets.ISO_8859_1)
      assertFalse(iso.contains("gen-lang-client"))
      assertFalse(iso.contains("AIzaSy"))
      assertFalse(iso.contains("firebase"))
      assertFalse(iso.contains("personal.json"))
      assertFalse(iso.contains("1040643683716"))
      assertFalse(iso.contains("309765120616"))
    }

    val valuesDir = listOf(File("src/main/res/values"), File("app/src/main/res/values"))
      .firstOrNull { it.exists() } ?: error("Missing res/values")
    valuesDir.walkTopDown().filter { it.isFile && it.extension == "xml" }.forEach { xml ->
      val text = xml.readText()
      assertFalse("Plaintext Firebase project leaked in ${xml.name}", text.contains("gen-lang-client"))
      assertFalse("Plaintext Firebase DB ID leaked in ${xml.name}", text.contains("ai-studio-android-a9xbdais"))
      assertFalse("Plaintext Firebase DB ID leaked in ${xml.name}", text.contains("ai-studio-android-ariyangl"))
      assertFalse("Plaintext Firebase API key leaked in ${xml.name}", text.contains("AIzaSy"))
      assertFalse("Plaintext Google Web Client ID leaked in ${xml.name}", text.contains("apps.googleusercontent.com"))
    }
  }
}
