package com.example.huaweistickvpn.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import com.example.huaweistickvpn.model.DetectedModemMode

object HuaweiIds {
    const val VENDOR_HUAWEI = 0x12D1

    // Known unswitched (mass storage / CD-ROM) PIDs for Huawei modems
    val UNSWITCHED_PIDS = setOf(
        0x1446, 0x14FE, 0x1505, 0x151A, 0x1520, 0x1521,
        0x15CA, 0x15CD, 0x15CF, 0x15D0, 0x15D2, 0x1C0B,
        0x1F01, 0x1F02, 0x1F03
    )

    // Known HiLink (CDC-ECM / RNDIS) PIDs
    val HILINK_PIDS = setOf(
        0x14DB, 0x14DC, 0x157C, 0x157D, 0x1F16, 0x1F1E
    )

    // Huawei Mass Storage -> Modem mode switch CBWs (31 bytes each)
    val HUAWEI_NEW_MODE_CBW = byteArrayOf(
        0x55, 0x53, 0x42, 0x43, 0x12, 0x34, 0x56, 0x78,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x11,
        0x06, 0x20, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
    )

    val HUAWEI_NEW_MODE_ALT_CBW = byteArrayOf(
        0x55, 0x53, 0x42, 0x43, 0x12, 0x34, 0x56, 0x78,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x11,
        0x06, 0x20, 0x00, 0x00, 0x01, 0x01, 0x00, 0x01,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
    )

    val SCSI_EJECT_CBW = byteArrayOf(
        0x55, 0x53, 0x42, 0x43, 0x12, 0x34, 0x56, 0x78,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x06, 0x1B,
        0x00, 0x00, 0x00, 0x02, 0x00, 0x00, 0x00, 0x00,
        0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00
    )

    data class SerialInterfaceCandidate(
        val index: Int,
        val usbInterface: UsbInterface,
        val bulkIn: UsbEndpoint,
        val bulkOut: UsbEndpoint,
        val interruptIn: UsbEndpoint?,
        val score: Int,
        val description: String
    )

    fun formatVidPid(device: UsbDevice): String {
        return String.format("%04X:%04X", device.vendorId, device.productId)
    }

    fun classifyDevice(device: UsbDevice): DetectedModemMode {
        if (device.vendorId != VENDOR_HUAWEI) return DetectedModemMode.NONE

        val hasSerialCandidate = findSerialCandidates(device).isNotEmpty()
        if (hasSerialCandidate) {
            return DetectedModemMode.STICK_SERIAL
        }

        val hasCdcEthernet = (0 until device.interfaceCount).any { idx ->
            val iface = device.getInterface(idx)
            (iface.interfaceClass == UsbConstants.USB_CLASS_COMM &&
                (iface.interfaceSubclass == 0x06 || iface.interfaceSubclass == 0x0D)) ||
                (iface.interfaceClass == 0xE0 && iface.interfaceSubclass == 0x01 && iface.interfaceProtocol == 0x03)
        }
        if (hasCdcEthernet || device.productId in HILINK_PIDS) {
            return DetectedModemMode.HILINK_ETHERNET
        }

        val hasMassStorage = (0 until device.interfaceCount).any { idx ->
            device.getInterface(idx).interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE
        }
        if (hasMassStorage || device.productId in UNSWITCHED_PIDS) {
            return DetectedModemMode.MASS_STORAGE
        }

        return DetectedModemMode.NONE
    }

    fun findMassStorageInterface(device: UsbDevice): UsbInterface? {
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_MASS_STORAGE) {
                return iface
            }
        }
        return null
    }

    fun findSerialCandidates(device: UsbDevice): List<SerialInterfaceCandidate> {
        val candidates = mutableListOf<SerialInterfaceCandidate>()

        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            val cls = iface.interfaceClass
            val sub = iface.interfaceSubclass
            val proto = iface.interfaceProtocol

            // Skip Mass Storage, HID, Audio, Hub, and Ethernet Control
            if (cls == UsbConstants.USB_CLASS_MASS_STORAGE ||
                cls == UsbConstants.USB_CLASS_HID ||
                cls == UsbConstants.USB_CLASS_HUB
            ) {
                continue
            }
            // Skip Huawei NCM / CDC-ECM / CDC-NCM network interfaces
            if (cls == UsbConstants.USB_CLASS_VENDOR_SPEC && (proto == 0x16 || proto == 0x46 || proto == 0x76)) {
                continue
            }
            if (cls == UsbConstants.USB_CLASS_COMM && (sub == 0x06 || sub == 0x0D)) {
                continue
            }
            // Only accept Vendor Specific (0xFF) or CDC Data/ACM (0x0A / 0x02)
            if (cls != UsbConstants.USB_CLASS_VENDOR_SPEC &&
                cls != UsbConstants.USB_CLASS_CDC_DATA &&
                cls != UsbConstants.USB_CLASS_COMM
            ) {
                continue
            }

            var bulkIn: UsbEndpoint? = null
            var bulkOut: UsbEndpoint? = null
            var intIn: UsbEndpoint? = null

            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                when {
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                        ep.direction == UsbConstants.USB_DIR_IN -> bulkIn = ep
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK &&
                        ep.direction == UsbConstants.USB_DIR_OUT -> bulkOut = ep
                    ep.type == UsbConstants.USB_ENDPOINT_XFER_INT &&
                        ep.direction == UsbConstants.USB_DIR_IN -> intIn = ep
                }
            }

            if (bulkIn != null && bulkOut != null) {
                var score = 0
                // Huawei Modem port protocols: 0x01 (3G Modem), 0x10 (Modem), 0x31, etc.
                if (proto == 0x01 || proto == 0x10 || proto == 0x31 || proto == 0x61) score += 100
                // PCUI/App protocols are usually 0x02, 0x12, 0x13, 0x32
                if (proto == 0x02 || proto == 0x12 || proto == 0x32) score += 20
                if (intIn != null) score += 50
                if (i == 0) score += 15
                if (cls == UsbConstants.USB_CLASS_VENDOR_SPEC) score += 10

                val desc = "if#$i cls=0x${cls.toString(16)} sub=0x${sub.toString(16)} proto=0x${proto.toString(16)} ep=${iface.endpointCount}"
                candidates += SerialInterfaceCandidate(
                    index = i,
                    usbInterface = iface,
                    bulkIn = bulkIn,
                    bulkOut = bulkOut,
                    interruptIn = intIn,
                    score = score,
                    description = desc
                )
            }
        }

        return candidates.sortedByDescending { it.score }
    }

    fun selectModemInterface(device: UsbDevice, forceIndex: Int = -1): SerialInterfaceCandidate? {
        val candidates = findSerialCandidates(device)
        if (candidates.isEmpty()) return null
        if (forceIndex >= 0) {
            return candidates.firstOrNull { it.index == forceIndex } ?: candidates.first()
        }
        return candidates.first()
    }

    fun selectPcuiInterface(device: UsbDevice, modemIndex: Int): SerialInterfaceCandidate? {
        val secondary = findSerialCandidates(device).filter { it.index != modemIndex }
        if (secondary.isEmpty()) return null
        return secondary.firstOrNull {
            val proto = it.usbInterface.interfaceProtocol
            proto == 0x02 || proto == 0x12 || proto == 0x32 || proto == 0x03
        } ?: secondary.last()
    }
}
