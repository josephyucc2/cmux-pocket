package app.cmuxpocket.update

import java.io.File
import java.security.MessageDigest
import java.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.*
import org.junit.Test

class UpdateTest {
    private val hour = AUTO_CHECK_INTERVAL_MS

    @Test fun versionComparison() {
        assertTrue(isNewer(11, 10)); assertFalse(isNewer(10, 10)); assertFalse(isNewer(9, 10))
    }

    @Test fun throttle() {
        assertTrue(shouldAutoCheck(0, 5_000))
        assertFalse(shouldAutoCheck(1_000, 1_000 + hour - 1))
        assertTrue(shouldAutoCheck(1_000, 1_000 + hour))
        assertTrue(shouldAutoCheck(1_000, 1_001, manual = true))
    }

    @Test fun resume() {
        assertEquals(0L, resumeOffset(0, 100)); assertEquals(40L, resumeOffset(40, 100))
        assertEquals(100L, resumeOffset(100, 100)); assertEquals(0L, resumeOffset(101, 100))
    }

    private val payload = ByteArray(2_500_000) { (it % 251).toByte() }
    private fun hex(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    private fun rig(sha: String, dir: File, installed: MutableList<File>, ref: Array<UpdateManager?>): UpdateInfo {
        val info = UpdateInfo(11, "1.1", sha, payload.size.toLong(), "", "app.apk")
        val rpc: suspend (String, JsonObject, Long) -> JsonElement = { m, p, _ ->
            assertEquals("update.download", m)
            val off = p["offset"]!!.jsonPrimitive.content.toInt()
            val len = p["length"]!!.jsonPrimitive.content.toInt()
            val end = minOf(payload.size, off + len)
            buildJsonObject {
                put("file", "app.apk"); put("size", payload.size.toLong()); put("offset", off.toLong())
                put("data_base64", Base64.getEncoder().encodeToString(payload.copyOfRange(off, end)))
            }
        }
        val mgr = UpdateManager(CoroutineScope(Dispatchers.Unconfined), rpc, Dispatchers.Unconfined)
        mgr.env = UpdateEnv(dir, 10, { 0 }, {}, { true }, {}, { installed += it })
        ref[0] = mgr
        return info
    }

    @Test fun shaMismatchDoesNotInstallAndDeletesFile() = runBlocking {
        val dir = createTempDir(); val installed = mutableListOf<File>(); val ref = arrayOfNulls<UpdateManager>(1)
        val info = rig("0".repeat(64), dir, installed, ref)
        ref[0]!!.downloadAndInstall(info)
        assertTrue(installed.isEmpty())
        assertTrue(ref[0]!!.state.value is UpdateState.Failed)
        assertEquals(0, dir.listFiles()!!.size)
    }

    @Test fun shaMatchInstalls() = runBlocking {
        val dir = createTempDir(); val installed = mutableListOf<File>(); val ref = arrayOfNulls<UpdateManager>(1)
        val info = rig(hex(payload), dir, installed, ref)
        ref[0]!!.downloadAndInstall(info)
        assertEquals(1, installed.size)
        assertArrayEquals(payload, installed[0].readBytes())
    }

    @Test fun resumesFromPartialFile() = runBlocking {
        val dir = createTempDir(); val installed = mutableListOf<File>(); val ref = arrayOfNulls<UpdateManager>(1)
        val info = rig(hex(payload), dir, installed, ref)
        File(dir, "app.apk.part").writeBytes(payload.copyOf(1_200_000))
        ref[0]!!.downloadAndInstall(info)
        assertEquals(1, installed.size)
        assertArrayEquals(payload, installed[0].readBytes())
    }

    @Test fun checkParsesAndIgnoresOlder() = runBlocking {
        fun mgr(r: JsonElement, now: Long = 1L): UpdateManager {
            val m = UpdateManager(CoroutineScope(Dispatchers.Unconfined), { _, _, _ -> r }, Dispatchers.Unconfined)
            m.env = UpdateEnv(createTempDir(), 10, { 0 }, {}, { true }, {}, {}, { now })
            return m
        }
        val newer = buildJsonObject { put("versionCode", 11L); put("versionName", "1.1"); put("sha256", "ab"); put("size", 5L); put("notes", ""); put("file", "a.apk") }
        val m1 = mgr(newer); m1.check(true); assertTrue(m1.state.value is UpdateState.Available)
        val m2 = mgr(JsonNull); m2.check(true); assertEquals(UpdateState.UpToDate, m2.state.value)
        val older = buildJsonObject { put("versionCode", 10L); put("versionName", "1.0"); put("sha256", "ab"); put("size", 5L); put("notes", ""); put("file", "a.apk") }
        val m3 = mgr(older); m3.check(true); assertEquals(UpdateState.UpToDate, m3.state.value)
    }
}
