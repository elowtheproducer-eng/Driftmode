package com.driftmode.telemetry

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Builds synthetic little-endian Forza packets from the spec's offset table (hardcoded here on purpose). */
object PacketBuilder {
    fun build(length: Int = 324, fill: (ByteBuffer) -> Unit): ByteArray {
        val bb = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN)
        fill(bb)
        return bb.array()
    }

    fun typical(length: Int = 324, vx: Float = 3f, vz: Float = 20f, speed: Float = 20.223f): ByteArray =
        build(length) { b ->
            b.putInt(0, 1)                // IsRaceOn
            b.putInt(4, 123456)           // TimestampMS
            b.putFloat(32, vx)
            b.putFloat(36, 0.1f)
            b.putFloat(40, vz)
            b.putFloat(48, 0.75f)         // AngularVelocityY
            b.putFloat(164, 0.11f)
            b.putFloat(168, 0.22f)
            b.putFloat(172, 1.33f)
            b.putFloat(176, 1.44f)
            b.putInt(212, 3456)           // CarOrdinal
            b.putFloat(256, speed)
            b.put(315, 200.toByte())      // Accel
            b.put(316, 17.toByte())       // Brake
            b.put(317, 5.toByte())        // Clutch
            b.put(318, 255.toByte())      // HandBrake
            b.put(319, 4)                 // Gear
            b.put(320, (-100).toByte())   // Steer
        }
}

class ForzaPacketTest {

    @Test
    fun offsets_matchTheSpecTable() {
        assertEquals(324, ForzaOffsets.PACKET_LENGTH)
        assertEquals(323, ForzaOffsets.PACKET_LENGTH_SHORT)
        assertEquals(0, ForzaOffsets.IS_RACE_ON)
        assertEquals(4, ForzaOffsets.TIMESTAMP_MS)
        assertEquals(32, ForzaOffsets.VELOCITY_X)
        assertEquals(36, ForzaOffsets.VELOCITY_Y)
        assertEquals(40, ForzaOffsets.VELOCITY_Z)
        assertEquals(48, ForzaOffsets.ANGULAR_VELOCITY_Y)
        assertEquals(164, ForzaOffsets.TIRE_SLIP_ANGLE_FL)
        assertEquals(168, ForzaOffsets.TIRE_SLIP_ANGLE_FR)
        assertEquals(172, ForzaOffsets.TIRE_SLIP_ANGLE_RL)
        assertEquals(176, ForzaOffsets.TIRE_SLIP_ANGLE_RR)
        assertEquals(212, ForzaOffsets.CAR_ORDINAL)
        assertEquals(256, ForzaOffsets.SPEED)
        assertEquals(315, ForzaOffsets.ACCEL)
        assertEquals(316, ForzaOffsets.BRAKE)
        assertEquals(317, ForzaOffsets.CLUTCH)
        assertEquals(318, ForzaOffsets.HANDBRAKE)
        assertEquals(319, ForzaOffsets.GEAR)
        assertEquals(320, ForzaOffsets.STEER)
    }

    @Test
    fun parse_324ByteLittleEndianPacket_readsEveryConsumedField() {
        val out = ForzaTelemetry()
        val res = ForzaPacket.parse(PacketBuilder.typical(), 324, out)
        assertEquals(ForzaPacket.OK, res)
        assertEquals(324, out.packetLength)
        assertEquals(1, out.raceOn)
        assertEquals(123456, out.timestampMs)
        assertEquals(3f, out.vx, 0f)
        assertEquals(0.1f, out.vy, 0f)
        assertEquals(20f, out.vz, 0f)
        assertEquals(0.75f, out.angVelY, 0f)
        assertEquals(0.11f, out.slipFL, 0f)
        assertEquals(0.22f, out.slipFR, 0f)
        assertEquals(1.33f, out.slipRL, 0f)
        assertEquals(1.44f, out.slipRR, 0f)
        assertEquals(3456, out.carOrdinal)
        assertEquals(20.223f, out.speed, 0f)
        assertEquals(200, out.accel)
        assertEquals(17, out.brake)
        assertEquals(5, out.clutch)
        assertEquals(255, out.handBrake)
        assertEquals(4, out.gear)
        assertEquals(-100, out.steer)
    }

