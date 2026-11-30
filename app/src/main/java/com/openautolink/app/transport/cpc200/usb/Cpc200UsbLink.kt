// SPDX-License-Identifier: GPL-3.0-or-later
//
// UsbDeviceConnection-backed Cpc200Link. Interface claim logic ported from carlink_native
// usb/UsbDeviceWrapper.kt (MIT License): never claim the mass-storage interface.
package com.openautolink.app.transport.cpc200.usb

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import com.openautolink.app.transport.cpc200.Cpc200Link

/** Pure description of an android UsbDevice (no permission needed for descriptors). */
fun UsbDevice.toInfo(): UsbDeviceInfo = UsbDeviceInfo(
    path = deviceName,
    vendorId = vendorId,
    productId = productId,
    interfaces = (0 until interfaceCount).map { i ->
        val itf = getInterface(i)
        var bulkIn = false
        var bulkOut = false
        for (e in 0 until itf.endpointCount) {
            val ep = itf.getEndpoint(e)
            if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                if (ep.direction == UsbConstants.USB_DIR_IN) bulkIn = true else bulkOut = true
            }
        }
        UsbInterfaceInfo(i, itf.interfaceClass, itf.interfaceSubclass, itf.interfaceProtocol, bulkIn, bulkOut)
    },
)

class Cpc200UsbLink private constructor(
    private val connection: UsbDeviceConnection,
    private val usbInterface: UsbInterface,
    private val inEp: UsbEndpoint,
    private val outEp: UsbEndpoint,
    override val path: String,
    private val log: (String) -> Unit,
) : Cpc200Link {

    @Volatile private var closed = false

    override fun write(bytes: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        return connection.bulkTransfer(outEp, bytes, bytes.size, timeoutMs)
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        if (closed) return -1
        return connection.bulkTransfer(inEp, buffer, minOf(buffer.size, MAX_READ), timeoutMs)
    }

    override fun close() {
        if (closed) return
        closed = true
        runCatching { connection.releaseInterface(usbInterface) }
        runCatching { connection.close() }
        log("[USB] $path closed")
    }

    companion object {
        /** Keep each IN transfer within the size every Android USB host stack accepts. */
        const val MAX_READ = 16 * 1024

        /** Requires permission. Returns null (and logs why) when the link cannot be opened. */
        fun open(usbManager: UsbManager, device: UsbDevice, log: (String) -> Unit): Cpc200UsbLink? {
            val path = device.deviceName
            val info = device.toInfo()
            val chosen = Cpc200UsbSelection.protocolInterface(info)
            if (chosen == null) {
                log("[USB] $path no vendor bulk interface (${Cpc200UsbSelection.classify(info)}): $info")
                return null
            }
            val conn = try {
                usbManager.openDevice(device)
            } catch (t: Throwable) {
                log("[USB] $path openDevice threw ${t.javaClass.simpleName}: ${t.message}")
                null
            } ?: run {
                log("[USB] $path openDevice returned null (detached or no permission)")
                return null
            }
            val serial = runCatching { device.serialNumber }.getOrNull()
            log("[USB_ID] $path ${info.id} manufacturer=${device.manufacturerName} product=${device.productName} serial=$serial")
            val itf = device.getInterface(chosen.index)
            var inEp: UsbEndpoint? = null
            var outEp: UsbEndpoint? = null
            for (e in 0 until itf.endpointCount) {
                val ep = itf.getEndpoint(e)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_IN) { if (inEp == null) inEp = ep } else { if (outEp == null) outEp = ep }
            }
            if (inEp == null || outEp == null || !conn.claimInterface(itf, true)) {
                log("[USB] $path claim of if${chosen.index} failed (in=${inEp != null} out=${outEp != null})")
                runCatching { conn.close() }
                return null
            }
            log("[USB] $path claimed if${chosen.index} class=0x%02x IN=0x%02x OUT=0x%02x maxPacket=%d"
                .format(chosen.interfaceClass, inEp.address, outEp.address, inEp.maxPacketSize))
            return Cpc200UsbLink(conn, itf, inEp, outEp, path, log)
        }
    }
}
