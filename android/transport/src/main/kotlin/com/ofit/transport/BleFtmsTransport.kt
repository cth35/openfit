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
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

/**
 * FTMS (0x1826) transport for a treadmill.
 *
 * Only Treadmill Data (0x2ACD) is subscribed for telemetry. The Indoor Bike Data stream is not
 * handled here, so a bike will be refused at connect time instead of having its bytes mixed up.
 *
 * Commands go through [sendCommand]: one at a time, each one waits for its write confirmation and
 * for the machine's indication on the control point (0x2AD9) before returning.
 */
class BleFtmsTransport(private val context: Context) : Transport {

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    private val _notifications = MutableSharedFlow<ByteArray>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val _responses = MutableSharedFlow<Ftms.Response>(
        replay = 0,
        extraBufferCapacity = 16,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    private val _errors = MutableSharedFlow<String>(extraBufferCapacity = 8)

    /** The link state. */
    override val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    /** Treadmill Data (0x2ACD) notifications only. */
    override val notifications: Flow<ByteArray> = _notifications.asSharedFlow()

    /** Control point answers that no command was waiting for. Kept for diagnosis. */
    val responses: Flow<Ftms.Response> = _responses.asSharedFlow()

    /** Link errors worth showing to the user. */
    val errors: Flow<String> = _errors.asSharedFlow()

    private val _speedRange = MutableStateFlow<Ftms.Range?>(null)
    private val _inclinationRange = MutableStateFlow<Ftms.Range?>(null)

    val speedRange: StateFlow<Ftms.Range?> = _speedRange.asStateFlow()
    val inclinationRange: StateFlow<Ftms.Range?> = _inclinationRange.asStateFlow()

    private var gatt: BluetoothGatt? = null
    private var controlPoint: BluetoothGattCharacteristic? = null
    private var treadmillData: BluetoothGattCharacteristic? = null

    private var linked = CompletableDeferred<Unit>()
    private var ready = CompletableDeferred<Unit>()
    private var unlinked: CompletableDeferred<Unit>? = null
    @Volatile private var readDone: CompletableDeferred<ByteArray?>? = null
    private val subscriptions = ArrayDeque<Pair<BluetoothGattCharacteristic, ByteArray>>()

    // The GATT stack takes one operation at a time, and each command's answer belongs to that command.
    private val commandLock = Mutex()
    @Volatile private var writeDone: CompletableDeferred<Int>? = null
    @Volatile private var answer: CompletableDeferred<Ftms.Response>? = null

    /**
     * Connect to an FTMS treadmill and wait until its telemetry and control point are subscribed.
     *
     * This does not take control of the machine. Call [requestControl] and check its result before
     * reporting the treadmill as armed.
     */
    @SuppressLint("MissingPermission")
    suspend fun connect(address: String) {
        if (_connectionState.value == ConnectionState.CONNECTED) disconnect()
        _connectionState.value = ConnectionState.CONNECTING
        linked = CompletableDeferred()
        ready = CompletableDeferred()
        _speedRange.value = null
        _inclinationRange.value = null

        val adapter = (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        if (adapter == null) {
            _connectionState.value = ConnectionState.FAILED
            error("this device has no Bluetooth adapter")
        }
        val device: BluetoothDevice = adapter.getRemoteDevice(address)
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)

        val linkedOk = withTimeoutOrNull(CONNECT_TIMEOUT_MILLIS) { runCatching { linked.await() }.isSuccess } ?: false
        val readyOk = linkedOk &&
                (withTimeoutOrNull(READY_TIMEOUT_MILLIS) { runCatching { ready.await() }.isSuccess } ?: false)
        if (!readyOk) {
            closeGatt()
            _connectionState.value = ConnectionState.FAILED
            error("the FTMS treadmill did not come up")
        }
        _connectionState.value = ConnectionState.CONNECTED
        runCatching { readRanges() }
    }

    @SuppressLint("MissingPermission")
    suspend fun readRanges() {
        val g = gatt ?: return
        val service = g.getService(UUID.fromString(Ftms.SERVICE)) ?: return
        val speedChar = service.getCharacteristic(UUID.fromString(Ftms.SUPPORTED_SPEED_RANGE))
        if (speedChar != null) {
            val bytes = readCharacteristicSync(g, speedChar)
            if (bytes != null) _speedRange.value = Ftms.parseSpeedRange(bytes)
        }
        val inclineChar = service.getCharacteristic(UUID.fromString(Ftms.SUPPORTED_INCLINATION_RANGE))
        if (inclineChar != null) {
            val bytes = readCharacteristicSync(g, inclineChar)
            if (bytes != null) _inclinationRange.value = Ftms.parseInclinationRange(bytes)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun readCharacteristicSync(g: BluetoothGatt, c: BluetoothGattCharacteristic): ByteArray? {
        val deferred = CompletableDeferred<ByteArray?>()
        readDone = deferred
        return try {
            val success = g.readCharacteristic(c)
            if (!success) null else withTimeoutOrNull(2000L) { deferred.await() }
        } catch (_: Exception) {
            null
        } finally {
            readDone = null
        }
    }

    /** The transport contract's parameterless connect is not usable without an address. */
    override suspend fun connect() {
        error("use connect(address) with a scanned FTMS device")
    }

    /**
     * Close the link. Stops the belt first if connected, disconnects GATT, waits for STATE_DISCONNECTED,
     * and then closes GATT cleanly.
     */
    @SuppressLint("MissingPermission")
    override suspend fun disconnect() {
        val g = gatt
        if (g == null || _connectionState.value == ConnectionState.DISCONNECTED) {
            closeGatt()
            _connectionState.value = ConnectionState.DISCONNECTED
            return
        }
        if (_connectionState.value == ConnectionState.CONNECTED) {
            runCatching { sendCommand(Ftms.stop()) }
        }
        _connectionState.value = ConnectionState.DISCONNECTING
        val gone = CompletableDeferred<Unit>()
        unlinked = gone
        runCatching { g.disconnect() }
        withTimeoutOrNull(DISCONNECT_TIMEOUT_MILLIS) { runCatching { gone.await() } }
        closeGatt()
        unlinked = null
        _connectionState.value = ConnectionState.DISCONNECTED
    }

    /** Send one control point command. Fails if the machine refuses it. */
    override suspend fun write(payload: ByteArray) {
        val response = sendCommand(payload)
        check(response.accepted) {
            "the treadmill refused command 0x%02x (%s)".format(response.command, response.result)
        }
    }

    /** Take control of the machine. Returns false if it refuses or does not answer. */
    suspend fun requestControl(): Boolean =
        runCatching { sendCommand(Ftms.requestControl()).accepted }.getOrDefault(false)

    /**
     * Send one control point command and wait for the machine's answer to it.
     *
     * Commands are serialised: a second call waits for the first to finish.
     */
    suspend fun sendCommand(payload: ByteArray): Ftms.Response = commandLock.withLock {
        require(payload.isNotEmpty() && payload.size <= MAX_COMMAND_BYTES) {
            "a command must be 1 to $MAX_COMMAND_BYTES bytes"
        }
        check(_connectionState.value == ConnectionState.CONNECTED) { "not connected" }
        val characteristic = controlPoint ?: error("the FTMS control point is not ready")
        val g = gatt ?: error("not connected")
        val opcode = payload[0].toInt() and 0xFF

        val wrote = CompletableDeferred<Int>()
        val replied = CompletableDeferred<Ftms.Response>()
        writeDone = wrote
        answer = replied
        try {
            Log.i(TAG, "FTMS write -> ${hex(payload)}")
            if (!startWrite(g, characteristic, payload)) {
                _errors.tryEmit("The FTMS machine did not accept the command.")
                error("the machine did not accept the command 0x%02x".format(opcode))
            }
            val status = withTimeoutOrNull(WRITE_TIMEOUT_MILLIS) { wrote.await() }
                ?: error("no write confirmation for command 0x%02x".format(opcode))
            check(status == BluetoothGatt.GATT_SUCCESS) { "write failed (status $status)" }

            val response = withTimeoutOrNull(RESPONSE_TIMEOUT_MILLIS) { replied.await() }
                ?: error("no answer to command 0x%02x".format(opcode))
            check(response.command == opcode) { "answer does not match command 0x%02x".format(opcode) }
            response
        } finally {
            writeDone = null
            answer = null
        }
    }

    private fun closeGatt() {
        runCatching { gatt?.close() }
        gatt = null
        controlPoint = null
        treadmillData = null
        subscriptions.clear()
    }

    @SuppressLint("MissingPermission")
    private fun startWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, payload: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(c, payload, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                    BluetoothStatusCodes.SUCCESS
        } else {
            legacyWrite(g, c, payload)
        }

    @Suppress("DEPRECATION")
    private fun legacyWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, payload: ByteArray): Boolean {
        c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        c.value = payload
        return g.writeCharacteristic(c)
    }

    @SuppressLint("MissingPermission")
    private fun writeCccd(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS
        } else {
            legacyWriteCccd(g, d, value)
        }

    @Suppress("DEPRECATION")
    private fun legacyWriteCccd(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean {
        d.value = value
        return g.writeDescriptor(d)
    }

    /** Subscribe one characteristic at a time. Each CCCD write must finish before the next starts. */
    @SuppressLint("MissingPermission")
    private fun writeNextSubscription(g: BluetoothGatt) {
        val (characteristic, value) = subscriptions.removeFirstOrNull() ?: run {
            ready.complete(Unit)
            return
        }
        g.setCharacteristicNotification(characteristic, true)
        val cccd = characteristic.getDescriptor(UUID.fromString(CCC_DESCRIPTOR_UUID))
        if (cccd == null || !writeCccd(g, cccd, value)) {
            ready.completeExceptionally(
                IllegalStateException("could not enable notifications on ${characteristic.uuid}"),
            )
        }
    }

    private fun route(uuid: UUID, value: ByteArray) {
        when (uuid) {
            treadmillData?.uuid -> {
                Log.d(TAG, "FTMS notify <- ${hex(value)}")
                _notifications.tryEmit(value)
            }
            controlPoint?.uuid -> handleAnswer(value)
            else -> Log.w(TAG, "FTMS bytes from unexpected characteristic $uuid")
        }
    }

    private fun handleAnswer(value: ByteArray) {
        Log.i(TAG, "FTMS answer <- ${hex(value)}")
        val response = Ftms.parseResponse(value) ?: return
        val waiting = answer
        if (waiting != null && !waiting.isCompleted) {
            waiting.complete(response)
        } else {
            _responses.tryEmit(response)
        }
    }

    private val callback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            Log.i(TAG, "FTMS connection state: status=$status newState=$newState")
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    linked.complete(Unit)
                    g.discoverServices()
                }

                BluetoothProfile.STATE_DISCONNECTED -> {
                    _connectionState.value = ConnectionState.DISCONNECTED
                    val lost = IllegalStateException("the FTMS device disconnected (status $status)")
                    linked.completeExceptionally(lost)
                    ready.completeExceptionally(lost)
                    answer?.completeExceptionally(lost)
                    writeDone?.completeExceptionally(lost)
                    unlinked?.complete(Unit)
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            Log.i(TAG, "FTMS services discovered: status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                ready.completeExceptionally(IllegalStateException("services could not be read (status $status)"))
                return
            }
            val service = g.getService(UUID.fromString(Ftms.SERVICE))
            if (service == null) {
                ready.completeExceptionally(IllegalStateException("this device does not support FTMS (0x1826)"))
                return
            }
            val tm = service.getCharacteristic(UUID.fromString(Ftms.TREADMILL_DATA))
            val cp = service.getCharacteristic(UUID.fromString(Ftms.CONTROL_POINT))
            if (tm == null || cp == null) {
                ready.completeExceptionally(
                    IllegalStateException("this FTMS device has no treadmill data or control point"),
                )
                return
            }
            if ((cp.properties and (BluetoothGattCharacteristic.PROPERTY_WRITE or
                        BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE)) == 0
            ) {
                ready.completeExceptionally(IllegalStateException("the control point cannot be written"))
                return
            }

            controlPoint = cp
            treadmillData = tm
            subscriptions.clear()
            subscriptions.addLast(tm to BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            val cpValue = if ((cp.properties and BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
            } else {
                BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
            }
            subscriptions.addLast(cp to cpValue)
            writeNextSubscription(g)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            Log.i(TAG, "FTMS descriptor write: ${descriptor.characteristic.uuid} status=$status")
            if (status != BluetoothGatt.GATT_SUCCESS) {
                ready.completeExceptionally(IllegalStateException("could not subscribe (status $status)"))
                return
            }
            writeNextSubscription(g)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
            writeDone?.complete(status)
        }

        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
            status: Int,
        ) {
            readDone?.complete(if (status == BluetoothGatt.GATT_SUCCESS) value else null)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int,
        ) {
            readDone?.complete(if (status == BluetoothGatt.GATT_SUCCESS) characteristic.value else null)
        }

        override fun onCharacteristicChanged(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray,
        ) {
            route(characteristic.uuid, value)
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            characteristic.value?.let { route(characteristic.uuid, it) }
        }
    }

    private fun hex(b: ByteArray?): String = b?.joinToString("") { "%02x".format(it) } ?: "null"

    companion object {
        const val CCC_DESCRIPTOR_UUID = "00002902-0000-1000-8000-00805f9b34fb"
        const val MAX_COMMAND_BYTES = 20
        const val CONNECT_TIMEOUT_MILLIS = 15_000L
        const val READY_TIMEOUT_MILLIS = 5_000L
        const val WRITE_TIMEOUT_MILLIS = 2_000L
        const val RESPONSE_TIMEOUT_MILLIS = 3_000L
        const val DISCONNECT_TIMEOUT_MILLIS = 3_000L
    }
}

private const val TAG = "ofit-ftms"