package shapes.cache

import shapes.HprofAnalyzeConfig
import shapes.HprofCacheStage
import io.github.oshai.kotlinlogging.KLogger
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest

/** Content-addressed, checksummed files shared by all persistent pipeline stages. */
internal class CacheStore(private val directory: Path) {
    fun <T> read(
        stage: HprofCacheStage,
        key: String,
        buffered: Boolean = false,
        decode: (CachePayloadReader) -> T,
    ): T? {
        val path = entryPath(stage, key)
        if (!Files.isRegularFile(path)) return null
        try {
            val reader = openVerified(path, stage, key, buffered)
            try {
                return decode(reader)
            } finally {
                reader.close()
            }
        } catch (failure: Exception) {
            runCatching { Files.deleteIfExists(path) }
            throw CacheEntryInvalid(stage, path, failure)
        }
    }

    fun write(
        stage: HprofCacheStage,
        key: String,
        encode: (CachePayloadWriter) -> Unit,
    ) {
        val stageDirectory = directory.resolve(stage.directoryName)
        Files.createDirectories(stageDirectory)
        val destination = entryPath(stage, key)
        val temporary = Files.createTempFile(stageDirectory, ".pending-", ".bin")
        try {
            FileChannel.open(
                temporary,
                StandardOpenOption.READ,
                StandardOpenOption.WRITE,
            ).use { channel ->
                val header = DataOutputStream(Channels.newOutputStream(channel))
                header.writeInt(MAGIC)
                header.writeString(stage.cacheName)
                header.writeString(key)
                val lengthOffset = channel.position()
                header.writeLong(0L)
                header.flush()

                val payload = CachePayloadWriter(channel)
                encode(payload)
                payload.finish()
                val payloadLength = channel.position() - lengthOffset - Long.SIZE_BYTES
                val digest = payload.digest.digest()
                channel.writeFully(ByteBuffer.wrap(digest))
                val length = ByteBuffer.allocate(Long.SIZE_BYTES).putLong(0, payloadLength)
                channel.writeFully(length, lengthOffset)
            }
            try {
                Files.move(
                    temporary,
                    destination,
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                Files.move(temporary, destination, StandardCopyOption.REPLACE_EXISTING)
            }
        } finally {
            Files.deleteIfExists(temporary)
        }
    }

    private fun entryPath(stage: HprofCacheStage, key: String): Path =
        directory.resolve(stage.directoryName).resolve("$key.bin")

    private fun openVerified(
        path: Path,
        stage: HprofCacheStage,
        key: String,
        buffered: Boolean,
    ): CachePayloadReader {
        val channel = FileChannel.open(path, StandardOpenOption.READ)
        try {
            val header = DataInputStream(Channels.newInputStream(channel))
            require(header.readInt() == MAGIC) { "bad cache magic" }
            require(header.readString() == stage.cacheName) { "wrong cache stage" }
            require(header.readString() == key) { "wrong cache key" }
            val payloadLength = header.readLong()
            val payloadOffset = channel.position()
            require(payloadLength >= 0) { "negative payload length" }
            val expectedSize = Math.addExact(payloadOffset + payloadLength, DIGEST_BYTES.toLong())
            require(Files.size(path) == expectedSize) { "truncated cache entry" }

            val expectedDigest = ByteArray(DIGEST_BYTES)
            channel.readFully(ByteBuffer.wrap(expectedDigest), payloadOffset + payloadLength)
            val actualDigest = digestPayload(channel, payloadOffset, payloadLength)
            require(expectedDigest.contentEquals(actualDigest)) { "payload checksum mismatch" }
            channel.position(payloadOffset)
            return CachePayloadReader(channel, payloadLength, buffered)
        } catch (failure: Throwable) {
            channel.close()
            throw failure
        }
    }

    private fun digestPayload(channel: FileChannel, offset: Long, length: Long): ByteArray {
        channel.position(offset)
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteBuffer.allocate(DEFAULT_BUFFER_SIZE)
        var remaining = length
        while (remaining > 0) {
            buffer.clear()
            buffer.limit(minOf(buffer.capacity().toLong(), remaining).toInt())
            val read = channel.read(buffer)
            if (read < 0) throw IOException("truncated cache payload")
            if (read == 0) continue
            buffer.flip()
            digest.update(buffer)
            remaining -= read
        }
        return digest.digest()
    }

    private companion object {
        const val MAGIC = 0x53484331 // SHC1
        const val DIGEST_BYTES = 32
        const val DEFAULT_BUFFER_SIZE = 8 * 1024 * 1024
    }
}

internal class CacheEntryInvalid(
    stage: HprofCacheStage,
    path: Path,
    cause: Exception,
) : Exception("invalid ${stage.cacheName} cache entry $path: ${cause.message}", cause)

internal class CachePayloadWriter(val channel: FileChannel) {
    val digest = MessageDigest.getInstance("SHA-256")
    val output = DataOutputStream(
        BufferedOutputStream(
            object : java.io.OutputStream() {
                override fun write(value: Int) {
                    digest.update(value.toByte())
                    channel.writeFully(ByteBuffer.wrap(byteArrayOf(value.toByte())))
                }

                override fun write(values: ByteArray, offset: Int, length: Int) {
                    digest.update(values, offset, length)
                    channel.writeFully(ByteBuffer.wrap(values, offset, length))
                }
            },
            DEFAULT_BUFFER_SIZE,
        ),
    )