    @Test
    fun parse_rightSteerIsPositive() {
        val bytes = PacketBuilder.typical().also { it[320] = 127.toByte() }
        val out = ForzaTelemetry()
        assertEquals(ForzaPacket.OK, ForzaPacket.parse(bytes, 324, out))
        assertEquals(127, out.steer)
    }

    @Test
    fun parse_acceptsLength323() {
        val out = ForzaTelemetry()
        val res = ForzaPacket.parse(PacketBuilder.typical(323), 323, out)
        assertEquals(ForzaPacket.OK, res)
        assertEquals(323, out.packetLength)
        assertEquals(-100, out.steer)
    }

    @Test
    fun parse_onlyRejectsPacketsTooShortForVelocity_everythingElseIsAccepted() {
        val out = ForzaTelemetry()
        assertEquals(ForzaPacket.BAD_LENGTH, ForzaPacket.parse(ByteArray(30), 30, out))
        assertEquals(ForzaPacket.BAD_LENGTH, ForzaPacket.parse(PacketBuilder.typical(324), 0, out))
        assertEquals(ForzaPacket.BAD_LENGTH, ForzaPacket.parse(PacketBuilder.typical(324), 51, out))
        // short or odd sizes are accepted now, missing fields read as 0
        assertEquals(ForzaPacket.PARTIAL, ForzaPacket.parse(ByteArray(100), 100, out))
        assertEquals(ForzaPacket.PARTIAL, ForzaPacket.parse(PacketBuilder.typical(324), 320, out)) // steer byte (320) cut off
        assertEquals(ForzaPacket.OK, ForzaPacket.parse(PacketBuilder.typical(324), 322, out))
        assertEquals(ForzaPacket.OK, ForzaPacket.parse(ByteArray(2000), 2000, out))
        assertTrue(ForzaPacket.isUsable(ForzaPacket.PARTIAL))
        assertFalse(ForzaPacket.isUsable(ForzaPacket.BAD_LENGTH))
    }

    @Test
    fun parse_sledOnlyPacket_readsVelocityAndFallsBackToComputedSpeed() {
        val out = ForzaTelemetry()
        val sled = PacketBuilder.typical(324).copyOf(232)
        assertEquals(ForzaPacket.PARTIAL, ForzaPacket.parse(sled, 232, out))
        assertEquals(1, out.raceOn)
        assertEquals(3f, out.vx, 0f)
        assertEquals(20f, out.vz, 0f)
        assertEquals(0.75f, out.angVelY, 0f)
        assertEquals(3456, out.carOrdinal)
        assertEquals(20.223f, out.speed, 0.01f) // hypot(3, 20)
        assertEquals(0, out.steer)
        assertTrue(ForzaPacket.speedMatchesVelocity(out.speed, out.vx, out.vz))
    }

    @Test
    fun parse_motorsportLayouts_311And331Bytes_useNoGap() {
        for (len in intArrayOf(311, 331)) {
            val bytes = PacketBuilder.build(len) { b ->
                b.putInt(0, 1)
                b.putFloat(32, 3f); b.putFloat(40, 20f)
                b.putFloat(244, 20.223f)   // Speed, Motorsport offset
                b.put(303, 200.toByte())    // Accel
                b.put(304, 17.toByte())     // Brake
                b.put(307, 4)               // Gear
                b.put(308, (-100).toByte()) // Steer
            }
            val out = ForzaTelemetry()
            assertEquals("len $len", ForzaPacket.OK, ForzaPacket.parse(bytes, len, out))
            assertEquals(0, out.layoutGap)
            assertEquals(20.223f, out.speed, 0f)
            assertEquals(200, out.accel)
            assertEquals(17, out.brake)
            assertEquals(4, out.gear)
            assertEquals(-100, out.steer)
        }
    }

