package org.openclips.app.proto

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID

/** Constants, framing, builders and parsers. Port of openclips constants.py, framing.py, proto.py (MIT). */
object C {
    const val MANUFACTURER_ID = 224
    val SERVICE_UUID: UUID = UUID.fromString("00000003-0003-1000-8000-001A11000100")
    val WRITE_UUID: UUID = UUID.fromString("00010001-0003-1000-8000-001A11000100")
    val INDICATE_UUID: UUID = UUID.fromString("80010001-0003-1000-8000-001A11000100")
    val CCCD_UUID: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    const val ATT_MTU = 512
    const val PROTO_VER = 26L
    const val HTTP_DEFAULT = "http://192.168.49.10:8080"
    const val SEQ_FIELD = 38
    const val SEQ_ECHO_FIELD = 40

    const val RT_PUBLIC_QUERY = 1
    const val RT_PRIVATE_QUERY = 2
    const val RT_KEEP_ALIVE = 3
    const val RT_INITIATE_PAIRING = 4
    const val RT_ISC = 6
    const val RT_CSC = 7
    const val RT_SET_UPDATE_REQUIRED = 8
    const val RT_INITIATE_WIFI = 9
    const val RT_CANCEL_WIFI = 10
    const val RT_LIST_SESSIONS = 11
    const val RT_LIST_MOMENTS = 12
    const val RT_DELETE_MOMENTS = 14
    const val RT_COMPLETE_SESSION = 21
    const val RT_CAPTURE_PREVIEW = 27
    const val RT_ACTIVE_USER = 51
    const val RT_DISABLE_TIMEOUTS = 2048

    const val STATUS_SUCCESS = 1L
    const val RESOLUTION_FULL = 1L
    const val SYSTEM_STATE_IDLE = 2L
    const val SYSTEM_STATE_CAPTURE = 4L

    val SYSTEM_STATE = mapOf(0L to "UNKNOWN", 1L to "INITIALIZING", 2L to "IDLE", 3L to "SETUP", 4L to "CAPTURE",
        5L to "CLOUD_UPLOAD", 6L to "SHUTDOWN", 7L to "STORAGE_LOCK", 8L to "CAPTURE_SUSPENDED", 9L to "EXIT_CAPTURE")
    val CHARGE_STATE = mapOf(0L to "unknown", 1L to "on battery", 2L to "charging", 3L to "full, plugged in",
        4L to "plugged in", 5L to "full")

    fun responseField(rtype: Int) = rtype + 1
}

object Framing {
    fun requestPayload(rtype: Int, inner: ByteArray, seq: Int) = Pb.bytes(rtype, inner) + Pb.uint(C.SEQ_FIELD, seq.toLong())
    fun bqsFrame(body: ByteArray) = Pb.varint(body.size.toLong()) + body
    fun stripBqs(frame: ByteArray): ByteArray {
        if (frame.isEmpty()) return frame
        return try {
            val (ln, pos) = Pb.readVarint(frame, 0)
            if (ln == (frame.size - pos).toLong()) frame.copyOfRange(pos, frame.size) else frame
        } catch (e: IllegalArgumentException) { frame }
    }
}

data class IscResponse(val status: Long?, val lensNonce: ByteArray, val lensProof: ByteArray)
data class MomentInfo(val sessionId: Long, val momentId: Long, val timestampMs: Long? = null, val score: Float? = null)
data class SessionList(val sessionIds: List<Long>, val openSession: Long?)
data class WifiCreds(val ssid: String, val passphrase: String, val url: String)

