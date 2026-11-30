// SPDX-License-Identifier: GPL-3.0-or-later
//
// Pure description + selection of the dongle's protocol interface. No android.* imports;
// Cpc200UsbLink converts UsbDevice into [UsbDeviceInfo].
package com.openautolink.app.transport.cpc200.usb

import com.openautolink.app.transport.cpc200.Cpc200UsbIds

data class UsbInterfaceInfo(
    val index: Int,
    val interfaceClass: Int,
    val subclass: Int,
    val protocol: Int,
    val hasBulkIn: Boolean,
    val hasBulkOut: Boolean,
) {
    override fun toString(): String =
        "if$index class=0x%02x sub=0x%02x proto=0x%02x bulkIn=$hasBulkIn bulkOut=$hasBulkOut"
            .format(interfaceClass, subclass, protocol)
}

data class UsbDeviceInfo(
    /** e.g. /dev/bus/usb/001/007 */
    val path: String,
    val vendorId: Int,
    val productId: Int,
    val interfaces: List<UsbInterfaceInfo>,
) {
    val id: String get() = Cpc200UsbIds.describe(vendorId, productId)
    override fun toString(): String = "$path $id [${interfaces.joinToString("; ")}]"
}

object Cpc200UsbSelection {
    const val CLASS_VENDOR = 0xFF
    const val CLASS_MASS_STORAGE = 0x08

    enum class Kind {
        /** Not a Carlinkit dongle. */
        NOT_DONGLE,
        /** Dongle with a vendor bulk interface: the CarPlay protocol is reachable. */
        PROTOCOL,
        /**
         * Dongle that only exposes mass storage (U-Disk personality). No host USB message can
         * reach it; claiming the storage interface would push protocol bytes into a SCSI pipe,
         * which this app never does.
         */
        STORAGE_ONLY,
        /** Dongle without any usable interface (still enumerating?). */
        NO_USABLE_INTERFACE,
    }

    fun classify(d: UsbDeviceInfo): Kind = when {
        !Cpc200UsbIds.matches(d.vendorId, d.productId) -> Kind.NOT_DONGLE
        protocolInterface(d) != null -> Kind.PROTOCOL
        d.interfaces.any { it.interfaceClass == CLASS_MASS_STORAGE } -> Kind.STORAGE_ONLY
        else -> Kind.NO_USABLE_INTERFACE
    }

    /** The vendor-class interface with a bulk IN + OUT pair. Never mass storage. */
    fun protocolInterface(d: UsbDeviceInfo): UsbInterfaceInfo? =
        d.interfaces.firstOrNull {
            it.interfaceClass == CLASS_VENDOR && it.hasBulkIn && it.hasBulkOut
        } ?: d.interfaces.firstOrNull {
            // Some firmwares report class 0 on the interface; accept anything with a bulk pair
            // that is not storage.
            it.interfaceClass != CLASS_MASS_STORAGE && it.hasBulkIn && it.hasBulkOut
        }

    /** Pick the best dongle from the bus: a PROTOCOL one first. */
    fun pick(devices: List<UsbDeviceInfo>): UsbDeviceInfo? {
        val dongles = devices.filter { classify(it) != Kind.NOT_DONGLE }
        return dongles.firstOrNull { classify(it) == Kind.PROTOCOL } ?: dongles.firstOrNull()
    }
}
