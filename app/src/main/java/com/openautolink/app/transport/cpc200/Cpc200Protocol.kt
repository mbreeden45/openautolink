// SPDX-License-Identifier: GPL-3.0-or-later
//
// CPC200-CCPA (Carlinkit) USB protocol constants and message types.
//
// Portions ported from carlink_native (https://github.com/mbreeden45/carlink_native,
// originally lvalen91/Carlink_native and MotoInsight/Carlink_native), MIT License.
// See THIRD_PARTY_LICENSES.md.
//
// Pure Kotlin: no android.* imports, so it is unit-testable on the JVM.
package com.openautolink.app.transport.cpc200

/** Every frame on the wire starts with this little-endian magic. */
const val CPC200_MAGIC: Int = 0x55aa55aa

/** magic(4) + payloadLength(4) + type(4) + ~type(4). */
const val CPC200_HEADER_SIZE: Int = 16

/** The 20-byte video sub-header in front of each H.264 access unit. */
const val CPC200_VIDEO_HEADER_SIZE: Int = 20

/** Sanity cap for a single payload. Video frames at 2400x960 are well under this. */
const val CPC200_MAX_PAYLOAD: Int = 4 * 1024 * 1024

/** USB identity of the dongle. Only Carlinkit's own VID/PIDs: single-user build. */
object Cpc200UsbIds {
    const val VENDOR_ID = 0x1314
    val PRODUCT_IDS: Set<Int> = setOf(0x1520, 0x1521)

    fun matches(vendorId: Int, productId: Int): Boolean =
        vendorId == VENDOR_ID && productId in PRODUCT_IDS

    fun describe(vendorId: Int, productId: Int): String =
        "%04x:%04x".format(vendorId, productId)
}

enum class Cpc200MessageType(val id: Int) {
    OPEN(0x01),
    PLUGGED(0x02),
    PHASE(0x03),
    UNPLUGGED(0x04),
    TOUCH(0x05),
    VIDEO_DATA(0x06),
    AUDIO_DATA(0x07),
    COMMAND(0x08),
    LOGO_TYPE(0x09),
    BLUETOOTH_ADDRESS(0x0A),
    BLUETOOTH_PIN(0x0C),
    BLUETOOTH_DEVICE_NAME(0x0D),
    WIFI_DEVICE_NAME(0x0E),
    DISCONNECT_PHONE(0x0F),
    BLUETOOTH_PAIRED_LIST(0x12),
    MANUFACTURER_INFO(0x14),
    CLOSE_ADAPTER(0x15),
    MULTI_TOUCH(0x17),
    HI_CAR_LINK(0x18),
    BOX_SETTINGS(0x19),
    NETWORK_MAC_ADDRESS(0x23),
    NETWORK_MAC_ADDRESS_ALT(0x24),
    MEDIA_DATA(0x2A),
    SEND_FILE(0x99),
    HEARTBEAT(0xAA),
    SOFTWARE_VERSION(0xCC),
    UNKNOWN(-1);

    companion object {
        private val byId = entries.associateBy { it.id }
        fun fromId(id: Int): Cpc200MessageType = byId[id] ?: UNKNOWN
    }
}

/** COMMAND (0x08) payload values. Only the ones this build sends or logs by name. */
enum class Cpc200Command(val id: Int) {
    INVALID(0),
    START_RECORD_AUDIO(1),
    STOP_RECORD_AUDIO(2),
    REQUEST_HOST_UI(3),
    SIRI(5),
    MIC(7),
    /** Request a keyframe (IDR) from the phone via the dongle. */
    FRAME(12),
    BOX_MIC(15),
    ENABLE_NIGHT_MODE(16),
    DISABLE_NIGHT_MODE(17),
    AUDIO_TRANSFER_ON(22),
    AUDIO_TRANSFER_OFF(23),
    WIFI_24G(24),
    WIFI_5G(25),
    HOME(200),
    PLAY(201),
    PAUSE(202),
    NEXT(204),
    PREV(205),
    REQUEST_VIDEO_FOCUS(500),
    RELEASE_VIDEO_FOCUS(501),
    WIFI_ENABLE(1000),
    AUTO_CONNECT_ENABLE(1001),
    WIFI_CONNECT(1002),
    SCANNING_DEVICE(1003),
    DEVICE_FOUND(1004),
    DEVICE_NOT_FOUND(1005),
    CONNECT_DEVICE_FAILED(1006),
    BT_CONNECTED(1007),
    BT_DISCONNECTED(1008),
    WIFI_CONNECTED(1009),
    PROJECTION_DISCONNECTED(1010),
    BT_PAIR_START(1011),
    WIFI_PAIR(1012);

