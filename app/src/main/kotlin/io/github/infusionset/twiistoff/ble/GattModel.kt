package io.github.infusionset.twiistoff.ble

import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattService
import java.util.UUID

/** Immutable snapshot of a discovered GATT tree, for display. */
data class GattServiceModel(
    val uuid: UUID,
    val name: String?,
    val characteristics: List<GattCharacteristicModel>,
)

data class GattCharacteristicModel(
    val serviceUuid: UUID,
    val serviceInstanceId: Int,
    val uuid: UUID,
    val instanceId: Int,
    val name: String?,
    val properties: Int,
    val descriptorUuids: List<UUID>,
) {
    /** Stable key; UUID alone is ambiguous when a characteristic repeats across services/instances. */
    val key: String get() = "$serviceUuid/$serviceInstanceId/$uuid/$instanceId"

    val canRead get() = properties and BluetoothGattCharacteristic.PROPERTY_READ != 0
    val canWrite get() = properties and BluetoothGattCharacteristic.PROPERTY_WRITE != 0
    val canWriteNoResponse get() = properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE != 0
    val canNotify get() = properties and BluetoothGattCharacteristic.PROPERTY_NOTIFY != 0
    val canIndicate get() = properties and BluetoothGattCharacteristic.PROPERTY_INDICATE != 0

    fun propertyLabels(): String = buildList {
        if (canRead) add("READ")
        if (canWrite) add("WRITE")
        if (canWriteNoResponse) add("WRITE_NR")
        if (canNotify) add("NOTIFY")
        if (canIndicate) add("INDICATE")
        if (properties and BluetoothGattCharacteristic.PROPERTY_SIGNED_WRITE != 0) add("SIGNED_WRITE")
        if (properties and BluetoothGattCharacteristic.PROPERTY_BROADCAST != 0) add("BROADCAST")
        if (properties and BluetoothGattCharacteristic.PROPERTY_EXTENDED_PROPS != 0) add("EXT")
    }.joinToString(" | ").ifEmpty { "none" }
}

internal fun BluetoothGattService.toModel(): GattServiceModel = GattServiceModel(
    uuid = uuid,
    name = WellKnownUuids.nameOf(uuid),
    characteristics = characteristics.map { c ->
        GattCharacteristicModel(
            serviceUuid = uuid,
            serviceInstanceId = instanceId,
            uuid = c.uuid,
            instanceId = c.instanceId,
            name = WellKnownUuids.nameOf(c.uuid),
            properties = c.properties,
            descriptorUuids = c.descriptors.map { it.uuid },
        )
    },
)

/**
 * Labels so the explorer is readable.
 *
 * - Standard Bluetooth SIG / Nordic UUIDs are public and generic.
 * - The `e533*` UUIDs were observed in a cleartext GATT discovery of a real pump. They are listed
 *   by UUID ONLY so they stand out; their roles are described in docs/driver/index.md, not here.
 */
object WellKnownUuids {
    private fun short(v: Int) = UUID.fromString("0000%04x-0000-1000-8000-00805f9b34fb".format(v))

    private val names: Map<UUID, String> = mapOf(
        short(0x1800) to "Generic Access",
        short(0x1801) to "Generic Attribute",
        short(0x180A) to "Device Information",
        short(0x180F) to "Battery Service",
        short(0x2A00) to "Device Name",
        short(0x2A01) to "Appearance",
        short(0x2A04) to "Peripheral Preferred Connection Parameters",
        short(0x2A05) to "Service Changed",
        short(0x2A19) to "Battery Level",
        short(0x2A24) to "Model Number",
        short(0x2A25) to "Serial Number",
        short(0x2A26) to "Firmware Revision",
        short(0x2A27) to "Hardware Revision",
        short(0x2A28) to "Software Revision",
        short(0x2A29) to "Manufacturer Name",
        short(0x2902) to "Client Characteristic Configuration",
        // Nordic DFU (secure DFU service, 16-bit UUID FE59) and legacy DFU service.
        short(0xFE59) to "Nordic Secure DFU",
        UUID.fromString("00001530-1212-efde-1523-785feabcd123") to "Nordic Legacy DFU",
    )

    /** Twiist proprietary app service seen in a pump capture. Role/semantics unverified. */
    val TWIIST_SERVICE: UUID = UUID.fromString("e5331fe0-977c-11e5-a837-0800200c9a66")

    /** The nine characteristics seen under [TWIIST_SERVICE] in the capture (UUID only; roles unknown). */
    val TWIIST_CHARACTERISTICS: Set<UUID> = listOf(
        "e5332001", "e5332018", "e533201c", "e5332022", "e5332023", "e5332024", "e5332025", "e5332026", "e5332027",
    ).map { UUID.fromString("$it-977c-11e5-a837-0800200c9a66") }.toSet()

    /** Nordic Secure DFU buttonless characteristic, bond-sharing variant (seen in the capture). */
    val DFU_BUTTONLESS_BONDED: UUID = UUID.fromString("8ec90004-f315-4f60-9fb8-838830daea50")

    private val labelled: Map<UUID, String> = names + mapOf(
        TWIIST_SERVICE to "Twiist app service (e533…, unverified role)",
        DFU_BUTTONLESS_BONDED to "Nordic Buttonless DFU, with bond sharing",
        UUID.fromString("8ec90003-f315-4f60-9fb8-838830daea50") to "Nordic Buttonless DFU, no bonds",
        UUID.fromString("8ec90001-f315-4f60-9fb8-838830daea50") to "Nordic DFU Control Point",
        UUID.fromString("8ec90002-f315-4f60-9fb8-838830daea50") to "Nordic DFU Packet",
    ) + TWIIST_CHARACTERISTICS.associateWith { "Twiist characteristic (role unverified)" }

    fun nameOf(uuid: UUID): String? = labelled[uuid]

    /** True for UUIDs that should visually stand out in the GATT tree. */
    fun isHighlighted(uuid: UUID): Boolean =
        uuid == TWIIST_SERVICE || uuid in TWIIST_CHARACTERISTICS || uuid == short(0xFE59) ||
            uuid == DFU_BUTTONLESS_BONDED || uuid == UUID.fromString("00001530-1212-efde-1523-785feabcd123")

    /** True for the Twiist app service or any of its characteristics. */
    fun isTwiistApp(uuid: UUID): Boolean = uuid == TWIIST_SERVICE || uuid in TWIIST_CHARACTERISTICS
}