    @Test
    fun parse_horizonLayoutIsDetectedEvenForOddLengths() {
        for (len in intArrayOf(321, 323, 324, 340, 500)) {
            val out = ForzaTelemetry()
            val res = ForzaPacket.parse(PacketBuilder.typical(len), len, out)
            assertTrue("len $len -> $res", ForzaPacket.isUsable(res))
            assertEquals(12, out.layoutGap)
            assertEquals(20.223f, out.speed, 0f)
            assertEquals(-100, out.steer)
        }
    }

    @Test
    fun parse_longerPacketsKeepTheLeadingLayout() {
        val out = ForzaTelemetry()
        val long = ByteArray(331).also { System.arraycopy(PacketBuilder.typical(), 0, it, 0, 324) }
        assertEquals(ForzaPacket.OK, ForzaPacket.parse(long, 331, out))
        assertEquals(331, out.packetLength)
        assertEquals(20f, out.vz, 0f)
    }

    @Test
    fun parse_replacesNaNAndInfinityWithZeroInsteadOfRejecting() {
        val out = ForzaTelemetry()
        assertEquals(ForzaPacket.OK, ForzaPacket.parse(PacketBuilder.typical(vx = Float.NaN), 324, out))
        assertEquals(0f, out.vx, 0f)
        assertEquals(ForzaPacket.OK, ForzaPacket.parse(PacketBuilder.typical(vz = Float.POSITIVE_INFINITY), 324, out))
        assertEquals(0f, out.vz, 0f)
        assertEquals(ForzaPacket.OK, ForzaPacket.parse(PacketBuilder.typical(speed = Float.NaN), 324, out))
        assertEquals(0f, out.speed, 0f)
        val slipNaN = PacketBuilder.typical().also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putFloat(172, Float.NaN)
        }
        assertEquals(ForzaPacket.OK, ForzaPacket.parse(slipNaN, 324, out))
        assertEquals(0f, out.slipRL, 0f)
        assertEquals(20f, out.vz, 0f)
    }

    @Test
    fun parse_raceOffIsParsedAndReportedNotRejected() {
        val bytes = PacketBuilder.typical().also {
            ByteBuffer.wrap(it).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 0)
        }
        val out = ForzaTelemetry()
        assertEquals(ForzaPacket.OK, ForzaPacket.parse(bytes, 324, out))
        assertEquals(0, out.raceOn)
    }

    @Test
    fun speedCheck_matchesWithinAFewPercentAndFlagsWrongOffsets() {
        assertTrue(ForzaPacket.speedMatchesVelocity(20.223f, 3f, 20f))   // hypot(3,20) = 20.22
        assertTrue(ForzaPacket.speedMatchesVelocity(0f, 0f, 0f))
        assertTrue(ForzaPacket.speedMatchesVelocity(30.5f, 0f, 30f))     // 1.7% off
        assertFalse(ForzaPacket.speedMatchesVelocity(40f, 3f, 20f))      // 2x off: wrong offsets
        assertFalse(ForzaPacket.speedMatchesVelocity(0f, 10f, 10f))
    }

    @Test
    fun receiver_deliversPacketsOverLoopbackUdpAndCountsRejects() {
        val rx = TelemetryReceiver()
        val port = 20551
        try {
            rx.configure(port, "127.0.0.1")
            waitFor { rx.state == ReceiverState.LISTENING || rx.state == ReceiverState.ERROR }
            assertEquals(rx.errorMessage, ReceiverState.LISTENING, rx.state)

            DatagramSocket().use { s ->
                val addr = InetAddress.getByName("127.0.0.1")
                val good = PacketBuilder.typical()
                val bad = ByteArray(30) // too short for any telemetry: rejected
                s.send(DatagramPacket(bad, bad.size, addr, port))
                for (i in 0 until 30) {
                    s.send(DatagramPacket(good, good.size, addr, port))
                    Thread.sleep(5)
                }
            }
            waitFor { rx.acceptedCount >= 30 }
            assertTrue("accepted=${rx.acceptedCount}", rx.acceptedCount >= 25)
            assertEquals(1L, rx.rejectedCount)
            assertEquals(20f, rx.latest.vz, 0f)
            assertEquals(-100, rx.latest.steer)
            assertTrue(rx.latest.seq >= 25L)
            assertTrue(rx.latest.rxNs != 0L)
            assertTrue(rx.isLive(System.nanoTime()))
        } finally {
            rx.stop()
        }
        assertEquals(ReceiverState.STOPPED, rx.state)
    }

    @Test
    fun receiver_restartsOnPortChangeAndRefusesReservedPorts() {
        val rx = TelemetryReceiver()
        try {
            rx.configure(20552, "127.0.0.1")
            waitFor { rx.state == ReceiverState.LISTENING }
            rx.configure(20553, "127.0.0.1")
            waitFor { rx.state == ReceiverState.LISTENING && rx.port == 20553 }
            assertEquals(20553, rx.port)
            // same port again is a no-op, still listening
            rx.configure(20553, "127.0.0.1")
            assertEquals(ReceiverState.LISTENING, rx.state)

            rx.configure(5250, "127.0.0.1")
            assertEquals(ReceiverState.ERROR, rx.state)
            assertTrue(rx.errorMessage.contains("5200"))
            rx.configure(80, "127.0.0.1")
            assertEquals(ReceiverState.ERROR, rx.state)
        } finally {
            rx.stop()
        }
    }

    @Test
    fun receiver_reportsBindFailureInsteadOfCrashing() {
        val blocker = DatagramSocket(20554)
        val rx = TelemetryReceiver()
        try {
            rx.configure(20554, "127.0.0.1")
            waitFor { rx.state != ReceiverState.STARTING }
            // SO_REUSEADDR on UDP may or may not allow sharing depending on the OS; either way no crash.
            assertTrue(rx.state == ReceiverState.ERROR || rx.state == ReceiverState.LISTENING)
        } finally {
            rx.stop()
            blocker.close()
        }
    }

    @Test
    fun receiver_acceptsAnySizeAndCountsExternalDatagrams() {
        val rx = TelemetryReceiver()
        val port = 20562
        try {
            rx.configure(port, "127.0.0.1")
            waitFor { rx.state == ReceiverState.LISTENING }
            DatagramSocket().use { s ->
                val addr = InetAddress.getByName("127.0.0.1")
                for (len in intArrayOf(1, 60, 232, 311, 324, 331, 700)) {
                    val b = PacketBuilder.typical(324).copyOf(len)
                    s.send(DatagramPacket(b, b.size, addr, port))
                    Thread.sleep(5)
                }
            }
            waitFor { rx.externalCount >= 7 }
            assertEquals(7L, rx.externalCount)
            assertEquals(7L, rx.receivedCount)
            assertEquals(1L, rx.rejectedCount) // only the 1-byte one
            assertEquals(6L, rx.acceptedCount)
            assertEquals(700, rx.lastExternalLength)
            assertEquals(port, rx.lastExternalPort)
            assertTrue(rx.lastExternalSender.startsWith("127.0.0.1:"))
            assertTrue(rx.lastHeadHex.isNotEmpty())
        } finally {
            rx.stop()
        }
    }

    @Test
    fun receiver_startsOnWildcardWithoutTypedIp() {
        val rx = TelemetryReceiver()
        try {
            rx.start(20565)
            waitFor { rx.state == ReceiverState.LISTENING || rx.state == ReceiverState.ERROR }
            assertEquals(rx.errorMessage, ReceiverState.LISTENING, rx.state)
            assertEquals("0.0.0.0:20565", rx.boundTo)
        } finally {
            rx.stop()
        }
    }

    @Test
    fun parse_f1CarTelemetryAndMotionPackets() {
        // F1 2024 Car Telemetry (packetFormat=2024, packetId=6)
        val pkt = ByteArray(1352)
        val bb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(0, 2024.toShort())
        pkt[6] = 6 // packetId = Car Telemetry
        bb.putFloat(15, 12.5f) // sessionTime
        pkt[27] = 0 // playerCarIndex
        val base = 29
        bb.putShort(base, 108.toShort()) // 108 km/h = 30 m/s
        bb.putFloat(base + 2, 0.8f) // throttle
        bb.putFloat(base + 6, -0.5f) // steer
        bb.putFloat(base + 10, 0.2f) // brake
        pkt[base + 14] = 50 // clutch 50%
        pkt[base + 15] = 4 // gear 4
        val out = ForzaTelemetry()
        assertEquals(ForzaPacket.OK, ForzaPacket.parse(pkt, pkt.size, out))
        assertEquals(1, out.raceOn)
        assertEquals(30f, out.speed, 0.05f)
        assertEquals(-64, out.steer)
        assertEquals(4, out.gear)
    }

    @Test
    fun parse_dirtRally264BytePacket() {
        val pkt = ByteArray(264)
        val bb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
        bb.putFloat(0, 42.5f) // TotalTime
        bb.putFloat(28, 25f)  // Speed m/s
        bb.putFloat(32, 25f)  // World Vel X
        bb.putFloat(44, 0f); bb.putFloat(48, 0f); bb.putFloat(52, 1f) // Right = +Z
        bb.putFloat(56, 1f); bb.putFloat(60, 0f); bb.putFloat(64, 0f) // Forward = +X
        bb.putFloat(116, 1.0f) // Throttle
        bb.putFloat(120, 0.5f) // Steer
        bb.putFloat(132, 3.0f) // Gear
        val out = ForzaTelemetry()
        assertEquals(ForzaPacket.OK, ForzaPacket.parse(pkt, pkt.size, out))
        assertEquals(1, out.raceOn)
        assertEquals(25f, out.speed, 0.01f)
        assertEquals(25f, out.vz, 0.01f)
        assertEquals(64, out.steer)
        assertEquals(3, out.gear)
    }

    @Test
    fun receiver_probePortsCanBeSwitchedOff() {
        val before = TelemetryReceiver.listenOnExtraPorts
        TelemetryReceiver.listenOnExtraPorts = false
        val rx = TelemetryReceiver()
        try {
            rx.configure(20564, "127.0.0.1")
            waitFor { rx.state == ReceiverState.LISTENING }
            Thread.sleep(150)
            assertEquals(0, rx.probePortsBound)
        } finally {
            TelemetryReceiver.listenOnExtraPorts = before
            rx.stop()
        }
    }

    @Test
    fun netInfo_returnsNullOrAnIpv4Address() {
        val ip = NetInfo.wifiIpv4()
        if (ip != null) {
            assertTrue(ip, Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(ip))
        }
    }

    private fun waitFor(timeoutMs: Long = 3000, cond: () -> Boolean) {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (cond()) return
            Thread.sleep(10)
        }
    }
}