    companion object {
        private val byId = entries.associateBy { it.id }
        fun fromId(id: Int): Cpc200Command = byId[id] ?: INVALID
    }
}

/** Files on the dongle the host writes with SEND_FILE. */
enum class Cpc200File(val path: String) {
    DPI("/tmp/screen_dpi"),
    NIGHT_MODE("/tmp/night_mode"),
    ANDROID_WORK_MODE("/etc/android_work_mode"),
}

enum class Cpc200PhoneType(val id: Int) {
    ANDROID_MIRROR(1),
    CARPLAY(3),
    IPHONE_MIRROR(4),
    ANDROID_AUTO(5),
    HI_CAR(6),
    UNKNOWN(-1);

    companion object {
        private val byId = entries.associateBy { it.id }
        fun fromId(id: Int): Cpc200PhoneType = byId[id] ?: UNKNOWN
    }
}

/** Single-touch actions (TOUCH 0x05). */
enum class Cpc200TouchAction(val id: Int) { DOWN(14), MOVE(15), UP(16) }

/** Multi-touch actions (MULTI_TOUCH 0x17). */
enum class Cpc200MultiTouchAction(val id: Int) { UP(0), DOWN(1), MOVE(2) }

/** PCM formats the dongle uses, by the decodeType field of AUDIO_DATA. */
data class Cpc200PcmFormat(val sampleRate: Int, val channels: Int)

object Cpc200AudioFormats {
    private val byDecodeType = mapOf(
        1 to Cpc200PcmFormat(44_100, 2),
        2 to Cpc200PcmFormat(44_100, 2),
        3 to Cpc200PcmFormat(8_000, 1),
        4 to Cpc200PcmFormat(48_000, 2),
        5 to Cpc200PcmFormat(16_000, 1),
        6 to Cpc200PcmFormat(24_000, 1),
        7 to Cpc200PcmFormat(16_000, 2),
    )

    fun fromDecodeType(decodeType: Int): Cpc200PcmFormat? = byDecodeType[decodeType]
}

/**
 * Session configuration sent in OPEN, BOX_SETTINGS and the DPI file.
 *
 * Defaults are the target car: GM gminfo37, 2400x960 @ 60 Hz, 200 dpi.
 */
data class Cpc200Config(
    val width: Int = 2400,
    val height: Int = 960,
    val fps: Int = 60,
    val dpi: Int = 200,
    /** OPEN "format" field. 5 = H.264 as used by carlink_native. */
    val format: Int = 5,
    val iBoxVersion: Int = 2,
    val packetMax: Int = 49_152,
    val phoneWorkMode: Int = 2,
    val boxName: String = "OALCarPlay",
    val mediaDelay: Int = 300,
    /** 48 kHz media (mediaSound=1). */
    val mediaSampleRate: Int = 48_000,
    /**
     * 0 = normal, 1 = clear, 2 = HD (24 kHz). Always clamped to <= 1 on the wire: 24 kHz mic
     * frames (960 B) overflow the dongle's 640-byte audio-input buffer and calls/Siri go silent.
     */
    val callQuality: Int = 1,
    /** Use the head unit microphone (COMMAND MIC), never the box (it has none: "Box No Mic!"). */
    val useHostMic: Boolean = true,
    /** Dongle radio band toward the phone; this is the DONGLE's Wi-Fi, not the head unit's. */
    val dongleWifi5g: Boolean = true,
) {
    val wireCallQuality: Int get() = callQuality.coerceIn(0, 1)
}
