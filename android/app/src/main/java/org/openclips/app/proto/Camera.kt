package org.openclips.app.proto

import java.security.SecureRandom
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** Byte pipe to the camera's GATT write / indicate characteristics. */
interface Transport : AutoCloseable {
    val alive: Boolean
    fun write(frame: ByteArray)
    /** Next indication, or null after [timeoutMs]. */
    fun readIndication(timeoutMs: Long): ByteArray?
}

open class CameraException(msg: String) : Exception(msg)
class CameraAsleep(msg: String) : CameraException(msg)
class PairingKeyMismatch(msg: String) : CameraException(msg)
class ConnectionLost(msg: String) : CameraException(msg)

/**
 * One secure session over a [Transport]. Port of openclips/camera.py (MIT).
 * All methods block; call from one worker thread. Heartbeats may run on their own thread.
 */
class Camera(private val t: Transport, var pairingKey: ByteArray? = null, val deviceId: Long = 1, val log: (String) -> Unit = {}) {
    private var sess: SecureSession? = null
    val state = CameraState()
    private val pending = ArrayList<ByteArray>()
    private var seq = 0
    private val lock = Any()
    private var hbThread: Thread? = null
    private val hbStop = AtomicBoolean(false)
    private var lastHb = 0L

    private fun now() = System.currentTimeMillis()
    private fun nextSeq() = synchronized(lock) { ++seq }

    private fun checkAlive() { if (!t.alive) throw ConnectionLost("Bluetooth link dropped") }

    private fun writeFrame(frame: ByteArray) { checkAlive(); t.write(frame) }

    private fun sendPlain(rtype: Int, inner: ByteArray) {
        val s = nextSeq()
        writeFrame(Framing.bqsFrame(Framing.requestPayload(rtype, inner, s)))
    }

    private fun sendEnc(rtype: Int, inner: ByteArray = ByteArray(0)): Int {
        val ss = sess ?: throw CameraException("secure session not established")
        synchronized(lock) {
            val s = ++seq
            writeFrame(Framing.bqsFrame(ss.encrypt(Framing.requestPayload(rtype, inner, s))))
            return s
        }
    }

    private fun readRaw(timeoutMs: Long): ByteArray? { checkAlive(); return t.readIndication(timeoutMs) }

    private fun readPlain(timeoutMs: Long, wantField: Int? = null): ByteArray? {
        val end = now() + timeoutMs
        while (now() < end) {
            val raw = readRaw((end - now()).coerceIn(50, 1000)) ?: continue
            val body = Framing.stripBqs(raw)
            if (wantField == null) return body
            try { if (Pb.parse(body).containsKey(wantField)) return body } catch (_: IllegalArgumentException) {}
        }
        return null
    }

    private fun decrypt(raw: ByteArray): ByteArray? {
        val ss = sess ?: return null
        val body = Framing.stripBqs(raw)
        return ss.decrypt(body) ?: if (body !== raw) ss.decrypt(raw) else null
    }

    /** Absorb keep-alive answers and pure notifications. */
    private fun classify(pt: ByteArray): Boolean {
        if (P.isKeepaliveResponse(pt)) return true
        if (state.updateFrom(pt) && P.responseFields(pt).size <= 1) return true
        return false
    }

    private fun matches(pt: ByteArray, s: Int?, field: Int?): Boolean {
        val f = try { Pb.parse(pt) } catch (_: IllegalArgumentException) { return false }
        if (field != null && f.containsKey(field)) return true
        return s != null && field == null && Pb.firstLong(f, C.SEQ_ECHO_FIELD) == s.toLong()
    }

    private fun readEnc(timeoutMs: Long, s: Int?, field: Int?): ByteArray? {
        pending.firstOrNull { matches(it, s, field) }?.let { pending.remove(it); return it }
        val end = now() + timeoutMs
        while (now() < end) {
            val raw = readRaw((end - now()).coerceIn(50, 500)) ?: continue
            val pt = decrypt(raw) ?: continue
            if (classify(pt)) continue
            if (matches(pt, s, field)) return pt
            pending.add(pt)
        }
        return null
    }

    fun request(rtype: Int, inner: ByteArray = ByteArray(0), timeoutMs: Long = 12_000): ByteArray? {
        val s = sendEnc(rtype, inner)
        return readEnc(timeoutMs, s, C.responseField(rtype))
    }

    fun poll(timeoutMs: Long) {
        val end = now() + timeoutMs
        while (now() < end) {
            val raw = readRaw((end - now()).coerceIn(50, 500)) ?: continue
            val pt = decrypt(raw) ?: continue
            if (!classify(pt)) pending.add(pt)
        }
    }

    fun waitFor(timeoutMs: Long, predicate: (CameraState) -> Boolean): Boolean {
        val end = now() + timeoutMs
        while (true) {
            if (predicate(state)) return true
            if (now() >= end) return false
            if (hbThread == null && now() - lastHb > 4000) heartbeat()
            poll(500)
        }
    }

    fun heartbeat() { sendEnc(C.RT_KEEP_ALIVE); lastHb = now() }

    fun startKeepalive(intervalMs: Long = 3500) {
        if (hbThread != null) return
        hbStop.set(false)
        hbThread = thread(isDaemon = true, name = "clips-keepalive") {
            while (!hbStop.get()) {
                try { Thread.sleep(intervalMs) } catch (_: InterruptedException) { return@thread }
                if (hbStop.get()) break
                try { heartbeat() } catch (_: Exception) { return@thread }
            }
        }
    }

    fun stopKeepalive() {
        hbStop.set(true); hbThread?.interrupt(); hbThread?.join(2000); hbThread = null
    }

    // --- handshake ---------------------------------------------------------------------

