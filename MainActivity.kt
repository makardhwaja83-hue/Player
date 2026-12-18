package com.kaji.usbvoltest

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.widget.CompoundButton
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity

/**
 * Hardware volume control for a USB Audio Class (UAC1 / UAC2) output device
 * that has no physical volume buttons (e.g. cheap USB-C -> 3.5mm DAC dongles).
 *
 * Confirmed against a real descriptor dump (Realtek-based UAC2 adapter,
 * VID=0x0BDA PID=0x4BD1): the Headphone path's Feature Unit exposes a
 * host-programmable (read/write) Volume Control on the LEFT and RIGHT
 * channels individually (the master channel only carries Mute). This app
 * auto-detects whichever layout the connected device actually uses:
 *   - UAC1: variable-size bmaControls, 1 bit per control, separate
 *           GET_MIN / GET_MAX / GET_CUR / SET_CUR request codes.
 *   - UAC2: fixed 4-byte bmaControls, 2 bits per control, a single
 *           GET_RANGE request (returns min/max/res together) plus
 *           CUR (shared code, direction decides GET vs SET).
 *
 * Talking to the Feature Unit directly like this means the volume change
 * happens entirely in the DAC's own hardware - it never touches the PCM
 * bits on their way from the app to the device, so a player's "bit-perfect /
 * Direct" output mode stays bit-perfect while this app's slider still works.
 */
class MainActivity : AppCompatActivity() {

    private val ACTION_USB_PERMISSION = "com.kaji.usbvoltest.USB_PERMISSION"

    private lateinit var tvLog: TextView
    private lateinit var seekVolume: SeekBar
    private lateinit var swMute: Switch
    private lateinit var usbManager: UsbManager

    private var connection: UsbDeviceConnection? = null

    // Discovered Feature Unit info
    private var acInterfaceNumber = -1
    private var featureUnitId = -1
    private var uacProtocol = 1          // 1 or 2
    private var useMasterChannel = false // true -> control channel 0, false -> control ch1 (+ch2 if present)
    private var secondChannelAlso = false
    private var muteSupported = false

    private var volMinRaw = -3200
    private var volMaxRaw = 0

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (ACTION_USB_PERMISSION == intent.action) {
                synchronized(this) {
                    val dev: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted && dev != null) openAndInspect(dev)
                    else log("Permission denied for USB device.")
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvLog = findViewById(R.id.tvLog)
        seekVolume = findViewById(R.id.seekVolume)
        swMute = findViewById(R.id.swMute)
        usbManager = getSystemService(Context.USB_SERVICE) as UsbManager

        findViewById<android.widget.Button>(R.id.btnScan).setOnClickListener { scan() }

        val filter = IntentFilter(ACTION_USB_PERMISSION)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            registerReceiver(usbReceiver, filter)
        }

