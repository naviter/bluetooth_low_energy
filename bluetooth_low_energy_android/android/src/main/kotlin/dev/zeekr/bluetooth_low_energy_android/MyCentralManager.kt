package dev.zeekr.bluetooth_low_energy_android

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothGattService
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.provider.Settings
import android.util.Log
import androidx.core.app.ActivityCompat
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.ContextCompat
import io.flutter.plugin.common.BinaryMessenger
import java.lang.reflect.Method
import java.util.concurrent.Executor

class MyCentralManager(context: Context, binaryMessenger: BinaryMessenger) : MyBluetoothLowEnergyManager(context),
    MyCentralManagerHostAPI {
    companion object {
        private const val WAITED_SCAN_DELAY_MS = 1_000L
        private const val SEEN_PATIENCE_MS = 1_000L // for the system to connect to a seen device by itself
        private const val SEEN_PAUSE_MS = 10_000L // after a direct connect to a seen device failed
        private const val WAITED_SCAN_RESTART_MS = 20 * 60 * 1_000L // Android stops serving a scan after 30 minutes
    }

    private val mAPI: MyCentralManagerFlutterAPI

    private val mScanCallback: ScanCallback by lazy { MyScanCallback(this) }
    private val mBluetoothGattCallback: BluetoothGattCallback by lazy { MyBluetoothGattCallback(this, executor) }

    private var mDiscovering: Boolean

    // devices the system waits for, see [scanForWaited]
    private val mWaited = mutableSetOf<String>()

    // waited devices that the scan has seen and we connect to directly
    private val mSeen = mutableSetOf<String>()
    private val mHandler = Handler(Looper.getMainLooper())
    private val mScanForWaited = Runnable { scanForWaited() }
    private val mWaitedScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            executor.execute { onWaitedSeen(result.device) }
        }

        override fun onScanFailed(errorCode: Int) {
            Log.w("MyCentralManager", "The scan for waited devices failed: $errorCode")
        }
    }

    private val mDevices: MutableMap<String, BluetoothDevice>
    private val mGATTs: MutableMap<String, BluetoothGatt>
    private val mCharacteristics: MutableMap<String, MutableMap<Long, BluetoothGattCharacteristic>>
    private val mDescriptors: MutableMap<String, MutableMap<Long, BluetoothGattDescriptor>>

    private var mAuthorizeCallback: ((Result<Boolean>) -> Unit)?
    private var mStartDiscoveryCallback: ((Result<Unit>) -> Unit)?
    private val mConnectCallbacks: MutableMap<String, (Result<Unit>) -> Unit>
    private val mDisconnectCallbacks: MutableMap<String, (Result<Unit>) -> Unit>
    private val mRequestMtuCallbacks: MutableMap<String, (Result<Long>) -> Unit>
    private val mReadRssiCallbacks: MutableMap<String, (Result<Long>) -> Unit>
    private val mDiscoverServicesCallbacks: MutableMap<String, (Result<List<MyGATTServiceArgs>>) -> Unit>
    private val mReadCharacteristicCallbacks: MutableMap<String, MutableMap<Long, (Result<ByteArray>) -> Unit>>
    private val mWriteCharacteristicCallbacks: MutableMap<String, MutableMap<Long, (Result<Unit>) -> Unit>>
    private val mReadDescriptorCallbacks: MutableMap<String, MutableMap<Long, (Result<ByteArray>) -> Unit>>
    private val mWriteDescriptorCallbacks: MutableMap<String, MutableMap<Long, (Result<Unit>) -> Unit>>

    init {
        mAPI = MyCentralManagerFlutterAPI(binaryMessenger)

        mDiscovering = false

        mDevices = mutableMapOf()
        mGATTs = mutableMapOf()
        mCharacteristics = mutableMapOf()
        mDescriptors = mutableMapOf()

        mAuthorizeCallback = null
        mStartDiscoveryCallback = null
        mConnectCallbacks = mutableMapOf()
        mDisconnectCallbacks = mutableMapOf()
        mRequestMtuCallbacks = mutableMapOf()
        mReadRssiCallbacks = mutableMapOf()
        mDiscoverServicesCallbacks = mutableMapOf()
        mReadCharacteristicCallbacks = mutableMapOf()
        mWriteCharacteristicCallbacks = mutableMapOf()
        mReadDescriptorCallbacks = mutableMapOf()
        mWriteDescriptorCallbacks = mutableMapOf()
    }

    private val permissions: Array<String>
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(android.Manifest.permission.BLUETOOTH_SCAN, android.Manifest.permission.BLUETOOTH_CONNECT)
        } else {
            arrayOf(
                android.Manifest.permission.ACCESS_COARSE_LOCATION, android.Manifest.permission.ACCESS_FINE_LOCATION
            )
        }
    private val manager
        get() = ContextCompat.getSystemService(
            context, BluetoothManager::class.java
        ) as BluetoothManager
    private val adapter get() = manager.adapter as BluetoothAdapter
    private val scanner: BluetoothLeScanner get() = adapter.bluetoothLeScanner
    private val executor get() = ContextCompat.getMainExecutor(context) as Executor

    override fun initialize(): MyCentralManagerArgs {
        if (mDiscovering) {
            stopDiscovery()
        }

        for (gatt in mGATTs.values) {
            gatt.disconnect()
            gatt.close()
        }

        mDevices.clear()
        mGATTs.clear()
        mCharacteristics.clear()
        mDescriptors.clear()

        mAuthorizeCallback = null
        mStartDiscoveryCallback = null
        mConnectCallbacks.clear()
        mSeen.clear()
        scanForWaited()
        mDisconnectCallbacks.clear()
        mRequestMtuCallbacks.clear()
        mReadRssiCallbacks.clear()
        mDiscoverServicesCallbacks.clear()
        mReadCharacteristicCallbacks.clear()
        mWriteCharacteristicCallbacks.clear()
        mReadDescriptorCallbacks.clear()
        mWriteDescriptorCallbacks.clear()

        val enableNotificationValue = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val enableIndicationValue = BluetoothGattDescriptor.ENABLE_INDICATION_VALUE
        val disableNotificationValue = BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
        return MyCentralManagerArgs(enableNotificationValue, enableIndicationValue, disableNotificationValue)
    }

    override fun getState(): MyBluetoothLowEnergyStateArgs {
        val supported = context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        return if (supported) {
            val authorized = permissions.all { permission ->
                ActivityCompat.checkSelfPermission(
                    context, permission
                ) == PackageManager.PERMISSION_GRANTED
            }
            return if (authorized) adapter.state.toBluetoothLowEnergyStateArgs()
            else MyBluetoothLowEnergyStateArgs.UNAUTHORIZED
        } else MyBluetoothLowEnergyStateArgs.UNSUPPORTED
    }

    override fun authorize(callback: (Result<Boolean>) -> Unit) {
        try {
            ActivityCompat.requestPermissions(activity, permissions, AUTHORIZE_CODE)
            mAuthorizeCallback = callback
        } catch (e: Throwable) {
            callback(Result.failure(e))
        }
    }

    override fun showAppSettings() {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS)
        intent.data = Uri.fromParts("package", activity.packageName, null)
        val options = ActivityOptionsCompat.makeBasic().toBundle()
        ActivityCompat.startActivity(activity, intent, options)
    }

    override fun startDiscovery(serviceUUIDsArgs: List<String>, callback: (Result<Unit>) -> Unit) {
        try {
            val filters = mutableListOf<ScanFilter>()
            for (serviceUuidArgs in serviceUUIDsArgs) {
                val serviceUUID = ParcelUuid.fromString(serviceUuidArgs)
                val filter = ScanFilter.Builder().setServiceUuid(serviceUUID).build()
                filters.add(filter)
            }
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
            scanner.startScan(filters, settings, mScanCallback)
            executor.execute { onScanSucceeded() }
            mStartDiscoveryCallback = callback
        } catch (e: Throwable) {
            callback(Result.failure(e))
        }
    }

    override fun stopDiscovery() {
        scanner.stopScan(mScanCallback)
        mDiscovering = false
    }

    override fun connect(addressArgs: String, autoConnectArgs: Boolean, callback: (Result<Unit>) -> Unit) {
        try {
            // A device that no scan has found yet is known by its address.
            val device = mDevices[addressArgs] ?: adapter.getRemoteDevice(addressArgs)
            endGATT(addressArgs, "a new connect replaced it")
            // Add to bluetoothGATTs cache.
            mGATTs[addressArgs] = connectGATT(device, autoConnectArgs)
            mConnectCallbacks[addressArgs] = callback
            if (autoConnectArgs) {
                mWaited.add(addressArgs)
                scheduleScanForWaited()
            }
        } catch (e: Throwable) {
            callback(Result.failure(e))
        }
    }

    private fun connectGATT(device: BluetoothDevice, autoConnect: Boolean): BluetoothGatt {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val transport = BluetoothDevice.TRANSPORT_LE
            return device.connectGatt(context, autoConnect, mBluetoothGattCallback, transport)
        }
        return try {
            // From Android LOLLIPOP (21) the transport types exists, but it is private
            // have to use reflection to call it for TRANSPORT_LE
            val connectGattMethod: Method = device.javaClass.getDeclaredMethod(
                "connectGatt",
                Context::class.java,
                Boolean::class.javaPrimitiveType,
                BluetoothGattCallback::class.java,
                Int::class.javaPrimitiveType
            )
            connectGattMethod.isAccessible = true
            connectGattMethod.invoke(
                device, context, autoConnect, mBluetoothGattCallback, 2 /* TRANSPORT_LE */
            ) as BluetoothGatt
        } catch (ex: Exception) {
            // fall back to default method if reflection fails
            device.connectGatt(context, autoConnect, mBluetoothGattCallback)
        }
    }

    // Android does not always connect to a device that it waits for: at a restart it can forget whether the
    // address is public or random, and some devices with Android 9 often wait for ever. So a scan looks for the
    // device too, and we connect directly when it is seen. A scan with a filter also runs with the screen off.
    private fun scanForWaited() {
        mHandler.removeCallbacks(mScanForWaited)
        mWaited.retainAll(mConnectCallbacks.keys)
        try {
            scanner.stopScan(mWaitedScanCallback)
            if (mWaited.isEmpty()) {
                return
            }
            val filters = mWaited.map { ScanFilter.Builder().setDeviceAddress(it).build() }
            val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_POWER).build()
            scanner.startScan(filters, settings, mWaitedScanCallback)
            mHandler.postDelayed(mScanForWaited, WAITED_SCAN_RESTART_MS)
        } catch (e: Throwable) {
            Log.w("MyCentralManager", "No scan for waited devices: $e")
        }
    }

    // Android refuses a scan after five starts within 30 s: changes that come together share one.
    private fun scheduleScanForWaited() {
        mHandler.removeCallbacks(mScanForWaited)
        mHandler.postDelayed(mScanForWaited, WAITED_SCAN_DELAY_MS)
    }

    private fun onWaitedSeen(device: BluetoothDevice) {
        val addressArgs = device.address
        if (!mWaited.remove(addressArgs)) {
            return
        }
        scheduleScanForWaited()
        mDevices[addressArgs] = device
        // The system can connect at this very moment, and then two connects would cancel each other.
        ifStillWaiting(addressArgs, SEEN_PATIENCE_MS) {
            if (restartConnect(device, false)) {
                mSeen.add(addressArgs)
            }
        }
    }

    /** The device was seen, but the direct connect failed: it can be at the edge of the range. */
    private fun waitAgain(device: BluetoothDevice) {
        val addressArgs = device.address
        if (!restartConnect(device, true)) {
            return
        }
        ifStillWaiting(addressArgs, SEEN_PAUSE_MS) {
            mWaited.add(addressArgs)
            scheduleScanForWaited()
        }
    }

    /** Runs [action] after [delayMs], if the present connect still waits then. */
    private fun ifStillWaiting(addressArgs: String, delayMs: Long, action: () -> Unit) {
        val gatt = mGATTs[addressArgs]
        mHandler.postDelayed({
            if (mGATTs[addressArgs] === gatt && mConnectCallbacks.containsKey(addressArgs)) {
                action()
            }
        }, delayMs)
    }

    private fun restartConnect(device: BluetoothDevice, autoConnect: Boolean): Boolean {
        val addressArgs = device.address
        try {
            mGATTs[addressArgs]?.let {
                it.disconnect()
                it.close()
            }
            mGATTs[addressArgs] = connectGATT(device, autoConnect)
            return true
        } catch (e: Throwable) {
            endGATT(addressArgs, "the system could not go on waiting: $e")
            return false
        }
    }

    override fun disconnect(addressArgs: String, callback: (Result<Unit>) -> Unit) {
        try {
            val gatt = mGATTs[addressArgs] ?: throw IllegalArgumentException()
            // Android reports nothing when a connect is cancelled before the link is up.
            if (mConnectCallbacks.containsKey(addressArgs)) {
                endGATT(addressArgs, "it was cancelled")
                callback(Result.success(Unit))
                return
            }
            gatt.disconnect()
            mDisconnectCallbacks[addressArgs] = callback
        } catch (e: Throwable) {
            callback(Result.failure(e))
        }
    }

    override fun retrieveConnectedPeripherals(): List<MyPeripheralArgs> {
        // The `BluetoothProfile.GATT` and `BluetoothProfile.GATT_SERVER` return same devices.
        val devices = manager.getConnectedDevices(BluetoothProfile.GATT)
        val peripheralsArgs = devices.map { device ->
            val peripheralArgs = device.toPeripheralArgs()
            val addressArgs = peripheralArgs.addressArgs
            mDevices[addressArgs] = device
            return@map peripheralArgs
        }
        return peripheralsArgs
    }

    override fun requestMTU(addressArgs: String, mtuArgs: Long, callback: (Result<Long>) -> Unit) {
        try {
            val gatt = mGATTs[addressArgs] ?: throw IllegalArgumentException()
            val mtu = mtuArgs.toInt()
            val requesting = gatt.requestMtu(mtu)
            if (!requesting) {
                throw IllegalStateException()
            }
            mRequestMtuCallbacks[addressArgs] = callback
        } catch (e: Throwable) {
            callback(Result.failure(e))
        }
    }

    override fun requestConnectionPriority(addressArgs: String, priorityArgs: MyConnectionPriorityArgs) {
        val gatt = mGATTs[addressArgs] ?: throw IllegalArgumentException()
        val requesting = gatt.requestConnectionPriority(priorityArgs.toPriority())
        if (!requesting) {
            throw IllegalStateException()
        }
    }

    override fun readRSSI(addressArgs: String, callback: (Result<Long>) -> Unit) {
        try {
            val gatt = mGATTs[addressArgs] ?: throw IllegalArgumentException()
            val reading = gatt.readRemoteRssi()
            if (!reading) {
                throw IllegalStateException()
            }
            mReadRssiCallbacks[addressArgs] = callback
        } catch (e: Throwable) {
            callback(Result.failure(e))
        }
    }

    override fun discoverGATT(addressArgs: String, callback: (Result<List<MyGATTServiceArgs>>) -> Unit) {
        try {
            val gatt = mGATTs[addressArgs] ?: throw IllegalArgumentException()
            val discovering = gatt.discoverServices()
            if (!discovering) {
                throw IllegalStateException()
            }
            mDiscoverServicesCallbacks[addressArgs] = callback
        } catch (e: Throwable) {
            callback(Result.failure(e))
        }
    }

    override fun readCharacteristic(addressArgs: String, hashCodeArgs: Long, callback: (Result<ByteArray>) -> Unit) {
        try {
            val gatt = mGATTs[addressArgs] ?: throw IllegalArgumentException()
            val characteristic = retrieveCharacteristic(addressArgs, hashCodeArgs)
            val reading = gatt.readCharacteristic(characteristic)
            if (!reading) {
                throw IllegalStateException()
            }
            val callbacks = mReadCharacteristicCallbacks.getOrPut(addressArgs) { mutableMapOf() }
            callbacks[hashCodeArgs] = callback
        } catch (e: Throwable) {
            callback(Result.failure(e))
        }
    }

    override fun writeCharacteristic(
        addressArgs: String,
        hashCodeArgs: Long,
        valueArgs: ByteArray,
        typeArgs: MyGATTCharacteristicWriteTypeArgs,
        callback: (Result<Unit>) -> Unit
    ) {
        try {
            val gatt = mGATTs[addressArgs] ?: throw IllegalArgumentException()
            val characteristic = retrieveCharacteristic(addressArgs, hashCodeArgs)
            val type = typeArgs.toType()
            val writing = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val code = gatt.writeCharacteristic(characteristic, valueArgs, type)
                code == BluetoothStatusCodes.SUCCESS
            } else { // TODO: remove this when minSdkVersion >= 33
                characteristic.value = valueArgs
                characteristic.writeType = type
                gatt.writeCharacteristic(characteristic)
            }
            if (!writing) {
                throw IllegalStateException()
            }
            val callbacks = mWriteCharacteristicCallbacks.getOrPut(addressArgs) { mutableMapOf() }
            callbacks[hashCodeArgs] = callback
        } catch (e: Throwable) {
            callback(Result.failure(e))
        }
    }

    override fun setCharacteristicNotification(addressArgs: String, hashCodeArgs: Long, enableArgs: Boolean) {
        val gatt = mGATTs[addressArgs] ?: throw IllegalArgumentException()
        val characteristic = retrieveCharacteristic(addressArgs, hashCodeArgs)
        val notifying = gatt.setCharacteristicNotification(characteristic, enableArgs)
        if (!notifying) {
            throw IllegalStateException()
        }
    }

    override fun readDescriptor(addressArgs: String, hashCodeArgs: Long, callback: (Result<ByteArray>) -> Unit) {
        try {
            val gatt = mGATTs[addressArgs] ?: throw IllegalArgumentException()
            val descriptor = retrieveDescriptor(addressArgs, hashCodeArgs)
            val reading = gatt.readDescriptor(descriptor)
            if (!reading) {
                throw IllegalStateException()
            }
            val callbacks = mReadDescriptorCallbacks.getOrPut(addressArgs) { mutableMapOf() }
            callbacks[hashCodeArgs] = callback
        } catch (e: Throwable) {
            callback(Result.failure(e))
        }
    }

    override fun writeDescriptor(
        addressArgs: String, hashCodeArgs: Long, valueArgs: ByteArray, callback: (Result<Unit>) -> Unit
    ) {
        try {
            val gatt = mGATTs[addressArgs] ?: throw IllegalArgumentException()
            val descriptor = retrieveDescriptor(addressArgs, hashCodeArgs)
            val writing = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val code = gatt.writeDescriptor(descriptor, valueArgs)
                code == BluetoothStatusCodes.SUCCESS
            } else { // TODO: remove this when minSdkVersion >= 33
                descriptor.value = valueArgs
                gatt.writeDescriptor(descriptor)
            }
            if (!writing) {
                throw IllegalStateException()
            }
            val callbacks = mWriteDescriptorCallbacks.getOrPut(addressArgs) { mutableMapOf() }
            callbacks[hashCodeArgs] = callback
        } catch (e: Throwable) {
            callback(Result.failure(e))
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != BluetoothAdapter.ACTION_STATE_CHANGED) {
            return
        }
        val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.STATE_OFF)
        val stateArgs = state.toBluetoothLowEnergyStateArgs()
        mAPI.onStateChanged(stateArgs) {}
        // Some phones report no disconnect when Bluetooth goes off, and calls to such a link never end.
        if (state == BluetoothAdapter.STATE_OFF) {
            for (gatt in mGATTs.values.toList()) {
                onDisconnected(gatt, "Bluetooth is off")
            }
        }
    }

    /** Ends a connect or a link without waiting for the system, which reports nothing more about it. */
    private fun endGATT(addressArgs: String, reason: String) {
        val gatt = mGATTs[addressArgs] ?: return
        gatt.disconnect()
        onDisconnected(gatt, reason)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, results: IntArray
    ): Boolean {
        if (requestCode != AUTHORIZE_CODE) {
            return false
        }
        val callback = mAuthorizeCallback ?: return false
        mAuthorizeCallback = null
        val authorized =
            permissions.contentEquals(this.permissions) && results.all { r -> r == PackageManager.PERMISSION_GRANTED }
        callback(Result.success(authorized))
        return true
    }

    private fun onScanSucceeded() {
        mDiscovering = true
        val callback = mStartDiscoveryCallback ?: return
        mStartDiscoveryCallback = null
        callback(Result.success(Unit))
    }

    fun onScanFailed(errorCode: Int) {
        val callback = mStartDiscoveryCallback ?: return
        mStartDiscoveryCallback = null
        val error = IllegalStateException("Start discovery failed with error code: $errorCode")
        callback(Result.failure(error))
    }

    fun onScanResult(result: ScanResult) {
        val device = result.device
        val peripheralArgs = device.toPeripheralArgs()
        val addressArgs = peripheralArgs.addressArgs
        val rssiArgs = result.rssi.args
        val advertisementArgs = result.toAdvertisementArgs()
        mDevices[addressArgs] = device
        mAPI.onDiscovered(peripheralArgs, rssiArgs, advertisementArgs) {}
    }

    fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
        val device = gatt.device
        val addressArgs = device.address
        // A late answer to a connect that was given up says nothing about the present one.
        if (mGATTs[addressArgs] !== gatt) {
            gatt.disconnect()
            gatt.close()
            return
        }
        val wasSeen = mSeen.remove(addressArgs)
        if (newState == BluetoothProfile.STATE_DISCONNECTED) {
            if (wasSeen && mConnectCallbacks.containsKey(addressArgs)) {
                Log.w("MyCentralManager", "A waited device was seen, but the connect failed: ${status.toReason()}")
                waitAgain(device)
            } else {
                onDisconnected(gatt, status.toReason(), status)
            }
            return
        }
        // check connect callback.
        val connectCallback = mConnectCallbacks.remove(addressArgs)
        if (mWaited.remove(addressArgs)) {
            scheduleScanForWaited()
        }
        if (connectCallback != null) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                connectCallback(Result.success(Unit))
            } else {
                connectCallback(Result.failure(IllegalStateException("Connect failed: ${status.toReason()}")))
            }
        }
        // invoke connection state changed event.
        mAPI.onConnectionStateChanged(device.toPeripheralArgs(), newState.toConnectionStateArgs(), null) {}
    }

    private fun Int.toReason(): String = when (this) {
        BluetoothGatt.GATT_SUCCESS -> "status 0"
        8 -> "status 8, no answer from the device"
        19 -> "status 19, ended by the device"
        22 -> "status 22, ended by this phone"
        else -> "status $this"
    }

    private fun onDisconnected(gatt: BluetoothGatt, reason: String, status: Int = BluetoothGatt.GATT_SUCCESS) {
        val device = gatt.device
        val addressArgs = device.address
        gatt.close()
        mGATTs.remove(addressArgs)
        mSeen.remove(addressArgs)
        mCharacteristics.remove(addressArgs)
        mDescriptors.remove(addressArgs)
        val error = IllegalStateException("GATT is disconnected: $reason")
        val requestMtuCallback = mRequestMtuCallbacks.remove(addressArgs)
        if (requestMtuCallback != null) {
            requestMtuCallback(Result.failure(error))
        }
        val readRssiCallback = mReadRssiCallbacks.remove(addressArgs)
        if (readRssiCallback != null) {
            readRssiCallback(Result.failure(error))
        }
        val discoverServicesCallback = mDiscoverServicesCallbacks.remove(addressArgs)
        if (discoverServicesCallback != null) {
            discoverServicesCallback(Result.failure(error))
        }
        val readCharacteristicCallbacks = mReadCharacteristicCallbacks.remove(addressArgs)
        if (readCharacteristicCallbacks != null) {
            val callbacks = readCharacteristicCallbacks.values
            for (callback in callbacks) {
                callback(Result.failure(error))
            }
        }
        val writeCharacteristicCallbacks = mWriteCharacteristicCallbacks.remove(addressArgs)
        if (writeCharacteristicCallbacks != null) {
            val callbacks = writeCharacteristicCallbacks.values
            for (callback in callbacks) {
                callback(Result.failure(error))
            }
        }
        val readDescriptorCallbacks = mReadDescriptorCallbacks.remove(addressArgs)
        if (readDescriptorCallbacks != null) {
            val callbacks = readDescriptorCallbacks.values
            for (callback in callbacks) {
                callback(Result.failure(error))
            }
        }
        val writeDescriptorCallbacks = mWriteDescriptorCallbacks.remove(addressArgs)
        if (writeDescriptorCallbacks != null) {
            val callbacks = writeDescriptorCallbacks.values
            for (callback in callbacks) {
                callback(Result.failure(error))
            }
        }
        // check connect callback.
        mConnectCallbacks.remove(addressArgs)?.invoke(Result.failure(IllegalStateException("Connect failed: $reason")))
        if (mWaited.remove(addressArgs)) {
            scheduleScanForWaited()
        }
        // check disconnect callback.
        val disconnectCallback = mDisconnectCallbacks.remove(addressArgs)
        if (disconnectCallback != null) {
            if (status == BluetoothGatt.GATT_SUCCESS) {
                disconnectCallback(Result.success(Unit))
            } else {
                val error = IllegalStateException("Disconnect failed with status: $status")
                disconnectCallback(Result.failure(error))
            }
        }
        // invoke connection state changed event.
        val peripheralArgs = device.toPeripheralArgs()
        mAPI.onConnectionStateChanged(peripheralArgs, MyConnectionStateArgs.DISCONNECTED, reason) {}
    }

    fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
        val device = gatt.device
        val addressArgs = device.address
        val result = if (status == BluetoothGatt.GATT_SUCCESS) {
            val peripheralArgs = device.toPeripheralArgs()
            val mtuArgs = mtu.args
            mAPI.onMTUChanged(peripheralArgs, mtuArgs) {}
            Result.success(mtuArgs)
        } else {
            val error = IllegalStateException("Read RSSI failed with status: $status")
            Result.failure(error)
        }
        val callback = mRequestMtuCallbacks.remove(addressArgs) ?: return
        callback(result)
    }

    fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
        val device = gatt.device
        val addressArgs = device.address
        val callback = mReadRssiCallbacks.remove(addressArgs) ?: return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            val rssiArgs = rssi.args
            callback(Result.success(rssiArgs))
        } else {
            val error = IllegalStateException("Read RSSI failed with status: $status")
            callback(Result.failure(error))
        }
    }

    fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
        val device = gatt.device
        val addressArgs = device.address
        val callback = mDiscoverServicesCallbacks.remove(addressArgs) ?: return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            val services = gatt.services
            for (service in services) {
                addService(addressArgs, service)
            }
            val servicesArgs = services.map { it.toArgs() }
            callback(Result.success(servicesArgs))
        } else {
            val error = IllegalStateException("Discover GATT failed with status: $status")
            callback(Result.failure(error))
        }
    }

    fun onCharacteristicRead(
        gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int, value: ByteArray
    ) {
        val device = gatt.device
        val addressArgs = device.address
        val hashCodeArgs = characteristic.hashCode.args
        val callbacks = mReadCharacteristicCallbacks[addressArgs] ?: return
        val callback = callbacks.remove(hashCodeArgs) ?: return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            callback(Result.success(value))
        } else {
            val error = IllegalStateException("Read characteristic failed with status: $status.")
            callback(Result.failure(error))
        }
    }

    fun onCharacteristicWrite(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, status: Int) {
        val device = gatt.device
        val addressArgs = device.address
        val hashCodeArgs = characteristic.hashCode.args
        val callbacks = mWriteCharacteristicCallbacks[addressArgs] ?: return
        val callback = callbacks.remove(hashCodeArgs) ?: return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            callback(Result.success(Unit))
        } else {
            val error = IllegalStateException("Write characteristic failed with status: $status.")
            callback(Result.failure(error))
        }
    }

    fun onCharacteristicChanged(gatt: BluetoothGatt, characteristic: BluetoothGattCharacteristic, value: ByteArray) {
        val device = gatt.device
        val peripheralArgs = device.toPeripheralArgs()
        val characteristicArgs = characteristic.toArgs()
        mAPI.onCharacteristicNotified(peripheralArgs, characteristicArgs, value) {}
    }

    fun onDescriptorRead(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int, value: ByteArray) {
        val device = gatt.device
        val addressArgs = device.address
        val hashCodeArgs = descriptor.hashCode.args
        val callbacks = mReadDescriptorCallbacks[addressArgs] ?: return
        val callback = callbacks.remove(hashCodeArgs) ?: return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            callback(Result.success(value))
        } else {
            val error = IllegalStateException("Read descriptor failed with status: $status.")
            callback(Result.failure(error))
        }
    }

    fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
        val device = gatt.device
        val addressArgs = device.address
        val hashCodeArgs = descriptor.hashCode.args
        val callbacks = mWriteDescriptorCallbacks[addressArgs] ?: return
        val callback = callbacks.remove(hashCodeArgs) ?: return
        if (status == BluetoothGatt.GATT_SUCCESS) {
            callback(Result.success(Unit))
        } else {
            val error = IllegalStateException("Write descriptor failed with status: $status.")
            callback(Result.failure(error))
        }
    }

    private fun addService(addressArgs: String, service: BluetoothGattService) {
        val includedServices = service.includedServices
        for (includedService in includedServices) {
            addService(addressArgs, includedService)
        }
        for (characteristic in service.characteristics) {
            for (descriptor in characteristic.descriptors) {
                val descriptors = mDescriptors.getOrPut(addressArgs) { mutableMapOf() }
                descriptors[descriptor.hashCode.args] = descriptor
            }
            val characteristics = mCharacteristics.getOrPut(addressArgs) { mutableMapOf() }
            characteristics[characteristic.hashCode.args] = characteristic
        }
    }

    private fun retrieveCharacteristic(addressArgs: String, hashCodeArgs: Long): BluetoothGattCharacteristic {
        val characteristics = mCharacteristics[addressArgs] ?: throw IllegalArgumentException()
        return characteristics[hashCodeArgs] ?: throw IllegalArgumentException()
    }

    private fun retrieveDescriptor(addressArgs: String, hashCodeArgs: Long): BluetoothGattDescriptor {
        val descriptors = mDescriptors[addressArgs] ?: throw IllegalArgumentException()
        return descriptors[hashCodeArgs] ?: throw IllegalArgumentException()
    }
}