    /** Setup-mode pairing; returns (pairingKey, lensPub). Follow with [resume] on the same link. */
    fun pair(hostPrivate: java.math.BigInteger, name: String, timeoutMs: Long = 30_000): Pair<ByteArray, ByteArray> {
        sendPlain(C.RT_PUBLIC_QUERY, P.buildPublicQuery())
        readPlain(6000, C.responseField(C.RT_PUBLIC_QUERY))
        sendPlain(C.RT_INITIATE_PAIRING, P.buildInitiatePairing(Crypto.hostPublic64(hostPrivate), name))
        val end = now() + timeoutMs
        var lensPub: ByteArray? = null
        while (now() < end && lensPub == null) {
            val body = readPlain(1500) ?: continue
            lensPub = try { P.parseInitiatePairing(body) } catch (_: IllegalArgumentException) { null }
            if (lensPub == null) {
                val i = indexOf(body, byteArrayOf(0x1a, 0x40))
                if (i >= 0 && body.size >= i + 66) lensPub = body.copyOfRange(i + 2, i + 66)
            }
        }
        lensPub ?: throw CameraAsleep("no pairing response: is the camera in setup mode?")
        val pk = Crypto.derivePairingKey(hostPrivate, lensPub)
        pairingKey = pk
        return pk to lensPub
    }

    /** ISC + CSC with the stored pairing key. */
    fun resume(timeoutMs: Long = 15_000): CameraState {
        val pk = pairingKey ?: throw CameraException("not paired")
        val appNonce = ByteArray(16).also { SecureRandom().nextBytes(it) }
        sendPlain(C.RT_ISC, P.buildIsc(appNonce))
        var isc: IscResponse? = null
        var end = now() + timeoutMs
        while (now() < end && isc == null) {
            val body = readPlain(1500) ?: continue
            isc = P.parseIsc(body)
            if (isc == null) {
                val iN = indexOf(body, byteArrayOf(0x12, 0x10)); val iP = indexOf(body, byteArrayOf(0x1a, 0x20))
                if (iN >= 0 && iP >= 0 && body.size >= iP + 34 && body.size >= iN + 18)
                    isc = IscResponse(null, body.copyOfRange(iN + 2, iN + 18), body.copyOfRange(iP + 2, iP + 34))
            }
        }
        isc ?: throw CameraAsleep("camera didn't answer: press the shutter button once to wake it")
        if (!isc.lensProof.contentEquals(Crypto.lensProof(pk, appNonce, isc.lensNonce)))
            throw PairingKeyMismatch("camera was reset: pair again")
        sendPlain(C.RT_CSC, P.buildCsc(Crypto.appProof(pk, appNonce, isc.lensNonce), deviceId))
        sess = SecureSession(pk, appNonce, isc.lensNonce)
        end = now() + timeoutMs
        var pt: ByteArray? = null
        while (now() < end && pt == null) {
            val raw = readRaw(1000) ?: continue
            pt = decrypt(raw)
        }
        if (pt == null) { sess = null; throw CameraException("no secure-connection response") }
        state.updateFrom(pt)
        log("connected: $state")
        request(C.RT_DISABLE_TIMEOUTS, timeoutMs = 8000)
        return state
    }

    // --- control ------------------------------------------------------------------------

    fun timeSync() = request(C.RT_PRIVATE_QUERY, P.buildPrivateQuery(), 8000) != null
    fun setUpdateRequired(required: Boolean) =
        P.isSuccess(request(C.RT_SET_UPDATE_REQUIRED, P.buildSetUpdateRequired(required)), C.RT_SET_UPDATE_REQUIRED)
    fun setActiveUser() = request(C.RT_ACTIVE_USER, P.buildActiveUser(deviceId), 8000) != null
    fun completeSession() = P.isSuccess(request(C.RT_COMPLETE_SESSION), C.RT_COMPLETE_SESSION)
    fun startCapturePreview() = P.isSuccess(request(C.RT_CAPTURE_PREVIEW), C.RT_CAPTURE_PREVIEW)
    fun deleteMoments(sessionId: Long, momentIds: List<Long>) =
        P.isSuccess(request(C.RT_DELETE_MOMENTS, P.buildDeleteMoments(sessionId, momentIds)), C.RT_DELETE_MOMENTS)
    fun cancelWifi() = request(C.RT_CANCEL_WIFI, timeoutMs = 8000) != null

    fun listSessions(max: Long = 20): SessionList {
        val pt = request(C.RT_LIST_SESSIONS, P.buildListSessions(0, max)) ?: throw CameraException("LIST_SESSIONS timed out")
        return P.parseListSessions(pt)
    }

    fun listMoments(sessionId: Long): List<MomentInfo> {
        val pt = request(C.RT_LIST_MOMENTS, P.buildListMoments(sessionId), 20_000) ?: throw CameraException("LIST_MOMENTS timed out")
        return P.parseListMoments(pt, sessionId)
    }

    fun initiateWifi(): WifiCreds? = P.parseInitiateWifi(request(C.RT_INITIATE_WIFI, P.buildInitiateWifiPaired(), 20_000))

    override fun toString() = state.toString()

    fun close() { stopKeepalive(); try { t.close() } catch (_: Exception) {}; sess = null }

    companion object {
        fun indexOf(h: ByteArray, n: ByteArray): Int {
            outer@ for (i in 0..h.size - n.size) { for (j in n.indices) if (h[i + j] != n[j]) continue@outer; return i }
            return -1
        }
        /** JPEG from the first SOI marker. */
        fun extractJpeg(data: ByteArray): ByteArray? {
            val i = indexOf(data, byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte()))
            return if (i >= 0) data.copyOfRange(i, data.size) else null
        }
    }
}
