package shapes.hprof

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import kotlin.test.Test
import kotlin.test.assertEquals

class HprofFileTest {
    @Test
    fun `primitive values and strings can cross mapped regions`() {
        val path = Files.createTempFile("shapes-regions", ".hprof")
        val boundary = 1L shl 29
        val payload = ByteArray(14) { (it + 1).toByte() }
        try {
            FileChannel.open(path, StandardOpenOption.WRITE).use { channel ->
                channel.write(ByteBuffer.wrap("JAVA PROFILE 1.0.2\u0000".toByteArray(Charsets.US_ASCII)))
                val header = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                    .putInt(8).putLong(0L).flip()
                channel.write(header)
                channel.position(boundary - 4)
                channel.write(ByteBuffer.wrap(payload))
            }
            HprofFile.open(path).use { file ->
                assertEquals(4, file.u1(boundary - 1))
                assertEquals(0x0405, file.u2(boundary - 1))
                assertEquals(0x03040506L, file.u4(boundary - 2))
                assertEquals(0x0102030405060708L, file.u8(boundary - 4))
                assertEquals(String(payload, Charsets.UTF_8), file.utf8(boundary - 4, payload.size))

                val reader = file.reader(payload.size)
                reader.load(boundary - 4, boundary - 4 + payload.size)
                assertEquals(4, reader.u1(boundary - 1))
                assertEquals(0x0405, reader.u2(boundary - 1))
                assertEquals(0x03040506L, reader.u4(boundary - 2))
                assertEquals(0x0102030405060708L, reader.u8(boundary - 4))
                assertEquals(0x0102030405060708L, reader.id(boundary - 4))
            }
        } finally {
            Files.deleteIfExists(path)
        }
    }

    @Test
    fun `bounded reader reuses segment windows and falls back for oversized ranges`() {
        val path = Files.createTempFile("shapes-windows", ".hprof")
        val payload = ByteArray(32) { (it * 17 + 3).toByte() }
        try {
            FileChannel.open(path, StandardOpenOption.WRITE).use { channel ->
                channel.write(ByteBuffer.wrap("JAVA PROFILE 1.0.2\u0000".toByteArray(Charsets.US_ASCII)))
                val header = ByteBuffer.allocate(12).order(ByteOrder.BIG_ENDIAN)
                    .putInt(4).putLong(0L).flip()
                channel.write(header)
                channel.write(ByteBuffer.wrap(payload))
            }
            HprofFile.open(path).use { file ->
                val start = file.firstRecordOffset
                val reader = file.reader(8)

                reader.load(start, start + 8)
                assertEquals(payload[0].toInt() and 0xFF, reader.u1(start))
                assertEquals(
                    ByteBuffer.wrap(payload, 0, 8).order(ByteOrder.BIG_ENDIAN).getLong(),
                    reader.u8(start),
                )

                reader.load(start + 8, start + 16)
                assertEquals(payload[8].toInt() and 0xFF, reader.u1(start + 8))
                assertEquals(
                    ByteBuffer.wrap(payload, 8, 8).order(ByteOrder.BIG_ENDIAN).getLong(),
                    reader.u8(start + 8),
                )
                assertEquals(
                    ByteBuffer.wrap(payload, 12, 4).order(ByteOrder.BIG_ENDIAN).getInt()
                        .toLong() and 0xFFFFFFFFL,
                    reader.id(start + 12),
                )

                reader.load(start, start + payload.size)
                assertEquals(payload[31].toInt() and 0xFF, reader.u1(start + 31))
                assertEquals(
                    ByteBuffer.wrap(payload, 7, 8).order(ByteOrder.BIG_ENDIAN).getLong(),
                    reader.u8(start + 7),
                )
                assertEquals(
                    ByteBuffer.wrap(payload, 20, 4).order(ByteOrder.BIG_ENDIAN).getInt()
                        .toLong() and 0xFFFFFFFFL,
                    reader.id(start + 20),
                )

                reader.load(start + 24, start + 32)
                assertEquals(
                    ByteBuffer.wrap(payload, 24, 8).order(ByteOrder.BIG_ENDIAN).getLong(),
                    reader.u8(start + 24),
                )
            }
        } finally {
            Files.deleteIfExists(path)
        }
    }
}
