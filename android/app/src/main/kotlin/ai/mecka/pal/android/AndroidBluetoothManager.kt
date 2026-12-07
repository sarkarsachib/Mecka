package ai.mecka.pal.android

import ai.mecka.pal.BluetoothApi
import ai.mecka.pal.BluetoothDevice
import ai.mecka.security.SecurityManager
import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager as PlatformBluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import timber.log.Timber
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Android implementation of [BluetoothApi] (docs/PAL_INTERFACES.md §3).
 *
 * Handles discovery, earbud authentication (delegated to
 * [SecurityManager.validateEarbudAuthentication]) and connection state for
 * headsets/earbuds.
 */
class AndroidBluetoothManager(
    private val context: Context,
    private val securityManager: SecurityManager
) : BluetoothApi {

    private val platformManager: PlatformBluetoothManager? by lazy {
        context.getSystemService(Context.BLUETOOTH_SERVICE) as? PlatformBluetoothManager
    }

    private val adapter: BluetoothAdapter? get() = platformManager?.adapter

    private val discovered = ConcurrentHashMap<String, BluetoothDevice>()
    private val connectedMacs = ConcurrentHashMap.newKeySet<String>()

    private val discoveryCallback = AtomicBoolean(false)
    private var pendingCallback: ((List<BluetoothDevice>) -> Unit)? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothDevice_ACTION_FOUND -> {
                    val device = intent.getParcelableExtra(android.bluetooth.BluetoothDevice.EXTRA_DEVICE)
                        as? android.bluetooth.BluetoothDevice ?: return
                    val mac = device.address ?: return
                    val name = safeName(device) ?: "Unknown device"
                    val type = deviceTypeOf(device)
                    discovered[mac] = BluetoothDevice(
                        id = mac,
                        name = name,
                        macAddress = mac,
                        deviceType = type,
                        isConnected = connectedMacs.contains(mac),
                        batteryLevel = null
                    )
                    Timber.d("Discovered $name ($mac) type=$type")
                }

                BluetoothAdapter.ACTION_DISCOVERY_FINISHED -> {
                    if (discoveryCallback.compareAndSet(true, false)) {
                        val devices = discovered.values.toList()
                        pendingCallback?.invoke(devices)
                        pendingCallback = null
                    }
                }

                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (state == BluetoothAdapter.STATE_OFF) {
                        connectedMacs.clear()
                    }
                }

                android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED -> {
                    intent.getParcelableExtra<android.bluetooth.BluetoothDevice>(
                        android.bluetooth.BluetoothDevice.EXTRA_DEVICE
                    )?.address?.let { connectedMacs.add(it) }
                }

                android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    intent.getParcelableExtra<android.bluetooth.BluetoothDevice>(
                        android.bluetooth.BluetoothDevice.EXTRA_DEVICE
                    )?.address?.let { connectedMacs.remove(it) }
                }
            }
        }
    }

    private var registered = false

    fun initialize(): Boolean {
        if (!registered) {
            val filter = IntentFilter().apply {
                addAction(BluetoothDevice_ACTION_FOUND)
                addAction(BluetoothAdapter.ACTION_DISCOVERY_FINISHED)
                addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
                addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_CONNECTED)
                addAction(android.bluetooth.BluetoothDevice.ACTION_ACL_DISCONNECTED)
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
                } else {
                    context.registerReceiver(receiver, filter)
                }
                registered = true
            } catch (e: Exception) {
                Timber.e(e, "Unable to register Bluetooth receiver")
                return false
            }
        }
        // Seed the connected set from the bonded device list.
        bondedDevices().forEach { device ->
            if (isConnected(device)) device.address?.let { connectedMacs.add(it) }
        }
        return true
    }

    fun shutdown() {
        if (registered) {
            try {
                context.unregisterReceiver(receiver)
            } catch (e: Exception) {
                Timber.e(e, "Unable to unregister Bluetooth receiver")
            }
            registered = false
        }
        pendingCallback = null
        discoveryCallback.set(false)
    }

    override fun discoverDevices(timeout: Long, callback: (List<BluetoothDevice>) -> Unit) {
        val btAdapter = adapter
        if (btAdapter == null || !btAdapter.isEnabled) {
            Timber.w("Bluetooth unavailable or disabled")
            callback(emptyList())
            return
        }
        if (!hasScanPermission()) {
            Timber.w("Missing BLUETOOTH_SCAN permission")
            callback(emptyList())
            return
        }

        discovered.clear()
        bondedDevices().forEach { device ->
            val mac = device.address ?: return@forEach
            discovered[mac] = BluetoothDevice(
                id = mac,
                name = safeName(device) ?: "Unknown device",
                macAddress = mac,
                deviceType = deviceTypeOf(device),
                isConnected = connectedMacs.contains(mac)
            )
        }

        pendingCallback = callback
        discoveryCallback.set(true)

        if (!btAdapter.startDiscovery()) {
            discoveryCallback.set(false)
            pendingCallback = null
            callback(discovered.values.toList())
            return
        }

        if (timeout > 0) {
            android.os.Handler(context.mainLooper).postDelayed({
                if (discoveryCallback.compareAndSet(true, false)) {
                    try {
                        btAdapter.cancelDiscovery()
                    } catch (e: Exception) {
                        Timber.e(e, "cancelDiscovery failed")
                    }
                    val devices = discovered.values.toList()
                    pendingCallback?.invoke(devices)
                    pendingCallback = null
                }
            }, timeout)
        }
    }

    override fun validateDevice(macAddress: String): Boolean =
        securityManager.validateEarbudAuthentication(macAddress)

    override fun connectDevice(macAddress: String, callback: (Boolean) -> Unit) {
        val device = adapter?.getRemoteDevice(macAddress)
        if (device == null) {
            Timber.w("Unknown Bluetooth device $macAddress")
            callback(false)
            return
        }
        if (!validateDevice(macAddress)) {
            Timber.w("Earbud $macAddress failed authentication")
            callback(false)
            return
        }
        // Bonding is the only connection primitive available without a GATT
        // profile; ACL connection then follows automatically.
        val connected = if (device.bondState == android.bluetooth.BluetoothDevice.BOND_BONDED) {
            isConnected(device)
        } else {
            try {
                device.createBond()
            } catch (e: Exception) {
                Timber.e(e, "createBond failed for $macAddress")
                false
            }
        }
        if (connected) connectedMacs.add(macAddress)
        callback(connected)
    }

    override fun disconnectDevice(macAddress: String) {
        // There is no public API to drop an ACL link; release our bookkeeping
        // and any bonded association so the device stops being used for audio.
        connectedMacs.remove(macAddress)
        val device = try {
            adapter?.getRemoteDevice(macAddress)
        } catch (e: IllegalArgumentException) {
            null
        }
        try {
            device?.let {
                val method = it.javaClass.getMethod("removeBond")
                method.invoke(it)
            }
        } catch (e: Exception) {
            Timber.d("removeBond unavailable for $macAddress: ${e.message}")
        }
    }

    override fun getConnectedDevices(): List<BluetoothDevice> {
        val btAdapter = adapter ?: return emptyList()
        if (!hasConnectPermission()) return emptyList()
        return try {
            btAdapter.bondedDevices.orEmpty().mapNotNull { device ->
                val mac = device.address ?: return@mapNotNull null
                if (!connectedMacs.contains(mac) && !isConnected(device)) return@mapNotNull null
                BluetoothDevice(
                    id = mac,
                    name = safeName(device) ?: "Unknown device",
                    macAddress = mac,
                    deviceType = deviceTypeOf(device),
                    isConnected = true
                )
            }
        } catch (e: SecurityException) {
            Timber.w("Missing permission to read bonded devices")
            emptyList()
        }
    }

    override fun sendData(macAddress: String, data: ByteArray): Boolean {
        // Sending arbitrary payloads requires a GATT/RFCOMM socket, which is
        // only meaningful while a profile connection is open.
        Timber.w("sendData to $macAddress is not supported without an open GATT connection")
        return false
    }

    fun isBluetoothEnabled(): Boolean = adapter?.isEnabled == true

    private fun bondedDevices(): Set<android.bluetooth.BluetoothDevice> {
        if (!hasConnectPermission()) return emptySet()
        return try {
            adapter?.bondedDevices.orEmpty()
        } catch (e: SecurityException) {
            emptySet()
        }
    }

    private fun isConnected(device: android.bluetooth.BluetoothDevice): Boolean {
        val manager = platformManager ?: return false
        return try {
            manager.getConnectionState(device, BluetoothProfile.HEADSET) ==
                BluetoothProfile.STATE_CONNECTED ||
                manager.getConnectionState(device, BluetoothProfile.A2DP) ==
                BluetoothProfile.STATE_CONNECTED
        } catch (e: SecurityException) {
            false
        }
    }

    private fun safeName(device: android.bluetooth.BluetoothDevice): String? = try {
        device.name
    } catch (e: SecurityException) {
        null
    }

    private fun deviceTypeOf(device: android.bluetooth.BluetoothDevice): String = try {
        when (device.bluetoothClass?.deviceClass) {
            android.bluetooth.BluetoothClass.Device.AUDIO_VIDEO_HEADPHONES,
            android.bluetooth.BluetoothClass.Device.AUDIO_VIDEO_WEARABLE_HEADSET,
            android.bluetooth.BluetoothClass.Device.AUDIO_VIDEO_HANDSFREE -> "earbud"
            else -> "bluetooth"
        }
    } catch (e: SecurityException) {
        "bluetooth"
    }

    private fun hasScanPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
            PackageManager.PERMISSION_GRANTED

    private fun hasConnectPermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.S ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
            PackageManager.PERMISSION_GRANTED

    private companion object {
        const val BluetoothDevice_ACTION_FOUND = "android.bluetooth.device.action.FOUND"
    }
}
