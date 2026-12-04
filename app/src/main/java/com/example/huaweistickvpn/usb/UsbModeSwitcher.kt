package com.example.huaweistickvpn.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbManager
import com.example.huaweistickvpn.model.ModemRepository

object UsbModeSwitcher {

    /**
     * Sends Huawei usb_modeswitch SCSI CBW packets over the Mass Storage Bulk-OUT endpoint
     * so the stick re-enumerates with serial PPP/AT interfaces.
     */
    fun switchToModemMode(usbManager: UsbManager, device: UsbDevice): Boolean {
        val msInterface = HuaweiIds.findMassStorageInterface(device)
        if (msInterface == null) {
            ModemRepository.log("ModeSwitch: Mass Storage interface not found on ${HuaweiIds.formatVidPid(device)}")
            return false
        }

        var bulkOut: UsbEndpoint? = null
        var bulkIn: UsbEndpoint? = null
        for (i in 0 until msInterface.endpointCount) {
            val ep = msInterface.getEndpoint(i)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_OUT) bulkOut = ep
                if (ep.direction == UsbConstants.USB_DIR_IN) bulkIn = ep
            }
        }

        if (bulkOut == null) {
            ModemRepository.log("ModeSwitch: Bulk-OUT endpoint not found")
            return false
        }

        val connection = usbManager.openDevice(device)
        if (connection == null) {
            ModemRepository.log("ModeSwitch: failed to open USB device")
            return false
        }

        return try {
            if (!connection.claimInterface(msInterface, true)) {
                ModemRepository.log("ModeSwitch: failed to claim Mass Storage interface")
                return false
            }

            val commands = listOf(
                "HuaweiNewMode" to HuaweiIds.HUAWEI_NEW_MODE_CBW,
                "HuaweiNewModeAlt" to HuaweiIds.HUAWEI_NEW_MODE_ALT_CBW,
                "ScsiEject" to HuaweiIds.SCSI_EJECT_CBW
            )

            var sentAny = false
            val cswBuf = ByteArray(13)
            for ((name, cbw) in commands) {
                val res = connection.bulkTransfer(bulkOut, cbw, cbw.size, 2000)
                ModemRepository.log("ModeSwitch [$name]: bulkTransfer -> $res")
                if (res > 0) {
                    sentAny = true
                    if (bulkIn != null) {
                        // Drain optional CSW; device disconnecting here returns < 0 which is expected
                        connection.bulkTransfer(bulkIn, cswBuf, cswBuf.size, 300)
                    }
                    break
                }
            }

            try {
                connection.releaseInterface(msInterface)
            } catch (_: Exception) {
            }
            sentAny
        } finally {
            try {
                connection.close()
            } catch (_: Exception) {
            }
        }
    }
}
