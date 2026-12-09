package com.driftmode.assist

import com.driftmode.telemetry.ForzaTelemetry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class TelemetryLoggerTest {
    private fun tempDir(): File = File(System.getProperty("java.io.tmpdir"), "dm_log_" + System.nanoTime()).also { it.mkdirs() }

    @Test
    fun writesHeaderWithAllRequiredColumnsAndRows() {
        val dir = tempDir()
        val logger = TelemetryLogger()
        val path = logger.start(dir, "test")
        assertTrue(path != null && path.endsWith("driftmode_telemetry_test.csv"))
        val t = ForzaTelemetry().apply {
            speed = 21.5f; vx = 3f; vz = 20f; angVelY = -0.5f; steer = -64; accel = 255; brake = 0
            handBrake = 12; gear = 3; slipFL = 0.1f; slipFR = 0.2f; slipRL = 1.3f; slipRR = 1.4f; carOrdinal = 2417
        }
        for (i in 0 until 50) logger.log(1000L + i * 4, 0.3f, 0.25f, 0.2f, 0.8f, -0.35f, 0.5f, t)
        logger.log(2000L, 0f, 0f, 0f, 0f, 0f, 0f, null)
        logger.stop()
        assertEquals(51L, logger.writtenRows)

        val lines = File(path!!).readLines()
        assertEquals(52, lines.size)
        val header = lines[0].split(',')
        for (col in listOf("time_ms", "raw_stick", "shaped_stick", "assist_out", "a", "beta_rad", "beta_dot_rad_s",
            "speed_ms", "vx", "vz", "angvel_y", "steer", "accel", "brake", "handbrake", "gear",
            "slip_fl", "slip_fr", "slip_rl", "slip_rr", "car_ordinal",
            "assist_mode", "buttons_mask", "pad_lx", "pad_ly", "pad_rx", "pad_ry", "pad_lt", "pad_rt", "snap_event",
            "target_beta_rad", "engagement", "latched", "fresh", "pkt_age_ms", "adapt_gain", "adapt_damp",
            "osc_score", "lag_score", "xbox_steer_out", "sent_to_xbox")) {
            assertTrue("missing column $col", col in header)
        }
        val row = lines[1].split(',')
        assertEquals(header.size, row.size)
        assertEquals("1000", row[0])
        assertEquals("-64", row[header.indexOf("steer")])
        assertEquals("2417", row[header.indexOf("car_ordinal")])
        assertEquals("21.50000", row[header.indexOf("speed_ms")])
        assertEquals(header.size, lines.last().split(',').size)
    }

    @Test
    fun fullRingDropsRowsInsteadOfBlocking() {
        val logger = TelemetryLogger()
        logger.start(tempDir(), "drop")
        val start = System.nanoTime()
        for (i in 0 until TelemetryLogger.CAPACITY * 6) logger.log(i.toLong(), 0f, 0f, 0f, 0f, 0f, 0f, null)
        val ms = (System.nanoTime() - start) / 1_000_000
        logger.stop()
        assertTrue("log() took $ms ms for ${TelemetryLogger.CAPACITY * 6} rows", ms < 1500)
        assertTrue(logger.writtenRows > 0)
        assertEquals(TelemetryLogger.CAPACITY * 6L, logger.writtenRows + logger.droppedRows)
    }

    @Test
    fun rotatesWhenTheFileCapIsReached() {
        val dir = tempDir()
        val logger = TelemetryLogger(maxFileBytes = 2000L)
        logger.start(dir, "rot")
        val t = ForzaTelemetry()
        for (i in 0 until 200) {
            logger.log(i.toLong(), 0.1f, 0.1f, 0.1f, 0.1f, 0.1f, 0.1f, t)
            if (i % 20 == 19) Thread.sleep(40)
        }
        logger.stop()
        val files = dir.listFiles()!!.filter { it.name.endsWith(".csv") }
        assertTrue("expected several files, got ${files.size}", files.size >= 2)
        val total = files.sumOf { f -> f.readLines().size - 1 }
        assertEquals(logger.writtenRows.toInt(), total)
    }

    @Test
    fun logWhileStoppedIsANoOp() {
        val logger = TelemetryLogger()
        logger.log(1L, 0f, 0f, 0f, 0f, 0f, 0f, null)
        assertEquals(0L, logger.writtenRows)
        assertEquals(false, logger.active)
    }
}