        seekVolume.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) setHardwareVolumePercent(progress)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })

        swMute.setOnCheckedChangeListener(CompoundButton.OnCheckedChangeListener { _, checked ->
            if (muteSupported) setMute(checked)
        })

        intent?.let { handleIncomingIntent(it) }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIncomingIntent(intent)
    }

    private fun handleIncomingIntent(intent: Intent) {
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val dev: UsbDevice? = intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
            if (dev != null) requestPermission(dev)
        }
    }

    private fun scan() {
        tvLog.text = ""
        seekVolume.isEnabled = false
        swMute.isEnabled = false
        featureUnitId = -1

        val devices = usbManager.deviceList
        if (devices.isEmpty()) {
            log("No USB devices found. Is the DAC plugged in?")
            return
        }
        log("Found ${devices.size} USB device(s):")
        for ((_, dev) in devices) {
            log("  - ${dev.deviceName}  VID=0x${dev.vendorId.toString(16)}  PID=0x${dev.productId.toString(16)}")
        }
        requestPermission(devices.values.first())
    }

    private fun requestPermission(dev: UsbDevice) {
        if (usbManager.hasPermission(dev)) { openAndInspect(dev); return }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
        val pi = PendingIntent.getBroadcast(this, 0, Intent(ACTION_USB_PERMISSION), flags)
        usbManager.requestPermission(dev, pi)
    }

    private fun openAndInspect(dev: UsbDevice) {
        val conn = usbManager.openDevice(dev)
        if (conn == null) { log("Could not open connection to ${dev.deviceName}"); return }
        connection = conn
        log("Opened: VID=0x${dev.vendorId.toString(16)} PID=0x${dev.productId.toString(16)} (${dev.productName ?: "?"})")

        val raw = conn.rawDescriptors
        if (raw == null) { log("Could not read raw descriptors."); return }
        parseDescriptors(raw)

        if (featureUnitId == -1) {
            log("No writable Volume Feature Unit found on the OUTPUT (headphone/speaker) path.")
            return
        }

        log("AC interface=$acInterfaceNumber  UAC protocol=$uacProtocol  Feature Unit=$featureUnitId")
        log(if (useMasterChannel) "Controlling: master channel" else "Controlling: channel 1" + if (secondChannelAlso) " + channel 2 (stereo pair)" else "")
        readVolumeRange()
        seekVolume.isEnabled = true
        swMute.isEnabled = muteSupported
    }

    // --- Descriptor parsing -------------------------------------------------

    private fun parseDescriptors(raw: ByteArray) {
        var i = 0
        var curIfaceClass = -1
        var curIfaceSubClass = -1
        var curIfaceProtocol = -1
        var curIfaceNumber = -1

        // Track input terminals that are OUTPUT-path sources (USB Streaming, type 0x0101)
        // so we only pick up the Feature Unit that actually controls what the phone sends
        // out to headphones/speakers, not the microphone path.
        val usbStreamingInputTerminals = mutableSetOf<Int>()
        val outputFeatureUnits = mutableListOf<Int>() // unit IDs whose bSourceID is a USB-streaming input terminal

        // First pass: find Input Terminals of type USB Streaming (0x0101) -> these feed the OUTPUT direction
        var j = 0
        while (j < raw.size) {
            val len = raw[j].toInt() and 0xFF
            if (len <= 0) break
            val type = raw[j + 1].toInt() and 0xFF
            if (type == 0x24 && len >= 8) {
                val subtype = raw[j + 2].toInt() and 0xFF
                if (subtype == 0x02) { // INPUT_TERMINAL
                    val termId = raw[j + 3].toInt() and 0xFF
                    val wTerminalType = (raw[j + 4].toInt() and 0xFF) or ((raw[j + 5].toInt() and 0xFF) shl 8)
                    if (wTerminalType == 0x0101) usbStreamingInputTerminals.add(termId)
                }
            }
            j += len
        }

        while (i < raw.size) {
            val len = raw[i].toInt() and 0xFF
            if (len <= 0) break
            val type = raw[i + 1].toInt() and 0xFF

            if (type == 0x04 && len >= 9) { // standard INTERFACE descriptor
                curIfaceNumber = raw[i + 2].toInt() and 0xFF
                curIfaceClass = raw[i + 5].toInt() and 0xFF
                curIfaceSubClass = raw[i + 6].toInt() and 0xFF
                curIfaceProtocol = raw[i + 7].toInt() and 0xFF
            } else if (type == 0x24 && len >= 6 && curIfaceClass == 1 && curIfaceSubClass == 1) {
                val subtype = raw[i + 2].toInt() and 0xFF
                if (subtype == 0x06) { // FEATURE_UNIT
                    val unitId = raw[i + 3].toInt() and 0xFF
                    val sourceId = raw[i + 4].toInt() and 0xFF
                    val isUac2 = curIfaceProtocol == 0x20
                    val groupSize = if (isUac2) 4 else (raw[i + 5].toInt() and 0xFF)
                    val groupsStart = if (isUac2) i + 5 else i + 6
                    val numGroups = if (isUac2) (len - 6) / 4 else (len - 7) / groupSize

                    var masterVol = false
                    var masterMute = false
                    var ch1Vol = false
                    var ch2Vol = false

                    for (g in 0 until numGroups) {
                        val off = groupsStart + g * groupSize
                        if (off + groupSize > raw.size) continue
                        var bitmap = 0L
                        for (b in 0 until groupSize) bitmap = bitmap or ((raw[off + b].toLong() and 0xFF) shl (8 * b))

                        val muteOn: Boolean
                        val volOn: Boolean
                        if (isUac2) {
                            muteOn = (bitmap and 0x3L) == 0x3L   // host-programmable (R/W)
                            volOn = ((bitmap shr 2) and 0x3L) == 0x3L
                        } else {
                            muteOn = (bitmap and 0x1L) != 0L
                            volOn = (bitmap and 0x2L) != 0L
                        }
                        when (g) {
                            0 -> { masterMute = muteOn; masterVol = volOn }
                            1 -> ch1Vol = volOn
                            2 -> ch2Vol = volOn
                        }
                    }

                    log("  Feature Unit id=$unitId src=$sourceId proto=UAC${if (isUac2) 2 else 1} groups=$numGroups masterVol=$masterVol ch1Vol=$ch1Vol ch2Vol=$ch2Vol mute=$masterMute")

                    if (usbStreamingInputTerminals.contains(sourceId) && (masterVol || ch1Vol)) {
                        outputFeatureUnits.add(unitId)
                        // remember this one's details - prefer the first OUTPUT-path match found
                        if (featureUnitId == -1) {
                            featureUnitId = unitId
                            acInterfaceNumber = curIfaceNumber
                            uacProtocol = if (isUac2) 2 else 1
                            useMasterChannel = masterVol
                            secondChannelAlso = !masterVol && ch2Vol
                            muteSupported = masterMute
                        }
                    }
                }
            }
            i += len
        }
    }

    // --- Control transfer helpers -------------------------------------------------

    private val MUTE_CONTROL_SELECTOR = 0x01
    private val VOLUME_CONTROL_SELECTOR = 0x02

    private fun wValueVol(channel: Int) = (channel shl 8) or VOLUME_CONTROL_SELECTOR
    private fun wValueMute(channel: Int) = (channel shl 8) or MUTE_CONTROL_SELECTOR

    private fun ctrlOut(request: Int, value: Int, data: ByteArray) {
        val conn = connection ?: return
        val wIndex = (featureUnitId shl 8) or acInterfaceNumber
        conn.controlTransfer(UsbConstants.USB_TYPE_CLASS or UsbConstants.USB_DIR_OUT or 0x01, request, value, wIndex, data, data.size, 1000)
    }

    private fun ctrlIn(request: Int, value: Int, bytes: Int): ByteArray? {
        val conn = connection ?: return null
        val wIndex = (featureUnitId shl 8) or acInterfaceNumber
        val buf = ByteArray(bytes)
        val n = conn.controlTransfer(UsbConstants.USB_TYPE_CLASS or UsbConstants.USB_DIR_IN or 0x01, request, value, wIndex, buf, bytes, 1000)
        return if (n >= 0) buf else null
    }

    private fun targetChannels(): List<Int> =
        if (useMasterChannel) listOf(0)
        else if (secondChannelAlso) listOf(1, 2) else listOf(1)

    private fun readVolumeRange() {
        val ch = targetChannels().first()
        if (uacProtocol == 2) {
            // GET_RANGE (bRequest 0x02): first read count, then full payload
            val head = ctrlIn(0x02, wValueVol(ch), 2)
            val n = if (head != null) le16u(head) else 1
            val total = 2 + n * 6
            val full = ctrlIn(0x02, wValueVol(ch), total)
            if (full != null && full.size >= 8) {
                volMinRaw = le16s(full, 2)
                volMaxRaw = le16s(full, 4)
            }
        } else {
            val min = ctrlIn(0x82, wValueVol(ch), 2)
            val max = ctrlIn(0x83, wValueVol(ch), 2)
            if (min != null) volMinRaw = le16s(min, 0)
            if (max != null) volMaxRaw = le16s(max, 0)
        }
        log("Volume range (1/256 dB): min=$volMinRaw max=$volMaxRaw")

        val curReq = if (uacProtocol == 2) 0x01 else 0x81
        val cur = ctrlIn(curReq, wValueVol(ch), 2)
        if (cur != null) {
            val curDb = le16s(cur, 0)
            log("Current hardware volume (1/256 dB): $curDb")
            seekVolume.progress = percentFromRaw(curDb)
        }
    }

    private fun setHardwareVolumePercent(percent: Int) {
        val raw = rawFromPercent(percent)
        val data = byteArrayOf((raw and 0xFF).toByte(), ((raw shr 8) and 0xFF).toByte())
        for (ch in targetChannels()) ctrlOut(0x01, wValueVol(ch), data)
        log("SET_CUR volume -> $percent% ($raw raw) on channel(s) ${targetChannels()}")
    }

    private fun setMute(on: Boolean) {
        val data = byteArrayOf(if (on) 1 else 0)
        for (ch in targetChannels()) ctrlOut(0x01, wValueMute(ch), data)
        log("SET_CUR mute -> $on")
    }

    private fun percentFromRaw(raw: Int): Int {
        if (volMaxRaw == volMinRaw) return 50
        return (((raw - volMinRaw) * 100) / (volMaxRaw - volMinRaw)).coerceIn(0, 100)
    }

    private fun rawFromPercent(percent: Int): Int =
        volMinRaw + ((volMaxRaw - volMinRaw) * percent) / 100

    private fun le16u(b: ByteArray): Int = (b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8)

    private fun le16s(b: ByteArray, offset: Int): Int {
        val v = (b[offset].toInt() and 0xFF) or ((b[offset + 1].toInt() and 0xFF) shl 8)
        return if (v >= 0x8000) v - 0x10000 else v
    }

    private fun log(s: String) {
        runOnUiThread { tvLog.append("\n$s") }
    }

    override fun onDestroy() {
        super.onDestroy()
        connection?.close()
        unregisterReceiver(usbReceiver)
    }
}
