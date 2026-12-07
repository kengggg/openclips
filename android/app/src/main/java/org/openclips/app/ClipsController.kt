package org.openclips.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.ContentValues
import android.content.Context
import android.provider.MediaStore
import org.json.JSONObject
import org.openclips.app.proto.C
import org.openclips.app.proto.Camera
import org.openclips.app.proto.CameraException
import org.openclips.app.proto.CameraState
import org.openclips.app.proto.Crypto
import org.openclips.app.proto.MomentInfo
import org.openclips.app.proto.P
import java.io.File
import java.io.IOException
import java.math.BigInteger
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Pairing, status and download jobs. Every public method blocks: run on a worker thread. */
@SuppressLint("MissingPermission")
class ClipsController(private val ctx: Context, private val say: (String) -> Unit) {
    private val prefs = ctx.getSharedPreferences("clips", Context.MODE_PRIVATE)

    val address: String? get() = prefs.getString("address", null)
    private val pairingKey: ByteArray? get() = prefs.getString("pairing_key", null)?.let(::unhex)
    val isPaired get() = address != null && pairingKey != null

    /** Pick up a pairing copied from the PC's openclips (files/pairing.json), once. */
    fun importPcPairing(): Boolean {
        val f = File(ctx.filesDir, "pairing.json")
        if (!f.exists()) return false
        return try {
            val cams = JSONObject(f.readText()).getJSONObject("cameras")
            val addr = cams.keys().next()
            val pk = cams.getJSONObject(addr).getString("pairing_key")
            prefs.edit().putString("address", addr.uppercase()).putString("pairing_key", pk).apply()
            say("Imported the camera pairing from your PC.")
            true
        } catch (e: Exception) {
            say("Couldn't read the PC pairing: ${e.message}"); false
        } finally { f.delete() }
    }

    private fun downloaded(): MutableSet<String> = prefs.getStringSet("downloaded", emptySet())!!.toMutableSet()
    private fun markDownloaded(m: MomentInfo) {
        val s = downloaded(); s.add("${m.sessionId}/${m.momentId}")
        prefs.edit().putStringSet("downloaded", s).apply()
    }

    // --- connecting -------------------------------------------------------------------------

    /** Connect + secure session, retrying the GATT connect like openclips' ConnectionManager. */
    private fun connect(): Camera {
        val addr = address ?: throw CameraException("not paired yet")
        var last: Exception? = null
        for (attempt in 1..4) {
            try {
                val t = BleTransport.connect(ctx, addr)
                val cam = Camera(t, pairingKey, 1)
                try {
                    cam.resume()
                    cam.timeSync()
                    cam.startKeepalive()
                    return cam
                } catch (e: Exception) { cam.close(); throw e }
            } catch (e: IOException) {
                last = e
                say("Connecting… (try $attempt of 4)")
                Thread.sleep(1500)
            }
        }
        throw CameraException("Couldn't reach the camera. Press its shutter button once to wake it, then try again. (${last?.message})")
    }

    fun status(): CameraState {
        say("Connecting to the camera…")
        val cam = connect()
        try { return cam.state } finally { cam.close() }
    }

    // --- pairing ----------------------------------------------------------------------------

    /** Scan for a camera in its post-reset setup window and pair with it. */
    fun pair() {
        say("Looking for a Clips in setup mode (alternating white lights)…")
        val addr = scanForSetupMode(150_000) ?: throw CameraException("No camera in setup mode found. Reset it (hold the pinhole 15 s) and try again.")
        say("Found it. Pairing…")
        val hostD = prefs.getString("host_d", null)?.let { BigInteger(it, 16) }
            ?: Crypto.generateHostPrivate().also { prefs.edit().putString("host_d", it.toString(16)).apply() }
        val t = BleTransport.connect(ctx, addr)
        val cam = Camera(t, null, 1)
        try {
            val (pk, _) = cam.pair(hostD, "Clips Android")
            cam.resume()
            prefs.edit().putString("address", addr).putString("pairing_key", hex(pk)).apply()
            cam.timeSync()
            cam.setActiveUser()
            cam.setUpdateRequired(false)
            say("Paired! The camera is ready.")
        } finally { cam.close() }
    }

