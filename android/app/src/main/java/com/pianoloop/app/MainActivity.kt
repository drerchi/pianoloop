package com.pianoloop.app

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.media.midi.MidiDevice
import android.media.midi.MidiDeviceInfo
import android.media.midi.MidiInputPort
import android.media.midi.MidiManager
import android.media.midi.MidiReceiver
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

/**
 * PianoLoop Android shell.
 *
 * The whole synth + UI is the existing web app, loaded in a WebView from GitHub Pages
 * (so it keeps auto-updating). The one thing the browser can't do well is keep a BLE-MIDI
 * link alive, so we do MIDI natively here through Android's own MidiManager / BluetoothMidiService,
 * which manages the GATT connection properly, and push decoded MIDI into the page.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private val main = Handler(Looper.getMainLooper())

    private val MIDI_SVC: UUID = UUID.fromString("03b80e5a-ede8-4b33-a751-6ce34ec4c700")
    private val PERM_BT = 42
    private val PERM_MIC = 43

    private var scanner: BluetoothLeScanner? = null
    private var scanCb: ScanCallback? = null
    private val found = LinkedHashMap<String, BluetoothDevice>()
    private var scanning = false
    private var midiDevice: MidiDevice? = null
    private var inputPort: MidiInputPort? = null
    private var lastDevice: BluetoothDevice? = null
    private var reconnectTries = 0
    private var deviceCbRegistered = false
    private var pendingWebPerm: PermissionRequest? = null

    // Keepalive: send Active Sensing (0xFE) to the keyboard so its firmware idle timer never fires.
    // Native MidiInputPort delivery is reliable, unlike the browser's BLE writes.
    private val KA = byteArrayOf(0xFE.toByte())
    private val keepaliveRunnable = object : Runnable {
        override fun run() {
            val p = inputPort ?: return
            try { p.send(KA, 0, 1) } catch (e: Exception) {}
            main.postDelayed(this, 2000)
        }
    }
    private fun startKeepalive() { main.removeCallbacks(keepaliveRunnable); if (inputPort != null) main.postDelayed(keepaliveRunnable, 2000) }
    private fun stopKeepalive() { main.removeCallbacks(keepaliveRunnable) }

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
            cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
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

    /** Exposed to the page as window.AndroidMidi */
    inner class Bridge {
        @JavascriptInterface fun connect() { main.post { ensureBtPermsThenScan() } }
        @JavascriptInterface fun disconnect() { main.post { closeMidi() } }
    }

    private fun jsStatus(s: String) {
        main.post {
            web.evaluateJavascript("window.__nativeMidiStatus&&window.__nativeMidiStatus('$s')", null)
        }
    }

    // ---------------- Web (getUserMedia) mic permission ----------------
    private fun handleWebPermission(request: PermissionRequest) {
        val wantsMic = request.resources.any { it == PermissionRequest.RESOURCE_AUDIO_CAPTURE }
        if (wantsMic && checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            pendingWebPerm = request
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), PERM_MIC)
        } else {
            request.grant(request.resources)
        }
    }

    // ---------------- Bluetooth permissions ----------------
    private fun btPerms(): Array<String> =
        if (Build.VERSION.SDK_INT >= 31)
            arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT)
        else
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

    private fun hasBtPerms(): Boolean =
        btPerms().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    private fun ensureBtPermsThenScan() {
        if (hasBtPerms()) startScan() else requestPermissions(btPerms(), PERM_BT)
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        when (requestCode) {
            PERM_BT -> {
                if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) startScan()
                else jsStatus("Bluetooth permission denied")
            }
            PERM_MIC -> {
                val req = pendingWebPerm; pendingWebPerm = null
                if (req != null) {
                    if (grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED)
                        req.grant(req.resources) else req.deny()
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
        scanner = adapter.bluetoothLeScanner
        if (scanner == null) { jsStatus("No BLE scanner"); return }

        found.clear()
        scanning = true
        jsStatus("scanning")

        val filter = ScanFilter.Builder().setServiceUuid(ParcelUuid(MIDI_SVC)).build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        scanCb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val d = result.device ?: return
                if (!found.containsKey(d.address)) found[d.address] = d
            }
            override fun onScanFailed(errorCode: Int) {
                scanning = false
                jsStatus("Scan failed ($errorCode)")
            }
        }
        try {
            scanner?.startScan(listOf(filter), settings, scanCb)
        } catch (e: Exception) {
            scanning = false; jsStatus("Scan error"); return
        }
        main.postDelayed({ stopScanAndPick() }, 6000)
    }

    @SuppressLint("MissingPermission")
    private fun stopScanAndPick() {
        if (!scanning) return
        scanning = false
        try { scanner?.stopScan(scanCb) } catch (e: Exception) {}
        val devices = found.values.toList()
        if (devices.isEmpty()) { jsStatus("No MIDI keyboard found"); return }
        if (devices.size == 1) { openMidi(devices[0]); return }
        val names = devices.map {
            try { it.name ?: it.address } catch (e: SecurityException) { it.address }
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Select your keyboard")
            .setItems(names) { _, which -> openMidi(devices[which]) }
            .setOnCancelListener { jsStatus("disconnected") }
            .show()
    }

    // ---------------- Open as a native MIDI device ----------------
    @SuppressLint("MissingPermission")
    private fun openMidi(device: BluetoothDevice) {
        lastDevice = device
        jsStatus("scanning")
        val mm = getSystemService(Context.MIDI_SERVICE) as MidiManager
        mm.openBluetoothDevice(device, { md ->
            if (md == null) { jsStatus("Connect failed"); scheduleReconnect(); return@openBluetoothDevice }
            midiDevice = md
            val info = md.info
            if (info == null || info.outputPortCount <= 0) { jsStatus("No MIDI output port"); return@openBluetoothDevice }

            val out = md.openOutputPort(0)
            if (out == null) { jsStatus("No MIDI output port"); scheduleReconnect(); return@openBluetoothDevice }
            out.connect(MidiParser())

            // Open the keyboard's input port so we can send it the keepalive it needs to stay connected.
            inputPort = if (info.inputPortCount > 0) md.openInputPort(0) else null
            startKeepalive()
            reconnectTries = 0
            jsStatus(if (inputPort != null) "connected" else "connected (no keepalive port)")
        }, main)

        if (!deviceCbRegistered) {
            mm.registerDeviceCallback(object : MidiManager.DeviceCallback() {
                override fun onDeviceRemoved(dev: MidiDeviceInfo) {
                    val cur = midiDevice?.info
                    if (cur != null && dev.id == cur.id) {
                        stopKeepalive()
                        try { inputPort?.close() } catch (e: Exception) {}
                        inputPort = null
                        try { midiDevice?.close() } catch (e: Exception) {}
                        midiDevice = null
                        jsStatus("reconnecting")
                        scheduleReconnect()
                    }
                }
            }, main)
            deviceCbRegistered = true
        }
    }

    private fun scheduleReconnect() {
        val dev = lastDevice ?: return
        if (reconnectTries >= 20) { jsStatus("disconnected"); return }
        reconnectTries++
        main.postDelayed({ if (midiDevice == null) openMidi(dev) }, 1200)
    }

    private fun closeMidi() {
        lastDevice = null
        reconnectTries = 99
        stopKeepalive()
        try { inputPort?.close() } catch (e: Exception) {}
        inputPort = null
        try { midiDevice?.close() } catch (e: Exception) {}
        midiDevice = null
        jsStatus("disconnected")
    }

    override fun onDestroy() {
        stopKeepalive()
        try { if (scanning) scanner?.stopScan(scanCb) } catch (e: Exception) {}
        try { inputPort?.close() } catch (e: Exception) {}
        try { midiDevice?.close() } catch (e: Exception) {}
        super.onDestroy()
    }

    /**
     * Turn the raw MIDI byte stream Android delivers (clean, de-BLE'd, with running status and
     * occasional real-time bytes) into individual channel messages for the page's handleMidi().
     */
    inner class MidiParser : MidiReceiver() {
        private var status = 0
        private var d1 = 0
        private var need = 0
        private var have = 0

        override fun onSend(msg: ByteArray?, offset: Int, count: Int, timestamp: Long) {
            if (msg == null) return
            var i = offset
            val end = offset + count
            while (i < end) {
                val b = msg[i].toInt() and 0xFF
                i++
                if (b >= 0xF8) continue                      // system real-time: ignore
                if (b >= 0x80) {
                    if (b >= 0xF0) { status = 0; have = 0; continue }  // system common / sysex: reset
                    status = b
                    need = if ((b and 0xF0) == 0xC0 || (b and 0xF0) == 0xD0) 1 else 2
                    have = 0
                    continue
                }
                if (status == 0) continue                    // data byte with no running status
                if (have == 0) {
                    d1 = b; have = 1
                    if (need == 1) { emit(status, d1, 0); have = 0 }
                } else {
                    emit(status, d1, b); have = 0
                }
            }
        }

        private fun emit(st: Int, a: Int, b: Int) {
            main.post {
                web.evaluateJavascript("window.__nativeMidi&&window.__nativeMidi($st,$a,$b)", null)
            }
        }
    }
}