class ReceiverSelfTestTest {
    @Test
    fun selfTest_reportsLoopbackAndCountsDatagrams() {
        val rx = TelemetryReceiver()
        try {
            rx.configure(20561, "127.0.0.1")
            val end = System.currentTimeMillis() + 3000
            while (rx.state != ReceiverState.LISTENING && System.currentTimeMillis() < end) Thread.sleep(10)
            assertEquals("127.0.0.1:20561", rx.boundTo)
            assertEquals(0L, rx.receivedCount)
            rx.selfTest(emptyList())
            assertTrue(rx.selfTestResult, rx.selfTestResult.contains("127.0.0.1: OK"))
            assertTrue(rx.receivedCount >= 1L)
            assertTrue(rx.lastSender.startsWith("127.0.0.1:"))
            // our own test packets must never look like Xbox data
            assertEquals(0L, rx.externalCount)
            assertEquals(0L, rx.acceptedCount)
            assertEquals(0L, rx.latest.seq)
            assertFalse(rx.isLive(System.nanoTime()))
        } finally {
            rx.stop()
        }
    }

    @Test
    fun selfTest_whenNotListening_saysSo() {
        val rx = TelemetryReceiver()
        rx.selfTest(emptyList())
        assertTrue(rx.selfTestResult.contains("STOPPED"))
    }
}