object P {
    fun buildPublicQuery(requestId: Long = System.currentTimeMillis()) = Pb.uint(1, requestId) + Pb.uint(2, C.PROTO_VER)
    fun buildInitiatePairing(hostPub64: ByteArray, name: String) =
        Pb.uint(1, 1) + Pb.bytes(2, hostPub64) + Pb.bytes(3, name)
    fun buildIsc(appNonce: ByteArray) = Pb.bytes(1, appNonce)
    fun buildCsc(appProof: ByteArray, deviceId: Long) = Pb.bytes(1, appProof) + Pb.uint(2, deviceId)
    fun buildPrivateQuery(millis: Long = System.currentTimeMillis()) = Pb.fixed64(1, millis)
    fun buildSetUpdateRequired(required: Boolean) = Pb.bool(1, required)
    fun buildActiveUser(deviceId: Long) = Pb.uint(3, deviceId) + Pb.bool(1, true)
    fun buildInitiateWifiPaired() = Pb.bool(1, false) + Pb.bool(2, true)
    fun buildListSessions(newerThan: Long = 0, maxCount: Long = 20) = Pb.fixed64(1, newerThan) + Pb.uint(2, maxCount)
    fun buildListMoments(sessionId: Long) =
        Pb.fixed64(1, sessionId) + Pb.bool(2, true) + Pb.bool(3, true) + Pb.bool(4, true) + Pb.bool(5, true) + Pb.bool(6, true)
    /** `{1: {1: session_id fixed64, 2: packed ids}}` — DELETE_MOMENTS (live-verified in openclips). */
    fun buildDeleteMoments(sessionId: Long, momentIds: List<Long>) =
        Pb.bytes(1, Pb.fixed64(1, sessionId) + Pb.packedVarints(2, momentIds))
    fun buildMomentId(sessionId: Long, momentId: Long) = Pb.uint(1, sessionId) + Pb.uint(2, momentId)
    fun buildFetchMoment(sessionId: Long, momentId: Long, resolution: Long = C.RESOLUTION_FULL) =
        Pb.bytes(1, buildMomentId(sessionId, momentId)) + Pb.uint(2, resolution)

    fun inner(pt: ByteArray?, rtype: Int): ByteArray? {
        if (pt == null || pt.isEmpty()) return null
        val outer = try { Pb.parse(pt) } catch (e: IllegalArgumentException) { return null }
        val v = outer[C.responseField(rtype)]?.firstOrNull() ?: return null
        return v as? ByteArray ?: ByteArray(0)
    }

    fun parseInitiatePairing(pt: ByteArray): ByteArray? {
        val i = inner(pt, C.RT_INITIATE_PAIRING) ?: return null
        val pub = Pb.firstBytes(Pb.parse(i), 3)
        return if (pub.size == 64) pub else null
    }

    fun parseIsc(pt: ByteArray): IscResponse? {
        val i = inner(pt, C.RT_ISC) ?: return null
        val f = try { Pb.parse(i) } catch (e: IllegalArgumentException) { return null }
        val nonce = Pb.firstBytes(f, 2); val proof = Pb.firstBytes(f, 3)
        if (nonce.size != 16 || proof.size != 32) return null
        return IscResponse(Pb.firstLong(f, 1), nonce, proof)
    }

    fun parseInitiateWifi(pt: ByteArray?): WifiCreds? {
        val i = inner(pt, C.RT_INITIATE_WIFI) ?: return null
        val f = Pb.parse(i)
        val ssid = Pb.firstBytes(f, 2); val psk = Pb.firstBytes(f, 3); val url = Pb.firstBytes(f, 4)
        if (ssid.isEmpty() || psk.isEmpty()) return null
        return WifiCreds(String(ssid, Charsets.UTF_8), String(psk, Charsets.ISO_8859_1),
            if (url.isEmpty()) C.HTTP_DEFAULT else String(url, Charsets.US_ASCII))
    }

    private fun innerOrOuter(pt: ByteArray, rtype: Int): Map<Int, List<Any>> {
        val outer = Pb.parse(pt)
        val inner = Pb.firstBytes(outer, C.responseField(rtype))
        return if (inner.isNotEmpty()) Pb.parse(inner) else outer
    }

    fun parseListSessions(pt: ByteArray?): SessionList {
        if (pt == null || pt.isEmpty()) return SessionList(emptyList(), null)
        val h = innerOrOuter(pt, C.RT_LIST_SESSIONS)
        val sids = ArrayList<Long>()
        for (v in h[2].orEmpty()) {
            if (v is ByteArray) {
                var i = 0
                while (i + 8 <= v.size) { sids.add(ByteBuffer.wrap(v, i, 8).order(ByteOrder.LITTLE_ENDIAN).long); i += 8 }
            } else sids.add(v as Long)
        }
        return SessionList(sids, Pb.firstLong(h, 3))
    }

