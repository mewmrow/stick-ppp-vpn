package com.example.huaweistickvpn.ui

import android.Manifest
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.net.VpnService
import android.os.Build
import android.os.Bundle
import android.view.View
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updatePadding
import androidx.lifecycle.lifecycleScope
import com.example.huaweistickvpn.R
import com.example.huaweistickvpn.databinding.ActivityMainBinding
import com.example.huaweistickvpn.model.ConnectionPhase
import com.example.huaweistickvpn.model.DetectedModemMode
import com.example.huaweistickvpn.model.ModemConfig
import com.example.huaweistickvpn.model.ModemRepository
import com.example.huaweistickvpn.model.ModemStatus
import com.example.huaweistickvpn.usb.HuaweiIds
import com.example.huaweistickvpn.util.LocaleHelper
import com.example.huaweistickvpn.vpn.ModemVpnService
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    companion object {
        private const val ACTION_USB_PERMISSION_UI = "com.example.huaweistickvpn.USB_PERMISSION_UI"
    }

    private lateinit var binding: ActivityMainBinding
    private lateinit var usbManager: UsbManager
    private var settingsExpanded = true

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(LocaleHelper.wrap(newBase))
    }

    private val vpnConsentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == Activity.RESULT_OK) {
            startModemService()
        } else {
            Toast.makeText(this, getString(R.string.toast_vpn_denied), Toast.LENGTH_SHORT).show()
        }
    }

    private val notifPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        proceedConnectFlow()
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                ACTION_USB_PERMISSION_UI -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    refreshUsbSummary()
                    if (granted) {
                        ModemRepository.log("UI: USB permission granted")
                        prepareVpnAndStart()
                    } else {
                        Toast.makeText(context, getString(R.string.toast_usb_denied), Toast.LENGTH_SHORT).show()
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    refreshUsbSummary()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        ViewCompat.setOnApplyWindowInsetsListener(binding.root) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            v.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }

        usbManager = getSystemService(USB_SERVICE) as UsbManager

        loadConfigToUi()
        setupListeners()
        observeState()
        registerUsbReceiver()
        refreshUsbSummary()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        refreshUsbSummary()
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(usbReceiver)
        } catch (_: Exception) {
        }
        super.onDestroy()
    }

    private fun registerUsbReceiver() {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION_UI)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbReceiver, filter)
        }
    }

    private fun loadConfigToUi() {
        val cfg = ModemConfig.load(this)
        binding.etApn.setText(cfg.apn)
        binding.etDialNumber.setText(cfg.dialNumber)
        binding.etUser.setText(cfg.username)
        binding.etPass.setText(cfg.password)
        binding.etPin.setText(cfg.simPin)
        binding.etDns1.setText(cfg.customDns1)
        binding.etPortIndex.setText(cfg.forceInterfaceIndex.toString())
    }

    private fun saveConfigFromUi(): ModemConfig {
        val cfg = ModemConfig(
            apn = binding.etApn.text?.toString().orEmpty().trim().ifEmpty { "internet" },
            dialNumber = binding.etDialNumber.text?.toString().orEmpty().trim().ifEmpty { "*99#" },
            username = binding.etUser.text?.toString().orEmpty(),
            password = binding.etPass.text?.toString().orEmpty(),
            simPin = binding.etPin.text?.toString().orEmpty().trim(),
            customDns1 = binding.etDns1.text?.toString().orEmpty().trim(),
            forceInterfaceIndex = binding.etPortIndex.text?.toString()?.toIntOrNull() ?: -1
        )
        ModemConfig.save(this, cfg)
        return cfg
    }

    private fun setupListeners() {
        binding.rowSettingsToggle.setOnClickListener {
            settingsExpanded = !settingsExpanded
            binding.layoutSettingsBody.visibility = if (settingsExpanded) View.VISIBLE else View.GONE
            binding.tvSettingsToggle.text = getString(
                if (settingsExpanded) R.string.settings_hide else R.string.settings_show
            )
        }

        binding.btnToggleVpn.setOnClickListener {
            val phase = ModemRepository.status.value.phase
            if (phase == ConnectionPhase.DISCONNECTED || phase == ConnectionPhase.ERROR) {
                saveConfigFromUi()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    notifPermLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    proceedConnectFlow()
                }
            } else {
                val stopIntent = Intent(this, ModemVpnService::class.java).apply {
                    action = ModemVpnService.ACTION_DISCONNECT
                }
                startService(stopIntent)
            }
        }

        binding.btnRefreshUsb.setOnClickListener {
            refreshUsbSummary()
        }

        binding.btnSaveConfig.setOnClickListener {
            saveConfigFromUi()
            Toast.makeText(this, getString(R.string.toast_settings_saved), Toast.LENGTH_SHORT).show()
        }

        binding.btnClearLogs.setOnClickListener {
            ModemRepository.clearLogs()
        }

        binding.btnCopyLogs.setOnClickListener {
            val logs = ModemRepository.logs.value.joinToString("\n")
            val cm = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("HuaweiStickVpnLogs", logs))
            Toast.makeText(this, getString(R.string.toast_logs_copied), Toast.LENGTH_SHORT).show()
        }

        binding.chipMts.setOnClickListener { applyPreset("internet.mts.ru", "mts", "mts") }
        binding.chipBeeline.setOnClickListener { applyPreset("internet.beeline.ru", "beeline", "beeline") }
        binding.chipMegafon.setOnClickListener { applyPreset("internet", "", "") }
        binding.chipTele2.setOnClickListener { applyPreset("internet.tele2.ru", "", "") }
        binding.chipYota.setOnClickListener { applyPreset("internet.yota", "", "") }
    }

    private fun applyPreset(apn: String, user: String, pass: String) {
        binding.etApn.setText(apn)
        binding.etUser.setText(user)
        binding.etPass.setText(pass)
        saveConfigFromUi()
    }

    private fun proceedConnectFlow() {
        val device = findHuaweiDevice()
        if (device == null) {
            Toast.makeText(this, getString(R.string.toast_connect_otg), Toast.LENGTH_SHORT).show()
            refreshUsbSummary()
            return
        }

        val mode = HuaweiIds.classifyDevice(device)
        if (mode == DetectedModemMode.HILINK_ETHERNET) {
            Toast.makeText(
                this,
                getString(R.string.toast_hilink_unsupported),
                Toast.LENGTH_LONG
            ).show()
            return
        }

        if (!usbManager.hasPermission(device)) {
            val intent = Intent(ACTION_USB_PERMISSION_UI).apply { setPackage(packageName) }
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            } else {
                PendingIntent.FLAG_UPDATE_CURRENT
            }
            val pi = PendingIntent.getBroadcast(this, 0, intent, flags)
            usbManager.requestPermission(device, pi)
        } else {
            prepareVpnAndStart()
        }
    }

    private fun prepareVpnAndStart() {
        val prepareIntent = VpnService.prepare(this)
        if (prepareIntent != null) {
            vpnConsentLauncher.launch(prepareIntent)
        } else {
            startModemService()
        }
    }

    private fun startModemService() {
        val intent = Intent(this, ModemVpnService::class.java).apply {
            action = ModemVpnService.ACTION_CONNECT
        }
        ContextCompat.startForegroundService(this, intent)
    }

    private fun refreshUsbSummary() {
        val huawei = findHuaweiDevice()
        if (huawei == null) {
            val allCount = usbManager.deviceList.size
            ModemRepository.updateStatus {
                it.copy(
                    modemMode = DetectedModemMode.NONE,
                    deviceName = "",
                    vidPid = "",
                    interfaceSummary = if (allCount > 0) getString(R.string.other_usb_devices, allCount) else ""
                )
            }
            return
        }

        val mode = HuaweiIds.classifyDevice(huawei)
        val candidates = HuaweiIds.findSerialCandidates(huawei)
        ModemRepository.updateStatus {
            it.copy(
                modemMode = mode,
                deviceName = huawei.productName ?: "Huawei USB Modem",
                vidPid = HuaweiIds.formatVidPid(huawei),
                interfaceSummary = candidates.joinToString(" | ") { c -> "if#${c.index}" }
            )
        }
    }

    private fun findHuaweiDevice(): UsbDevice? {
        return usbManager.deviceList.values.firstOrNull { it.vendorId == HuaweiIds.VENDOR_HUAWEI }
    }

    private fun observeState() {
        lifecycleScope.launch {
            ModemRepository.status.collect { st ->
                renderStatus(st)
            }
        }
        lifecycleScope.launch {
            ModemRepository.logs.collect { lines ->
                if (lines.isNotEmpty()) {
                    binding.tvLogs.text = lines.takeLast(80).joinToString("\n")
                } else {
                    binding.tvLogs.text = getString(R.string.logs_placeholder)
                }
            }
        }
    }

    private fun renderStatus(st: ModemStatus) {
        binding.tvPhase.text = getString(st.phase.labelRes)

        if (st.networkType.isNotBlank()) {
            binding.chipNetworkType.visibility = View.VISIBLE
            binding.chipNetworkType.text = st.networkType
        } else {
            binding.chipNetworkType.visibility = View.GONE
        }

        val modeLabel = getString(st.modemMode.labelRes)
        val devText = if (st.vidPid.isNotEmpty()) {
            "${st.deviceName} [${st.vidPid}] — $modeLabel"
        } else {
            modeLabel
        }
        binding.tvModemInfo.text = devText

        val netParts = mutableListOf<String>()
        if (st.modemModel.isNotBlank()) netParts += getString(R.string.info_model, st.modemModel)
        if (st.operatorName.isNotBlank()) netParts += getString(R.string.info_operator, st.operatorName)
        if (st.networkType.isNotBlank()) netParts += getString(R.string.info_network, st.networkType)
        if (st.signalCsq != null) {
            val dbm = -113 + 2 * st.signalCsq
            netParts += getString(R.string.info_signal, dbm, st.signalCsq)
        }
        if (st.localIp.isNotBlank()) netParts += getString(R.string.info_ip, st.localIp)
        if (st.dnsServers.isNotEmpty()) netParts += getString(R.string.info_dns, st.dnsServers.joinToString(", "))
        if (st.interfaceSummary.isNotBlank() && st.localIp.isBlank()) {
            netParts += getString(R.string.info_ports, st.interfaceSummary)
        }
        binding.tvNetInfo.text = netParts.joinToString(" • ")

        if (st.lastError.isNotBlank()) {
            binding.cardError.visibility = View.VISIBLE
            binding.tvError.text = st.lastError
        } else {
            binding.cardError.visibility = View.GONE
        }

        val isIdle = st.phase == ConnectionPhase.DISCONNECTED || st.phase == ConnectionPhase.ERROR
        binding.btnToggleVpn.text = getString(if (isIdle) R.string.btn_connect else R.string.btn_disconnect)

        binding.tvRxStats.text = "${formatRate(st.rxBps)} • ${formatBytes(st.rxBytes)}"
        binding.tvTxStats.text = "${formatRate(st.txBps)} • ${formatBytes(st.txBytes)}"
    }

    private fun formatRate(bps: Long): String {
        return when {
            bps < 1024 -> "$bps B/s"
            bps < 1024 * 1024 -> String.format("%.1f KB/s", bps / 1024.0)
            else -> String.format("%.2f MB/s", bps / (1024.0 * 1024.0))
        }
    }

    private fun formatBytes(bytes: Long): String {
        return when {
            bytes < 1024 -> "$bytes B"
            bytes < 1024 * 1024 -> String.format("%.1f KB", bytes / 1024.0)
            bytes < 1024 * 1024 * 1024 -> String.format("%.2f MB", bytes / (1024.0 * 1024.0))
            else -> String.format("%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }
}
