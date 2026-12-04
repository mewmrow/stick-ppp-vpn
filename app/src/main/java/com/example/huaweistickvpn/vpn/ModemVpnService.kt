package com.example.huaweistickvpn.vpn

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.VpnService
import android.os.Build
import android.os.ParcelFileDescriptor
import androidx.core.app.NotificationCompat
import com.example.huaweistickvpn.R
import com.example.huaweistickvpn.model.ConnectionPhase
import com.example.huaweistickvpn.model.DetectedModemMode
import com.example.huaweistickvpn.model.ModemConfig
import com.example.huaweistickvpn.model.ModemRepository
import com.example.huaweistickvpn.modem.AtModemDialer
import com.example.huaweistickvpn.ppp.IpcpResult
import com.example.huaweistickvpn.ppp.PppEngine
import com.example.huaweistickvpn.ui.MainActivity
import com.example.huaweistickvpn.usb.HuaweiIds
import com.example.huaweistickvpn.usb.UsbModeSwitcher
import com.example.huaweistickvpn.usb.UsbSerialPort
import com.example.huaweistickvpn.util.LocaleHelper
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

class ModemVpnService : VpnService() {

    companion object {
        const val ACTION_CONNECT = "com.example.huaweistickvpn.CONNECT"
        const val ACTION_DISCONNECT = "com.example.huaweistickvpn.DISCONNECT"
        private const val ACTION_USB_PERM_SERVICE = "com.example.huaweistickvpn.USB_PERMISSION_SERVICE"
        private const val CHANNEL_ID = "huawei_stick_vpn_channel"
        private const val NOTIF_ID = 1001
    }

    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var tunThread: Thread? = null
    private var statsThread: Thread? = null

    @Volatile
    private var tunFd: ParcelFileDescriptor? = null

    @Volatile
    private var serialPort: UsbSerialPort? = null

    @Volatile
    private var pcuiPort: UsbSerialPort? = null

    @Volatile
    private var pcuiDialer: AtModemDialer? = null

    @Volatile
    private var pppEngine: PppEngine? = null

    @Volatile
    private var tunOutStream: FileOutputStream? = null

    private val rxBytes = AtomicLong(0L)
    private val txBytes = AtomicLong(0L)

    @Volatile
    private var pendingUsbPermLatch: CountDownLatch? = null

