package org.openclips.app

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import org.openclips.app.proto.C
import org.openclips.app.proto.Transport
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** Android GATT transport: single Write Requests to the write characteristic, indications into a queue. */
@SuppressLint("MissingPermission")
class BleTransport private constructor() : Transport {
    private lateinit var gatt: BluetoothGatt
    private lateinit var writeChar: BluetoothGattCharacteristic
    private val indications = LinkedBlockingQueue<ByteArray>()
    private val events = LinkedBlockingQueue<String>()
    @Volatile override var alive = false; private set

    private fun signal(e: String) { events.add(e) }

    private val cb = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                alive = true; signal("connected")
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                alive = false
                signal("failed:$status")
            }
        }
        override fun onMtuChanged(g: BluetoothGatt, mtu: Int, status: Int) = signal("mtu")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = signal("services:$status")
        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) = signal("desc:$status")
        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) = signal("write:$status")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            if (c.uuid == C.INDICATE_UUID) indications.add(value)
        }
    }

    private fun await(prefix: String, timeoutMs: Long): String {
        val end = System.currentTimeMillis() + timeoutMs
        while (true) {
            val left = end - System.currentTimeMillis()
            if (left <= 0) throw IOException("Bluetooth timed out waiting for $prefix")
            val e = events.poll(left, TimeUnit.MILLISECONDS) ?: continue
            if (e.startsWith("failed")) throw IOException("Bluetooth connection failed ($e)")
            if (e.startsWith(prefix)) return e
        }
    }

    private fun open(ctx: Context, address: String) {
        val adapter = (ctx.getSystemService(Context.BLUETOOTH_SERVICE) as BluetoothManager).adapter
            ?: throw IOException("this phone has no Bluetooth")
        if (!adapter.isEnabled) throw IOException("Bluetooth is off: turn it on and try again")
        val dev = adapter.getRemoteDevice(address)
        gatt = dev.connectGatt(ctx, false, cb, BluetoothDevice.TRANSPORT_LE)
        try {
            await("connected", 20_000)
            // Android caches GATT tables like Windows does; a stale table after a factory reset hides the
            // indicate characteristic. BluetoothGatt.refresh() is hidden but widely used for exactly this.
            try { gatt.javaClass.getMethod("refresh").invoke(gatt) } catch (_: Exception) {}
            gatt.requestMtu(C.ATT_MTU); await("mtu", 10_000)
            gatt.discoverServices(); await("services", 15_000)
            val svc = gatt.getService(C.SERVICE_UUID) ?: throw IOException("camera service not found")
            writeChar = svc.getCharacteristic(C.WRITE_UUID) ?: throw IOException("write characteristic not found")
            val ind = svc.getCharacteristic(C.INDICATE_UUID) ?: throw IOException("indicate characteristic not found")
            gatt.setCharacteristicNotification(ind, true)
            val cccd = ind.getDescriptor(C.CCCD_UUID) ?: throw IOException("indicate descriptor not found")
            gatt.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_INDICATION_VALUE)
            val st = await("desc", 10_000)
            if (st != "desc:0") throw IOException("could not enable indications ($st)")
        } catch (e: Exception) {
            close(); throw e
        }
    }

    @Synchronized
    override fun write(frame: ByteArray) {
        if (!alive) throw IOException("Bluetooth link dropped")
        events.clear()
        var rc = gatt.writeCharacteristic(writeChar, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        var tries = 0
        while (rc != BluetoothGatt.GATT_SUCCESS && tries++ < 20) { Thread.sleep(50); rc = gatt.writeCharacteristic(writeChar, frame, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) }
        if (rc != BluetoothGatt.GATT_SUCCESS) throw IOException("Bluetooth write refused ($rc)")
        await("write", 10_000)
    }

    override fun readIndication(timeoutMs: Long): ByteArray? = indications.poll(timeoutMs, TimeUnit.MILLISECONDS)

    override fun close() {
        alive = false
        try { gatt.disconnect() } catch (_: Exception) {}
        try { gatt.close() } catch (_: Exception) {}
    }

    companion object {
        fun connect(ctx: Context, address: String): BleTransport = BleTransport().also { it.open(ctx, address) }
    }
}
