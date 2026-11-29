package com.ofit.transport

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.util.Log
import com.ofit.protocol.ConnectionState
import com.ofit.protocol.Ftms
import com.ofit.protocol.Transport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.UUID

/**
 * The Bluetooth Low Energy FTMS (Fitness Machine Service, 0x1826) implementation
 * of the protocol library's transport contract.
 */
class BleFtmsTransport(private val context: Context) : Transport {

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    private val _notifications = MutableSharedFlow<ByteArray>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** The link state. */
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    /** Frames arriving from the machine. */
    override val notifications: Flow<ByteArray> = _notifications.asSharedFlow()

    /** Link errors worth showing to the user. */
    val errors: Flow<String> = _errors.asSharedFlow()

    private var gatt: BluetoothGatt? = null
    private var controlPointCharacteristic: BluetoothGattCharacteristic? = null
    private var connected = CompletableDeferred<Unit>()
    private var servicesReady = CompletableDeferred<Unit>()

    /**
     * Connect to an FTMS device and wait for its service and control point to be ready.
     */
    @SuppressLint("MissingPermission")
    suspend fun connect(address: String) {
        _connectionState.value = ConnectionState.CONNECTING
        connected = CompletableDeferred()
        servicesReady = CompletableDeferred()

        val manager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = manager?.adapter ?: run {
            _connectionState.value = ConnectionState.FAILED
            error("this device has no Bluetooth adapter")
        }
        val device: BluetoothDevice = adapter.getRemoteDevice(address)

        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)

        try {
            connected.await()
        } catch (error: IllegalStateException) {
            runCatching { gatt?.close() }
            gatt = null
            _connectionState.value = ConnectionState.FAILED
            throw error
        }
        withTimeoutOrNull(READY_TIMEOUT_MILLIS) { servicesReady.await() }
        delay(NOTIFY_SETTLE_MILLIS)
        if (_connectionState.value == ConnectionState.DISCONNECTED || controlPointCharacteristic == null) {
            runCatching { gatt?.close() }
            gatt = null
            _connectionState.value = ConnectionState.FAILED
            error("the FTMS service or control point did not come up")
        }
        _connectionState.value = ConnectionState.CONNECTED

        // Automatically request control upon successful connection
        runCatching { write(Ftms.requestControl()) }
    }

    /** The transport contract's parameterless connect is not usable without an address. */
    override suspend fun connect() {
        error("use connect(address) with a scanned FTMS device")
    }

    /** Close the link. */
    @SuppressLint("MissingPermission")
    override suspend fun disconnect() {
        _connectionState.value = ConnectionState.DISCONNECTING
        gatt?.close()
        gatt = null
        controlPointCharacteristic = null
        _connectionState.value = ConnectionState.DISCONNECTED
    }

    /**
     * Send a control point command payload to the FTMS machine.
     */
    @SuppressLint("MissingPermission")
    override suspend fun write(payload: ByteArray) {
        val characteristic = controlPointCharacteristic ?: error("FTMS control point is not ready")
        val gatt = this.gatt ?: error("not connected")

        Log.i(TAG, "FTMS write -> ${hex(payload)}")
        val success = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            gatt.writeCharacteristic(
                characteristic,
                payload,
                BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT,
            ) == BluetoothStatusCodes.SUCCESS
        } else {
            characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            characteristic.value = payload
            gatt.writeCharacteristic(characteristic)
        }
        if (!success) {
            _errors.tryEmit("The FTMS machine did not accept the command.")
            error("the FTMS machine did not accept the command")
        }
        delay(WRITE_SETTLE_MILLIS)
    }

    private fun hex(b: ByteArray?): String = b?.joinToString("") { "%02x".format(it) } ?: "null"

    private val callback = object : BluetoothGattCallback() {

        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            Log.i(TAG, "FTMS connection state: status=$status newState=$newState")
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    if (!connected.isCompleted) connected.complete(Unit)
                    g.discoverServices()
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    _connectionState.value = ConnectionState.DISCONNECTED
                    if (!connected.isCompleted) {
                        connected.completeExceptionally(
                            IllegalStateException("the FTMS device did not answer (Bluetooth status $status)"),
                        )
                    }
                    if (!servicesReady.isCompleted) servicesReady.complete(Unit)
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            Log.i(TAG, "FTMS services discovered: status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                _errors.tryEmit("FTMS Bluetooth services could not be read.")
                if (!servicesReady.isCompleted) servicesReady.complete(Unit)
                return
            }

            val service = g.getService(UUID.fromString(Ftms.SERVICE))
            if (service == null) {
                _errors.tryEmit("This device does not support FTMS (0x1826).")
                if (!servicesReady.isCompleted) servicesReady.complete(Unit)
                return
            }

            controlPointCharacteristic = service.getCharacteristic(UUID.fromString(Ftms.CONTROL_POINT))
            val bikeDataChar = service.getCharacteristic(UUID.fromString(Ftms.INDOOR_BIKE_DATA))
            val treadmillDataChar = service.getCharacteristic(UUID.fromString(Ftms.TREADMILL_DATA))

            bikeDataChar?.let { enableNotifications(g, it) }
            treadmillDataChar?.let { enableNotifications(g, it) }

            if (!servicesReady.isCompleted) servicesReady.complete(Unit)
        }

        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int,
        ) {
            Log.i(TAG, "FTMS descriptor write: ${descriptor.uuid} status=$status")
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            Log.i(TAG, "FTMS notify <- ${hex(value)}")
            _notifications.tryEmit(value)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
        ) {
            characteristic.value?.let {
                Log.i(TAG, "FTMS notify <- ${hex(it)}")
                _notifications.tryEmit(it)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun enableNotifications(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.setCharacteristicNotification(characteristic, true)
        } else {
            @Suppress("DEPRECATION")
            g.setCharacteristicNotification(characteristic, true)
        }

        val cccd = characteristic.getDescriptor(UUID.fromString(CCC_DESCRIPTOR_UUID)) ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
        } else {
            @Suppress("DEPRECATION")
            cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            @Suppress("DEPRECATION")
            g.writeDescriptor(cccd)
        }
    }

    companion object {
        const val CCC_DESCRIPTOR_UUID = "00002902-0000-1000-8000-00805f9b34fb"
        const val WRITE_SETTLE_MILLIS = 150L
        const val READY_TIMEOUT_MILLIS = 5_000L
        const val NOTIFY_SETTLE_MILLIS = 200L
    }
}

private const val TAG = "ofit-ftms"