    fun finish() = output.flush()

    fun writeSegment(segment: MemorySegment, bytes: Long) {
        require(bytes >= 0 && bytes <= segment.byteSize())
        output.flush()
        var offset = 0L
        while (offset < bytes) {
            val chunkSize = minOf(DEFAULT_BUFFER_SIZE.toLong(), bytes - offset)
            val buffer = segment.asSlice(offset, chunkSize).asByteBuffer()
            digest.update(buffer.duplicate())
            channel.writeFully(buffer)
            offset += chunkSize
        }
    }

    fun writeInts(values: IntArray) {
        writePrimitives(values.size, Int.SIZE_BYTES) { buffer, offset, count ->
            buffer.asIntBuffer().put(values, offset, count)
        }
    }

    fun writeLongs(values: LongArray) {
        writePrimitives(values.size, Long.SIZE_BYTES) { buffer, offset, count ->
            buffer.asLongBuffer().put(values, offset, count)
        }
    }

    private inline fun writePrimitives(
        size: Int,
        bytesPerValue: Int,
        fill: (ByteBuffer, Int, Int) -> Unit,
    ) {
        output.flush()
        val valuesPerBuffer = DEFAULT_BUFFER_SIZE / bytesPerValue
        val bytes = ByteArray(DEFAULT_BUFFER_SIZE)
        var offset = 0
        while (offset < size) {
            val count = minOf(valuesPerBuffer, size - offset)
            val byteCount = count * bytesPerValue
            val buffer = ByteBuffer.wrap(bytes, 0, byteCount).order(ByteOrder.nativeOrder())
            fill(buffer, offset, count)
            channel.writeFully(ByteBuffer.wrap(bytes, 0, byteCount))
            digest.update(bytes, 0, byteCount)
            offset += count
        }
    }