    fun parseListMoments(pt: ByteArray?, sessionId: Long): List<MomentInfo> {
        if (pt == null || pt.isEmpty()) return emptyList()
        val h = innerOrOuter(pt, C.RT_LIST_MOMENTS)
        val ids = ArrayList<Long>()
        for (v in h[2].orEmpty()) if (v is ByteArray) ids.addAll(Pb.parsePackedVarints(v)) else ids.add(v as Long)
        val ts = if (h.containsKey(5)) Pb.parsePackedVarints(Pb.firstBytes(h, 5)) else emptyList()
        val raw = Pb.firstBytes(h, 6)
        val scores = (0 until raw.size / 4).map { ByteBuffer.wrap(raw, it * 4, 4).order(ByteOrder.LITTLE_ENDIAN).float }
        return ids.mapIndexed { i, mid -> MomentInfo(sessionId, mid, ts.getOrNull(i), scores.getOrNull(i)) }
    }

    fun isSuccess(pt: ByteArray?, rtype: Int): Boolean {
        val i = inner(pt, rtype) ?: return false
        if (i.isEmpty()) return false
        return Pb.firstLong(Pb.parse(i), 1) == C.STATUS_SUCCESS
    }

    fun isKeepaliveResponse(pt: ByteArray): Boolean {
        val f = try { Pb.parse(pt) } catch (e: IllegalArgumentException) { return false }
        return f.containsKey(C.responseField(C.RT_KEEP_ALIVE)) && (f.keys - setOf(4, C.SEQ_ECHO_FIELD)).isEmpty()
    }

    fun responseFields(pt: ByteArray): List<Int> =
        try { Pb.parse(pt).keys.filter { it != C.SEQ_ECHO_FIELD } } catch (e: IllegalArgumentException) { emptyList() }
}

/** Decoded state notifications (port of proto.CameraState). */
class CameraState {
    var systemState: Long? = null
    var coverOpen: Boolean? = null
    var sessionUuid: Long? = null
    var storageLevel: Long? = null
    var batteryPct: Long? = null
    var chargeState: Long? = null
    var wifiState: Long? = null

    val systemStateName get() = C.SYSTEM_STATE[systemState] ?: "?"

    /** Merge every state entry in [pt]; true if it carried any. */
    fun updateFrom(pt: ByteArray): Boolean {
        val outer = try { Pb.parse(pt) } catch (e: IllegalArgumentException) { return false }
        var any = false
        for (blob in outer[1].orEmpty()) {
            if (blob !is ByteArray) continue
            val parsed = try { Pb.parse(blob) } catch (e: IllegalArgumentException) { continue }
            for ((kind, vals) in parsed) {
                val payload = vals[0]
                val inner: Map<Int, List<Any>> = if (payload is ByteArray)
                    (try { Pb.parse(payload) } catch (e: IllegalArgumentException) { emptyMap() })
                else mapOf(1 to listOf(payload))
                any = true
                apply(kind, inner)
            }
        }
        return any
    }

    private fun apply(kind: Int, f: Map<Int, List<Any>>) {
        when (kind) {
            1 -> { batteryPct = Pb.firstLong(f, 1) ?: batteryPct; chargeState = Pb.firstLong(f, 2) ?: chargeState }
            2 -> systemState = Pb.firstLong(f, 1) ?: systemState
            3 -> sessionUuid = Pb.firstLong(f, 1) ?: sessionUuid
            4 -> storageLevel = Pb.firstLong(f, 1) ?: storageLevel
            9 -> Pb.firstLong(f, 1)?.let { coverOpen = it != 0L }
            13 -> wifiState = Pb.firstLong(f, 1) ?: wifiState
        }
    }

    override fun toString() =
        "state=$systemStateName cover_open=$coverOpen session=$sessionUuid battery=$batteryPct% charge=${C.CHARGE_STATE[chargeState]}"
}
