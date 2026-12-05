package com.pianoloop.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.WebChromeClient
import android.webkit.WebView
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

/**
 * PianoLoop Android shell.
 *
 * The synth + UI are the existing Web Audio app, loaded in a WebView. MIDI is a full native
 * **BLE-MIDI client implemented directly on BluetoothGatt** (NOT Android's MidiManager), so we can
 * call requestConnectionPriority(HIGH) — the fast connection interval this keyboard needs to stay
 * connected, the same thing iOS CoreMIDI does and that MidiManager/Web Bluetooth don't expose.
 * Decoded MIDI is pushed to the page via window.__nativeMidi(status, d1, d2).
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private val main = Handler(Looper.getMainLooper())

    // BLE-MIDI profile UUIDs
    private val MIDI_SERVICE: UUID = UUID.fromString("03b80e5a-ede8-4b33-a751-6ce34ec4c700")
    private val MIDI_CHAR: UUID = UUID.fromString("7772e5db-3868-4112-a1a9-f2669d106bf3")
    private val CCCD: UUID = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")

    private val PERM_BT = 42
    private val PERM_MIC = 43

    private var scanner: BluetoothLeScanner? = null
    private var scanCb: ScanCallback? = null
    private val found = LinkedHashMap<String, BluetoothDevice>()
    private var scanning = false

    private var gatt: BluetoothGatt? = null
    private var midiChar: BluetoothGattCharacteristic? = null
    private var lastDevice: BluetoothDevice? = null
    private var wantConnected = false          // user intends to be connected (controls auto-reconnect)
    private var reconnectTries = 0
    private var lastDrop = -1                   // last BLE disconnect status code (for diagnosis)
    private var pendingWebPerm: PermissionRequest? = null

    // ---- MIDI OUT to another on-device app (e.g. World Piano), via Android's inter-app MIDI ----
    private var midiManager: MidiManager? = null
    private var midiOutDevice: MidiDevice? = null
    private var midiOutPort: MidiInputPort? = null

    private val KA = byteArrayOf(0x80.toByte(), 0x80.toByte(), 0xFE.toByte()) // BLE-MIDI Active Sensing
    // MIDI-spec keepalive rate: a real host streams Active Sensing at least every 300ms. We send ~280ms,
    // the way an app like Piano World keeps a device alive (our old 2s was far too sparse).
    private val KA_MS = 280L
    private val keepalive = object : Runnable {
        override fun run() { writeKeepalive(); main.postDelayed(this, KA_MS) }
    }

    private val PAGE_URL = "https://drerchi.github.io/pianoloop/"

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        web = WebView(this)
        web.layoutParams = ViewGroup.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        setContentView(web)
        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            builtInZoomControls = false
            setSupportZoom(false)
        }
        WebView.setWebContentsDebuggingEnabled(true)
        web.webChromeClient = object : WebChromeClient() {
            override fun onPermissionRequest(request: PermissionRequest) {
                main.post { handleWebPermission(request) }
            }
        }
        web.addJavascriptInterface(Bridge(), "AndroidMidi")
        web.loadUrl(PAGE_URL)
    }

    inner class Bridge {
        @JavascriptInterface fun connect() { main.post { ensureBtPermsThenScan() } }
        @JavascriptInterface fun disconnect() { main.post { closeGatt(true) } }
        // MIDI out so PianoLoop can be a looper into another app:
        @JavascriptInterface fun listOuts(): String = listMidiOuts()
        @JavascriptInterface fun selectOut(id: String) { main.post { selectMidiOut(id) } }
        @JavascriptInterface fun sendOut(status: Int, d1: Int, d2: Int) { sendMidiOutNative(status, d1, d2) }
    }

    // ---------------- MIDI OUT (inter-app) ----------------
    private fun mm(): MidiManager? {
        if (midiManager == null) midiManager = getSystemService(Context.MIDI_SERVICE) as? MidiManager
        return midiManager
    }
    @Suppress("DEPRECATION")
    private fun listMidiOuts(): String {
        val arr = JSONArray()
        val m = mm() ?: return "[]"
        try {
            for (info in m.devices) {
                if (info.inputPortCount <= 0) continue    // we can only send to a device that exposes an INPUT port
                val p = info.properties
                val name = p?.getString(MidiDeviceInfo.PROPERTY_NAME)
                    ?: p?.getString(MidiDeviceInfo.PROPERTY_PRODUCT)
                    ?: ("MIDI device " + info.id)
                arr.put(JSONObject().put("id", info.id.toString()).put("name", name))
            }
        } catch (e: Exception) {}
        return arr.toString()
    }
    @Suppress("DEPRECATION")
    private fun selectMidiOut(id: String) {
        val m = mm() ?: return
        closeMidiOut()
        val info = m.devices.firstOrNull { it.id.toString() == id } ?: return
        val portIdx = info.ports?.firstOrNull { it.type == MidiDeviceInfo.PortInfo.TYPE_INPUT }?.portNumber ?: 0
        m.openDevice(info, { device ->
            if (device != null) {
                midiOutDevice = device
                try { midiOutPort = device.openInputPort(portIdx) } catch (e: Exception) {}
            }
        }, main)
    }
    private fun sendMidiOutNative(status: Int, d1: Int, d2: Int) {
        val port = midiOutPort ?: return
        val type = status and 0xF0
        val msg: ByteArray = if (type == 0xC0 || type == 0xD0)
            byteArrayOf(status.toByte(), (d1 and 0x7F).toByte())
        else
            byteArrayOf(status.toByte(), (d1 and 0x7F).toByte(), (d2 and 0x7F).toByte())
        try { port.send(msg, 0, msg.size) } catch (e: Exception) {}
    }
    private fun closeMidiOut() {
        try { midiOutPort?.close() } catch (e: Exception) {}
        try { midiOutDevice?.close() } catch (e: Exception) {}
        midiOutPort = null; midiOutDevice = null
    }

    private fun jsStatus(s: String) {
        main.post { web.evaluateJavascript("window.__nativeMidiStatus&&window.__nativeMidiStatus('$s')", null) }
    }
    private fun jsMidi(st: Int, a: Int, b: Int) {
        main.post { web.evaluateJavascript("window.__nativeMidi&&window.__nativeMidi($st,$a,$b)", null) }
    }

    // ---------------- Web (getUserMedia) mic permission ----------------
    private fun handleWebPermission(request: PermissionRequest) {
        val wantsMic = request.resources.any { it == PermissionRequest.RESOURCE_AUDIO_CAPTURE }
        if (wantsMic && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingWebPerm = request
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), PERM_MIC)
        } else request.grant(request.resources)
    }

    // ---------------- Bluetooth permissions ----------------
    private fun btPerms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasBtPerms(): Boolean =
        btPerms().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun ensureBtPermsThenScan() {
        if (hasBtPerms()) startScan() else requestPermissions(btPerms(), PERM_BT)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            PERM_BT -> if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) startScan()
                       else jsStatus("Bluetooth permission denied")
            PERM_MIC -> {
                val req = pendingWebPerm; pendingWebPerm = null
                if (req != null) {
                    if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) req.grant(req.resources)
                    else req.deny()
                }
            }
        }
    }

    // ---------------- BLE scan ----------------
    @SuppressLint("MissingPermission")
    private fun startScan() {
        if (scanning) return
        val bm = getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter = bm?.adapter
        if (adapter == null || !adapter.isEnabled) { jsStatus("Turn on Bluetooth"); return }
        scanner = adapter.bluetoothLeScanner ?: run { jsStatus("No BLE scanner"); return }
        found.clear(); scanning = true; jsStatus("scanning")
        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(MIDI_SERVICE)).build()
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanCb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device ?: return
                if (!found.containsKey(d.address)) found[d.address] = d
            }
            override fun onScanFailed(errorCode: Int) { scanning = false; jsStatus("Scan failed ($errorCode)") }
        }
        try { scanner?.startScan(listOf(filter), settings, scanCb) }
        catch (e: Exception) { scanning = false; jsStatus("Scan error"); return }
        main.postDelayed({ stopScanAndPick() }, 6000)
    }

    @SuppressLint("MissingPermission")
    private fun stopScanAndPick() {
        if (!scanning) return
        scanning = false
        try { scanner?.stopScan(scanCb) } catch (e: Exception) {}
        val devices = found.values.toList()
        if (devices.isEmpty()) { jsStatus("No MIDI keyboard found"); return }
        if (devices.size == 1) { connectTo(devices[0]); return }
        val names = devices.map { try { it.name ?: it.address } catch (e: SecurityException) { it.address } }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Select your keyboard")
            .setItems(names) { _, which -> connectTo(devices[which]) }
            .setOnCancelListener { jsStatus("disconnected") }
            .show()
    }

    // ---------------- Direct GATT BLE-MIDI client ----------------
    private var bondReceiver: BroadcastReceiver? = null

    @SuppressLint("MissingPermission")
    private fun connectTo(device: BluetoothDevice) {
        lastDevice = device
        wantConnected = true
        reconnectTries = 0
        // Bond (pair) first if needed — the keyboard appears to require an encrypted link to stay
        // connected (iOS does this automatically). Unbonded connections die at ~30s with GATT 133.
        if (device.bondState == BluetoothDevice.BOND_BONDED) {
            jsStatus("scanning"); openGatt(device, false)
        } else {
            jsStatus("pairing")
            registerBondReceiver()
            try {
                if (!device.createBond()) { jsStatus("scanning"); openGatt(device, false) }
            } catch (e: Exception) { jsStatus("scanning"); openGatt(device, false) }
        }
    }

    private fun registerBondReceiver() {
        if (bondReceiver != null) return
        bondReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context, intent: Intent) {
                if (intent.action != BluetoothDevice.ACTION_BOND_STATE_CHANGED) return
                val dev = lastDevice ?: return
                val state = intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, -1)
                when (state) {
                    BluetoothDevice.BOND_BONDED -> { unregisterBondReceiver(); if (wantConnected) openGatt(dev, false) }
                    BluetoothDevice.BOND_NONE -> { jsStatus("Pairing failed — try again") }
                }
            }
        }
        registerReceiver(bondReceiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED))
    }
    private fun unregisterBondReceiver() {
        bondReceiver?.let { try { unregisterReceiver(it) } catch (e: Exception) {} }
        bondReceiver = null
    }

    @SuppressLint("MissingPermission")
    private fun openGatt(device: BluetoothDevice, autoConnect: Boolean) {
        closeGatt(false)
        gatt = device.connectGatt(this, autoConnect, gattCb, BluetoothDevice.TRANSPORT_LE)
    }

    private val gattCb = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                reconnectTries = 0
                // The key move: ask for the fast connection interval MIDI needs.
                try { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) } catch (e: Exception) {}
                main.postDelayed({ try { g.discoverServices() } catch (e: Exception) {} }, 200)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                stopKeepalive()
                midiChar = null
                // status tells us WHO dropped it: 8=supervision timeout (RF/params), 19=peer (keyboard)
                // terminated, 22=local host terminated, 0=success/clean.
                lastDrop = status
                if (wantConnected) { jsStatus("reconnecting:$status"); scheduleReconnect() }
                else jsStatus("disconnected:$status")
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) { jsStatus("Service discovery failed"); return }
            val svc = g.getService(MIDI_SERVICE) ?: run { jsStatus("Not a MIDI device"); return }
            val ch = svc.getCharacteristic(MIDI_CHAR) ?: run { jsStatus("No MIDI characteristic"); return }
            midiChar = ch
            g.setCharacteristicNotification(ch, true)
            val cccd = ch.getDescriptor(CCCD)
            if (cccd != null) {
                if (Build.VERSION.SDK_INT >= 33) {
                    g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
                } else {
                    @Suppress("DEPRECATION") cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                    @Suppress("DEPRECATION") g.writeDescriptor(cccd)
                }
            } else {
                // No CCCD — notifications may still work
                onReady()
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            if (descriptor.uuid == CCCD) onReady()
        }

        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, characteristic: BluetoothGattCharacteristic) {
            if (characteristic.uuid != MIDI_CHAR) return
            val v = characteristic.value ?: return
            parseBle(v)
        }
    }

    private fun onReady() {
        startKeepalive()
        jsStatus("connected")
    }

    private fun scheduleReconnect() {
        val dev = lastDevice ?: return
        if (!wantConnected) return
        reconnectTries++
        if (reconnectTries == 1) {
            // One background reconnect with autoConnect=true (Android re-establishes when the device
            // is reachable). No tight close/reopen loop. Give up visibly after ~20s but keep it trying.
            main.postDelayed({ if (wantConnected && midiChar == null) openGatt(dev, true) }, 600)
            main.postDelayed({ if (wantConnected && midiChar == null) jsStatus("disconnected:$lastDrop") }, 20000)
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt(user: Boolean) {
        if (user) { wantConnected = false; reconnectTries = 99 }
        stopKeepalive()
        try { gatt?.disconnect() } catch (e: Exception) {}
        try { gatt?.close() } catch (e: Exception) {}
        gatt = null; midiChar = null
        if (user) jsStatus("disconnected")
    }

    private fun startKeepalive() { main.removeCallbacks(keepalive); main.postDelayed(keepalive, 2000) }
    private fun stopKeepalive() { main.removeCallbacks(keepalive) }

    @SuppressLint("MissingPermission")
    private fun writeKeepalive() {
        val g = gatt ?: return
        val c = midiChar ?: return
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeCharacteristic(c, KA, BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE)
            } else {
                @Suppress("DEPRECATION") c.writeType = BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
                @Suppress("DEPRECATION") c.value = KA
                @Suppress("DEPRECATION") g.writeCharacteristic(c)
            }
        } catch (e: Exception) {}
    }

    // BLE-MIDI packet → channel messages (timestamps + running status + real-time)
    private var runStatus = 0
    private fun parseBle(b: ByteArray) {
        if (b.size < 2) return
        var i = 1
        while (i < b.size) {
            if ((b[i].toInt() and 0x80) != 0) { i++; if (i >= b.size) break }   // timestamp-low byte
            var st = runStatus
            if ((b[i].toInt() and 0x80) != 0) { st = b[i].toInt() and 0xFF; i++ }
            if (st >= 0xF8) continue                 // real-time: ignore, keep running status
            if (st < 0x80) break                     // junk
            val type = st and 0xF0
            if (type == 0xF0) break                  // sysex / system common
            runStatus = st
            if (type == 0xC0 || type == 0xD0) {
                if (i >= b.size) break
                val d1 = b[i].toInt() and 0xFF; i++
                emit(st, d1, 0)
            } else {
                if (i + 1 >= b.size) break
                val d1 = b[i].toInt() and 0xFF; i++
                val d2 = b[i].toInt() and 0xFF; i++
                emit(st, d1, d2)
            }
        }
    }
    private fun emit(st: Int, a: Int, b: Int) { jsMidi(st, a, b) }

    override fun onDestroy() {
        wantConnected = false
        stopKeepalive()
        closeMidiOut()
        unregisterBondReceiver()
        try { if (scanning) scanner?.stopScan(scanCb) } catch (e: Exception) {}
        try { gatt?.close() } catch (e: Exception) {}
        super.onDestroy()
    }
}