    @Volatile
    private var pendingUsbPermGranted: Boolean = false

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERM_SERVICE -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    pendingUsbPermGranted = granted
                    pendingUsbPermLatch?.countDown()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val device = getUsbDeviceExtra(intent)
                    if (device?.vendorId == HuaweiIds.VENDOR_HUAWEI &&
                        ModemRepository.status.value.phase == ConnectionPhase.CONNECTED
                    ) {
                        ModemRepository.log("USB: detached")
                        stopTunnel(getString(R.string.err_usb_detached))
                    }
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERM_SERVICE)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbReceiver, filter)
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_DISCONNECT -> {
                ModemRepository.log("Disconnect requested...")
                stopTunnel(null)
                return START_NOT_STICKY
            }
            ACTION_CONNECT, null -> {
                if (running.compareAndSet(false, true)) {
                    startForeground(NOTIF_ID, buildNotification(getString(R.string.notification_connecting)))
                    val config = ModemConfig.load(this)
                    workerThread = Thread({ runModemSession(config) }, "HuaweiStickWorker").apply {
                        priority = Thread.MAX_PRIORITY
                        start()
                    }
                }
                return START_STICKY
            }
            else -> return START_NOT_STICKY
        }
    }

    override fun onRevoke() {
        ModemRepository.log("VPN revoked by system")
        stopTunnel(null)
        super.onRevoke()
    }

    override fun onDestroy() {
        stopTunnel(null)
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun runModemSession(config: ModemConfig) {
        rxBytes.set(0L)
        txBytes.set(0L)
        val usbManager = getSystemService(USB_SERVICE) as UsbManager

        try {
            var device = findHuaweiDevice(usbManager)
                ?: throw IllegalStateException(getString(R.string.err_modem_not_found))

            if (!ensureUsbPermission(usbManager, device)) {
                throw IllegalStateException(getString(R.string.err_no_usb_perm, HuaweiIds.formatVidPid(device)))
            }

            var mode = HuaweiIds.classifyDevice(device)
            if (mode == DetectedModemMode.HILINK_ETHERNET) {
                throw IllegalStateException(getString(R.string.err_hilink_mode, HuaweiIds.formatVidPid(device)))
            }

            if (mode == DetectedModemMode.MASS_STORAGE) {
                updatePhase(ConnectionPhase.MODE_SWITCHING, mode, device)
                ModemRepository.log("ModeSwitch: ${HuaweiIds.formatVidPid(device)}...")
                val switched = UsbModeSwitcher.switchToModemMode(usbManager, device)
                if (!switched) {
                    throw IllegalStateException(getString(R.string.err_modeswitch_send))
                }

                device = waitForSerialModem(usbManager, timeoutMs = 15_000)
                    ?: throw IllegalStateException(getString(R.string.err_modeswitch_timeout))

                mode = HuaweiIds.classifyDevice(device)
                ModemRepository.log("Switched device: ${HuaweiIds.formatVidPid(device)} ($mode)")

                if (!ensureUsbPermission(usbManager, device)) {
                    throw IllegalStateException(getString(R.string.err_no_usb_perm_after))
                }
            }

            val candidates = HuaweiIds.findSerialCandidates(device)
            if (candidates.isEmpty()) {
                throw IllegalStateException(getString(R.string.err_no_serial_ifaces, HuaweiIds.formatVidPid(device)))
            }
            val candidateSummary = candidates.joinToString("\n") { it.description }
            ModemRepository.updateStatus { it.copy(interfaceSummary = candidateSummary) }

            val selected = HuaweiIds.selectModemInterface(device, config.forceInterfaceIndex)
                ?: throw IllegalStateException(getString(R.string.err_no_port_selected))
            ModemRepository.log("Opening modem port: ${selected.description}")

            val port = UsbSerialPort.open(usbManager, device, selected)
                ?: throw IllegalStateException(getString(R.string.err_open_port, selected.index))
            serialPort = port

            // Optional secondary PCUI port for live 2G/3G & CSQ polling while connected
            openOptionalPcuiPort(usbManager, device, selected.index)

            // AT Dialing
            updatePhase(ConnectionPhase.INITIALIZING_AT, DetectedModemMode.STICK_SERIAL, device)
            val dialer = AtModemDialer(port)
            updatePhase(ConnectionPhase.DIALING, DetectedModemMode.STICK_SERIAL, device)
            val dialResult = dialer.dial(config) { !running.get() }

            // PPP Negotiation
            updatePhase(ConnectionPhase.PPP_NEGOTIATING, DetectedModemMode.STICK_SERIAL, device)
            val pppError = AtomicBoolean(false)
            val pppErrorMsg = AtomicReference("")

            val ppp = PppEngine(
                username = config.username,
                password = config.password,
                desiredMtu = config.mtu,
                sendRaw = { bytes ->
                    if (running.get()) {
                        val w = port.write(bytes, bytes.size, timeoutMs = 2000)
                        if (w < 0) {
                            ModemRepository.log("USB Write error: $w")
                        }
                    }
                },
                onIpcpUp = { ipcp ->
                    startVpnInterface(ipcp, config)
                },
                onIpv4Packet = { ipPacket ->
                    writePacketToTun(ipPacket)
                },
                onTerminated = { reason ->
                    pppErrorMsg.set(reason)
                    pppError.set(true)
                }
            )
            pppEngine = ppp
            ppp.start()

            if (dialResult.leftoverPppBytes.isNotEmpty()) {
                ppp.onUsbBytes(dialResult.leftoverPppBytes, dialResult.leftoverPppBytes.size)
            }

            // Main USB Read -> PPP loop
            val usbBuf = ByteArray(16384)
            while (running.get() && !pppError.get()) {
                val n = port.read(usbBuf, timeoutMs = 100)
                if (n > 0) {
                    ppp.onUsbBytes(usbBuf, n)
                } else if (n < 0) {
                    if (findHuaweiDevice(usbManager) == null) {
                        throw IllegalStateException(getString(R.string.err_usb_lost))
                    }
                }
                ppp.tick()
            }

            if (pppError.get() && running.get()) {
                throw IllegalStateException(pppErrorMsg.get().ifBlank { getString(R.string.err_ppp_ended) })
            }
        } catch (e: Exception) {
            if (running.get()) {
                val msg = e.message ?: getString(R.string.phase_error)
                ModemRepository.log("ERROR: $msg")
                stopTunnel(msg)
            }
        }
    }

    private fun openOptionalPcuiPort(usbManager: UsbManager, device: UsbDevice, modemIndex: Int) {
        val pcuiCandidate = HuaweiIds.selectPcuiInterface(device, modemIndex) ?: return
        try {
            val secondary = UsbSerialPort.open(usbManager, device, pcuiCandidate) ?: return
            val secondaryDialer = AtModemDialer(secondary)
            if (secondaryDialer.probeAlive()) {
                pcuiPort = secondary
                pcuiDialer = secondaryDialer
                ModemRepository.log("PCUI live monitor active: ${pcuiCandidate.description}")
            } else {
                secondary.close()
            }
        } catch (_: Exception) {
        }
    }

    private fun startVpnInterface(ipcp: IpcpResult, config: ModemConfig) {
        val dns1 = config.customDns1.takeIf { it.isNotBlank() } ?: ipcp.dns1
        val dns2 = config.customDns2.takeIf { it.isNotBlank() } ?: ipcp.dns2

        ModemRepository.log(
            "TUN up: IP=${ipcp.localIp}, Peer=${ipcp.peerIp}, DNS=[$dns1, $dns2], MTU=${ipcp.mtu}"
        )

        val builder = Builder()
            .setSession("Huawei Stick (${ipcp.localIp})")
            .addAddress(ipcp.localIp, 32)
            .addRoute("0.0.0.0", 0)
            .addDnsServer(dns1)
            .setMtu(ipcp.mtu)

        if (dns2 != dns1 && dns2.isNotBlank()) {
            builder.addDnsServer(dns2)
        }

        try {
            builder.addDisallowedApplication(packageName)
        } catch (_: Exception) {
        }

        val pfd = builder.establish()
            ?: throw IllegalStateException(getString(R.string.err_vpn_create))

        tunFd = pfd
        tunOutStream = FileOutputStream(pfd.fileDescriptor)

        ModemRepository.updateStatus {
            it.copy(
                phase = ConnectionPhase.CONNECTED,
                localIp = ipcp.localIp,
                dnsServers = listOf(dns1, dns2).distinct(),
                lastError = ""
            )
        }

        updateNotification(getString(R.string.notification_connected, ipcp.localIp))
        startTunReader(pfd)
        startStatsLoop()
    }

    private fun startTunReader(pfd: ParcelFileDescriptor) {
        tunThread = Thread({
            val input = FileInputStream(pfd.fileDescriptor)
            val buf = ByteArray(32768)
            try {
                while (running.get()) {
                    val len = input.read(buf)
                    if (len < 0) break
                    if (len == 0) continue

                    val version = (buf[0].toInt() ushr 4) and 0x0F
                    if (version == 4) {
                        pppEngine?.sendIpv4Packet(buf, len)
                        txBytes.addAndGet(len.toLong())
                    }
                }
            } catch (e: Exception) {
                if (running.get()) {
                    ModemRepository.log("TUN read stopped: ${e.message}")
                }
            }
        }, "HuaweiTunReader").apply {
            priority = Thread.MAX_PRIORITY
            start()
        }
    }

    private fun writePacketToTun(packet: ByteArray) {
        val out = tunOutStream ?: return
        if (packet.isEmpty()) return
        try {
            out.write(packet)
            rxBytes.addAndGet(packet.size.toLong())
        } catch (e: Exception) {
            if (running.get()) {
                ModemRepository.log("TUN write error: ${e.message}")
            }
        }
    }

    private fun startStatsLoop() {
        statsThread = Thread({
            var prevRx = 0L
            var prevTx = 0L
            var tickCount = 0
            while (running.get()) {
                try {
                    Thread.sleep(1000)
                } catch (_: InterruptedException) {
                    break
                }
                val curRx = rxBytes.get()
                val curTx = txBytes.get()
                val rxRate = (curRx - prevRx).coerceAtLeast(0L)
                val txRate = (curTx - prevTx).coerceAtLeast(0L)
                prevRx = curRx
                prevTx = curTx

                ModemRepository.updateStatus {
                    it.copy(
                        rxBytes = curRx,
                        txBytes = curTx,
                        rxBps = rxRate,
                        txBps = txRate
                    )
                }

                tickCount++
                if (tickCount % 5 == 0) {
                    try {
                        pcuiDialer?.pollLiveRadioStats()
                    } catch (_: Exception) {
                    }
                }
            }
        }, "HuaweiStatsLoop").apply { start() }
    }

    private fun waitForSerialModem(usbManager: UsbManager, timeoutMs: Long): UsbDevice? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline && running.get()) {
            val dev = findHuaweiDevice(usbManager)
            if (dev != null && HuaweiIds.classifyDevice(dev) == DetectedModemMode.STICK_SERIAL) {
                return dev
            }
            Thread.sleep(400)
        }
        return null
    }

    private fun ensureUsbPermission(usbManager: UsbManager, device: UsbDevice): Boolean {
        if (usbManager.hasPermission(device)) return true

        ModemRepository.log("Requesting USB permission for ${HuaweiIds.formatVidPid(device)}...")
        val latch = CountDownLatch(1)
        pendingUsbPermGranted = false
        pendingUsbPermLatch = latch

        val intent = Intent(ACTION_USB_PERM_SERVICE).apply { setPackage(packageName) }
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(this, 0, intent, flags)
        usbManager.requestPermission(device, pi)

        latch.await(20, TimeUnit.SECONDS)
        pendingUsbPermLatch = null
        return pendingUsbPermGranted || usbManager.hasPermission(device)
    }

    private fun findHuaweiDevice(usbManager: UsbManager): UsbDevice? {
        return usbManager.deviceList.values.firstOrNull { it.vendorId == HuaweiIds.VENDOR_HUAWEI }
    }

    private fun updatePhase(phase: ConnectionPhase, mode: DetectedModemMode, device: UsbDevice) {
        ModemRepository.updateStatus {
            it.copy(
                phase = phase,
                modemMode = mode,
                deviceName = device.productName ?: "Huawei USB Modem",
                vidPid = HuaweiIds.formatVidPid(device),
                lastError = ""
            )
        }
        updateNotification(getString(phase.labelRes))
    }

    private fun stopTunnel(errorMsg: String?) {
        val wasRunning = running.getAndSet(false)
        try {
            pppEngine?.sendTerminate()
        } catch (_: Exception) {
        }
        pppEngine = null

        try {
            tunOutStream?.close()
        } catch (_: Exception) {
        }
        tunOutStream = null

        try {
            tunFd?.close()
        } catch (_: Exception) {
        }
        tunFd = null

        pcuiDialer = null
        try {
            pcuiPort?.close()
        } catch (_: Exception) {
        }
        pcuiPort = null

        try {
            serialPort?.close()
        } catch (_: Exception) {
        }
        serialPort = null

        statsThread?.interrupt()
        statsThread = null

        if (wasRunning || errorMsg != null) {
            ModemRepository.updateStatus {
                it.copy(
                    phase = if (errorMsg != null) ConnectionPhase.ERROR else ConnectionPhase.DISCONNECTED,
                    localIp = "",
                    dnsServers = emptyList(),
                    rxBps = 0L,
                    txBps = 0L,
                    lastError = errorMsg ?: ""
                )
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
        stopSelf()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            val channel = NotificationChannel(
                CHANNEL_ID,
                getString(R.string.notification_channel_name),
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(channel)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, ModemVpnService::class.java).apply { action = ACTION_DISCONNECT },
            PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(openIntent)
            .addAction(android.R.drawable.ic_menu_close_clear_cancel, getString(R.string.action_disconnect), stopIntent)
            .setOngoing(true)
            .build()
    }

    @Suppress("DEPRECATION")
    private fun getUsbDeviceExtra(intent: Intent): UsbDevice? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }
    }
}