    private fun scanForSetupMode(timeoutMs: Long): String? {
        val scanner = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter.bluetoothLeScanner
            ?: throw CameraException("Bluetooth is off")
        var found: String? = null
        val done = CountDownLatch(1)
        val cb = object : ScanCallback() {
            override fun onScanResult(type: Int, r: ScanResult) {
                val md = r.scanRecord?.getManufacturerSpecificData(C.MANUFACTURER_ID) ?: return
                if (md.isNotEmpty() && (md[0].toInt() and 1) == 1) { found = r.device.address; done.countDown() }
            }
        }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), cb)
        try { done.await(timeoutMs, TimeUnit.MILLISECONDS) } finally { scanner.stopScan(cb) }
        return found
    }

    // --- downloading ------------------------------------------------------------------------

    /** End the capture session (after the lens is turned off) and save every new moment to the gallery. */
    fun download(): Int {
        say("Connecting to the camera…")
        val cam = connect()
        val wifi = CameraWifi(ctx)
        try {
            if (cam.state.coverOpen == true) {
                say("The camera is still capturing. Turn the lens off to finish…")
                if (!cam.waitFor(600_000) { it.coverOpen == false })
                    throw CameraException("The lens is still on. Turn it off, then tap Download again.")
            }
            cam.completeSession()
            cam.setActiveUser()

            say("Checking for new photos…")
            val sl = cam.listSessions()
            val have = downloaded()
            val todo = ArrayList<MomentInfo>()
            for (sid in sl.sessionIds.sortedDescending()) {
                if (sid == sl.openSession) continue
                try { todo += cam.listMoments(sid).filter { "${it.sessionId}/${it.momentId}" !in have } }
                catch (e: CameraException) { say("Skipped a session: ${e.message}") }
            }
            if (todo.isEmpty()) { say("No new photos on the camera."); return 0 }

            say("${todo.size} new photo(s). Opening the camera's Wi-Fi…")
            val creds = cam.initiateWifi() ?: throw CameraException("The camera didn't open its Wi-Fi. Try again.")
            try { cam.startCapturePreview() } catch (_: Exception) {}
            say("Tap \"Connect\" if your phone asks to join ${creds.ssid}…")
            if (!wifi.join(creds)) throw CameraException("Couldn't join the camera's Wi-Fi (${creds.ssid}).")

            var saved = 0
            for ((i, m) in todo.withIndex()) {
                say("Downloading photo ${i + 1} of ${todo.size}…")
                try {
                    val data = wifi.post(creds.url, "/fetch_moment", P.buildFetchMoment(m.sessionId, m.momentId))
                    val jpeg = Camera.extractJpeg(data) ?: throw IOException("not a photo (${data.size} bytes)")
                    saveToGallery(m, jpeg)
                    markDownloaded(m)
                    saved++
                } catch (e: Exception) { say("Photo ${i + 1} failed: ${e.message}") }
            }
            say("Done: saved $saved of ${todo.size} to Pictures/Google Clips.")
            return saved
        } finally {
            wifi.leave()
            try { cam.cancelWifi() } catch (_: Exception) {}
            cam.close()
        }
    }

    // --- browse / choose / delete (like the old Clips app) ------------------------------------

    data class CamPhoto(val moment: MomentInfo, val file: File, val saved: Boolean) {
        val key get() = "${moment.sessionId}/${moment.momentId}"
    }

    private val cacheRoot get() = File(ctx.cacheDir, "camera").apply { mkdirs() }
    private fun cacheFile(m: MomentInfo) = File(cacheRoot, "${m.sessionId}_${m.momentId}.jpg")

    /**
     * Fetch every photo on the camera into the app's cache so it can be shown and saved without the camera.
     * Photos already cached are not fetched again. [onPhoto] fires as each one becomes viewable.
     */
    fun loadCameraPhotos(onList: (List<CamPhoto>) -> Unit, onPhoto: (CamPhoto) -> Unit): List<CamPhoto> {
        say("Connecting to the camera…")
        val cam = connect()
        val wifi = CameraWifi(ctx)
        try {
            if (cam.state.coverOpen == true) {
                say("The camera is still capturing. Turn the lens off to see its photos…")
                if (!cam.waitFor(600_000) { it.coverOpen == false })
                    throw CameraException("The lens is still on. Turn it off and try again.")
            }
            cam.completeSession()
            cam.setActiveUser()
            say("Listing photos on the camera…")
            val sl = cam.listSessions()
            val moments = ArrayList<MomentInfo>()
            for (sid in sl.sessionIds.sortedDescending()) {
                if (sid == sl.openSession) continue
                try { moments += cam.listMoments(sid).sortedByDescending { it.timestampMs ?: 0 } }
                catch (e: CameraException) { say("Skipped a session: ${e.message}") }
            }
            // forget cached copies of photos that are no longer on the camera
            val keep = moments.map { cacheFile(it).name }.toSet()
            cacheRoot.listFiles()?.filter { it.name !in keep }?.forEach { it.delete() }

            val saved = downloaded()
            val photos = moments.map { CamPhoto(it, cacheFile(it), "${it.sessionId}/${it.momentId}" in saved) }
            onList(photos)
            photos.filter { it.file.exists() }.forEach(onPhoto)
            val missing = photos.filter { !it.file.exists() }
            if (photos.isEmpty()) { say("There are no photos on the camera."); return photos }
            if (missing.isEmpty()) { say("${photos.size} photo(s) on the camera."); return photos }

            say("Opening the camera's Wi-Fi to load ${missing.size} photo(s)…")
            val creds = cam.initiateWifi() ?: throw CameraException("The camera didn't open its Wi-Fi. Try again.")
            try { cam.startCapturePreview() } catch (_: Exception) {}
            say("Tap \"Connect\" if your phone asks to join ${creds.ssid}…")
            if (!wifi.join(creds)) throw CameraException("Couldn't join the camera's Wi-Fi (${creds.ssid}).")
            for ((i, p) in missing.withIndex()) {
                say("Loading photo ${i + 1} of ${missing.size}…")
                try {
                    val data = wifi.post(creds.url, "/fetch_moment", P.buildFetchMoment(p.moment.sessionId, p.moment.momentId))
                    val jpeg = Camera.extractJpeg(data) ?: throw IOException("not a photo (${data.size} bytes)")
                    val tmp = File(p.file.path + ".part"); tmp.writeBytes(jpeg); tmp.renameTo(p.file)
                    onPhoto(p)
                } catch (e: Exception) { say("Photo ${i + 1} didn't load: ${e.message}") }
            }
            say("${photos.size} photo(s) on the camera. Tap to select, hold to view.")
            return photos
        } finally {
            wifi.leave()
            try { cam.cancelWifi() } catch (_: Exception) {}
            cam.close()
        }
    }

    /** Save loaded photos to Pictures/Google Clips. No camera needed. Returns how many were saved. */
    fun savePhotos(photos: List<CamPhoto>): Int {
        var n = 0
        for (p in photos) {
            if (!p.file.exists()) { say("A photo isn't loaded yet; skipped it."); continue }
            if (p.key in downloaded()) continue
            saveToGallery(p.moment, p.file.readBytes()); markDownloaded(p.moment); n++
        }
        say("Saved $n photo(s) to Pictures › Google Clips.")
        return n
    }

    /** Permanently delete moments from the camera (Bluetooth only). Returns the keys that were deleted. */
    fun deleteFromCamera(photos: List<CamPhoto>): Set<String> {
        say("Connecting to the camera to delete ${photos.size} photo(s)…")
        val cam = connect()
        val gone = HashSet<String>()
        try {
            for ((sid, group) in photos.groupBy { it.moment.sessionId }) {
                if (cam.deleteMoments(sid, group.map { it.moment.momentId })) {
                    group.forEach { gone += it.key; it.file.delete() }
                } else say("The camera refused to delete ${group.size} photo(s).")
            }
        } finally { cam.close() }
        say("Deleted ${gone.size} photo(s) from the camera.")
        return gone
    }

    private fun saveToGallery(m: MomentInfo, jpeg: ByteArray) {
        val cr = ctx.contentResolver
        val v = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "clips_${m.sessionId}_${m.momentId}.jpg")
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Google Clips")
            put(MediaStore.Images.Media.IS_PENDING, 1)
            m.timestampMs?.takeIf { it > 1_262_304_000_000 }?.let { put(MediaStore.Images.Media.DATE_TAKEN, it) }
        }
        val uri = cr.insert(MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), v)
            ?: throw IOException("couldn't create the photo file")
        try {
            cr.openOutputStream(uri)!!.use { it.write(jpeg) }
            cr.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) { cr.delete(uri, null, null); throw e }
    }

    companion object {
        fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        fun unhex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