    private companion object {
        const val DEFAULT_BUFFER_SIZE = 8 * 1024 * 1024
    }
}

internal class CachePayloadReader(
    val channel: FileChannel,
    private val payloadLength: Long,
    buffered: Boolean,
) : AutoCloseable {
    private val rawStream = Channels.newInputStream(channel)
    val input = DataInputStream(if (buffered) BufferedInputStream(rawStream) else rawStream)
    private val payloadEnd = channel.position() + payloadLength

    fun map(arena: Arena, bytes: Long): MemorySegment {
        requireDirectAccess()
        requireRemaining(bytes)
        if (bytes == 0L) return MemorySegment.ofArray(ByteArray(0))
        val offset = channel.position()
        val segment = channel.map(FileChannel.MapMode.READ_ONLY, offset, bytes, arena)
        channel.position(offset + bytes)
        return segment
    }

    fun readSegment(arena: Arena, bytes: Long): MemorySegment {
        requireDirectAccess()
        requireRemaining(bytes)
        if (bytes == 0L) return MemorySegment.ofArray(ByteArray(0))
        return arena.allocate(bytes).also { segment -> readInto(segment, bytes) }
    }

    fun readInto(segment: MemorySegment, bytes: Long) {
        requireDirectAccess()
        require(bytes >= 0 && bytes <= segment.byteSize())
        requireRemaining(bytes)
        var offset = 0L
        while (offset < bytes) {
            val chunkSize = minOf(DEFAULT_BUFFER_SIZE.toLong(), bytes - offset)
            channel.readFully(segment.asSlice(offset, chunkSize).asByteBuffer())
            offset += chunkSize
        }
    }

    fun readInts(size: Int): IntArray {
        requireDirectAccess()
        val values = IntArray(size)
        readPrimitives(size, Int.SIZE_BYTES) { buffer, offset, count ->
            buffer.asIntBuffer().get(values, offset, count)
        }
        return values
    }

    fun readLongs(size: Int): LongArray {
        requireDirectAccess()
        val values = LongArray(size)
        readPrimitives(size, Long.SIZE_BYTES) { buffer, offset, count ->
            buffer.asLongBuffer().get(values, offset, count)
        }
        return values
    }

    fun readBytes(size: Int): ByteArray {
        requireDirectAccess()
        val values = ByteArray(size)
        input.readFully(values)
        return values
    }

    private inline fun readPrimitives(
        size: Int,
        bytesPerValue: Int,
        consume: (ByteBuffer, Int, Int) -> Unit,
    ) {
        requireRemaining(size.toLong() * bytesPerValue)
        val valuesPerBuffer = DEFAULT_BUFFER_SIZE / bytesPerValue
        val bytes = ByteArray(DEFAULT_BUFFER_SIZE)
        var offset = 0
        while (offset < size) {
            val count = minOf(valuesPerBuffer, size - offset)
            val byteCount = count * bytesPerValue
            input.readFully(bytes, 0, byteCount)
            consume(ByteBuffer.wrap(bytes, 0, byteCount).order(ByteOrder.nativeOrder()), offset, count)
            offset += count
        }
    }

    private fun requireRemaining(bytes: Long) {
        require(bytes >= 0 && channel.position() + bytes <= payloadEnd) {
            "cache payload section exceeds its declared length"
        }
    }

    private fun requireDirectAccess() = check(!input.markSupported()) {
        "bulk reads are unavailable on a buffered cache payload"
    }

    override fun close() = channel.close()

    private companion object {
        const val DEFAULT_BUFFER_SIZE = 8 * 1024 * 1024
    }
}

internal fun DataOutputStream.writeString(value: String) {
    val bytes = value.toByteArray(Charsets.UTF_8)
    writeInt(bytes.size)
    write(bytes)
}

internal fun DataInputStream.readString(): String {
    val size = readInt()
    require(size in 0..MAX_STRING_BYTES) { "invalid cached string length $size" }
    val bytes = ByteArray(size)
    readFully(bytes)
    return String(bytes, Charsets.UTF_8)
}

private const val MAX_STRING_BYTES = 64 * 1024 * 1024

internal fun FileChannel.writeFully(buffer: ByteBuffer, position: Long? = null) {
    var writtenAt = position
    while (buffer.hasRemaining()) {
        val written = if (writtenAt == null) write(buffer) else write(buffer, writtenAt)
        if (writtenAt != null) writtenAt += written
    }
}

private fun FileChannel.readFully(buffer: ByteBuffer, position: Long) {
    var readAt = position
    while (buffer.hasRemaining()) {
        val read = read(buffer, readAt)
        if (read < 0) throw IOException("truncated cache entry")
        readAt += read
    }
}

private fun FileChannel.readFully(buffer: ByteBuffer) {
    while (buffer.hasRemaining()) {
        if (read(buffer) < 0) throw IOException("truncated cache entry")
    }
}

/** Runs cache reads and writes without making an optional cache a hard failure. */
internal class PipelineCache(
    private val config: HprofAnalyzeConfig,
    private val log: KLogger,
) {
    private val store = config.cache.directory?.let(::CacheStore)

    val enabled: Boolean
        get() = store != null

    fun <T> read(
        stage: HprofCacheStage,
        key: String,
        buffered: Boolean = false,
        decode: (CachePayloadReader) -> T,
    ): T? {
        if (store == null) return null
        if (stage in config.cache.refresh) {
            log.info { "cache: ${stage.cacheName} refresh requested" }
            return null
        }
        val startedAt = System.nanoTime()
        return try {
            store.read(stage, key, buffered, decode).also { value ->
                val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000
                if (value == null) log.info { "cache: ${stage.cacheName} miss" }
                else log.info { "cache: ${stage.cacheName} hit (${key.take(12)}) in $elapsedMillis ms" }
            }
        } catch (failure: CacheEntryInvalid) {
            log.warn { "cache: ${failure.message}; recomputing" }
            null
        }
    }

    fun write(stage: HprofCacheStage, key: String, encode: (CachePayloadWriter) -> Unit) {
        if (store == null) return
        val startedAt = System.nanoTime()
        try {
            store.write(stage, key, encode)
            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000
            log.info { "cache: ${stage.cacheName} saved (${key.take(12)}) in $elapsedMillis ms" }
        } catch (failure: Exception) {
            log.warn { "cache: could not write ${stage.cacheName} entry: ${failure.message}" }
        }
    }
}
