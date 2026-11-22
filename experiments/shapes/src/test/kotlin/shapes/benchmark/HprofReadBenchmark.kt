package shapes.benchmark

import org.openjdk.jmh.annotations.Benchmark
import org.openjdk.jmh.annotations.BenchmarkMode
import org.openjdk.jmh.annotations.Fork
import org.openjdk.jmh.annotations.Level
import org.openjdk.jmh.annotations.Measurement
import org.openjdk.jmh.annotations.Mode
import org.openjdk.jmh.annotations.OutputTimeUnit
import org.openjdk.jmh.annotations.Param
import org.openjdk.jmh.annotations.Scope
import org.openjdk.jmh.annotations.Setup
import org.openjdk.jmh.annotations.State
import org.openjdk.jmh.annotations.TearDown
import org.openjdk.jmh.annotations.Threads
import org.openjdk.jmh.annotations.Warmup
import org.openjdk.jmh.infra.Blackhole
import shapes.hprof.HprofFile
import shapes.hprof.HprofReader
import java.lang.foreign.Arena
import java.lang.foreign.MemorySegment
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import java.util.concurrent.TimeUnit

@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Threads(4)
@Warmup(iterations = 1)
@Measurement(iterations = 3)
@Fork(value = 1, jvmArgsAppend = ["-Xmx1g", "-XX:ActiveProcessorCount=4"])
open class HprofReadBenchmark {
    @Benchmark
    fun buffered(input: HprofInput, state: BufferedState, blackhole: Blackhole) {
        readWindows(input, blackhole) { start, end ->
            state.load(start, end)
            decodeWindow(start, end, blackhole, state::u8, state::u4)
        }
    }

    @Benchmark
    fun channelBuffered(input: HprofInput, state: ChannelBufferedState, blackhole: Blackhole) {
        readWindows(input, blackhole) { start, end ->
            state.load(input.channel, start, end)
            decodeWindow(start, end, blackhole, state::u8, state::u4)
        }
    }

    @Benchmark
    fun directFile(input: HprofInput, blackhole: Blackhole) {
        readWindows(input, blackhole) { start, end ->
            decodeWindow(start, end, blackhole, input.file::u8, input.file::u4)
        }
    }

    @Benchmark
    fun directMappedWindow(input: HprofInput, blackhole: Blackhole) {
        readWindows(input, blackhole) { start, end ->
            val window = input.mapped.asSlice(start, end - start)
                .asByteBuffer()
                .order(ByteOrder.BIG_ENDIAN)
            decodeWindow(start, end, blackhole, { offset ->
                window.getLong((offset - start).toInt())
            }, { offset ->
                window.getInt((offset - start).toInt()).toLong() and 0xFFFFFFFFL
            })
        }
    }

    private inline fun readWindows(
        input: HprofInput,
        blackhole: Blackhole,
        crossinline readWindow: (start: Long, end: Long) -> Unit,
    ) {
        val window = input.windowBytes.toLong()
        val windowCount = input.file.size / window
        blackhole.consume(windowCount)
        for (windowIndex in 0 until windowCount) {
            val start = windowIndex * window
            readWindow(start, start + window)
        }
    }

    private inline fun decodeWindow(
        start: Long,
        end: Long,
        blackhole: Blackhole,
        readLong: (Long) -> Long,
        readInt: (Long) -> Long,
    ) {
        var offset = start
        while (offset < end) {
            blackhole.consume(readLong(offset))
            blackhole.consume(readInt(offset + Long.SIZE_BYTES))
            offset += 16
        }
    }
}

@State(Scope.Benchmark)
open class HprofInput {
    @Param("1048576")
    var windowBytes: Int = 0

    lateinit var file: HprofFile
        private set
    lateinit var mapped: MemorySegment
        private set
    lateinit var channel: FileChannel
        private set
    private lateinit var arena: Arena

    @Setup(Level.Trial)
    fun open() {
        val path = Path.of(
            System.getProperty("SHAPES_BENCHMARK_HPROF")
                ?: System.getenv("SHAPES_BENCHMARK_HPROF")
                ?: error("Set SHAPES_BENCHMARK_HPROF or -PbenchmarkHprof to a real HPROF"),
        )
        require(windowBytes >= 16 && windowBytes % 16 == 0) {
            "windowBytes must be a positive multiple of 16"
        }
        require(windowBytes <= 2 shl 20) { "windowBytes must fit the production reader buffer" }
        file = HprofFile.open(path)
        require(file.size >= windowBytes) { "HPROF is smaller than windowBytes" }
        arena = Arena.ofShared()
        channel = FileChannel.open(path, StandardOpenOption.READ)
        mapped = channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size(), arena)
    }

    @TearDown(Level.Trial)
    fun close() {
        file.close()
        channel.close()
        arena.close()
    }
}

@State(Scope.Thread)
open class BufferedState {
    private lateinit var reader: HprofReader

    @Setup(Level.Trial)
    fun open(input: HprofInput) {
        reader = input.file.reader()
    }

    fun load(start: Long, end: Long) = reader.load(start, end)

    fun u8(offset: Long): Long = reader.u8(offset)

    fun u4(offset: Long): Long = reader.u4(offset)
}

@State(Scope.Thread)
open class ChannelBufferedState {
    private val buffer = ByteBuffer.allocate(2 shl 20).order(ByteOrder.BIG_ENDIAN)
    private var windowStart = 0L

    fun load(channel: FileChannel, start: Long, end: Long) {
        val length = (end - start).toInt()
        buffer.clear().limit(length)
        var position = start
        while (buffer.hasRemaining()) {
            val count = channel.read(buffer, position)
            if (count < 0) throw java.io.EOFException("truncated HPROF at $position")
            position += count
        }
        windowStart = start
    }

    fun u8(offset: Long): Long = buffer.getLong(index(offset))

    fun u4(offset: Long): Long = buffer.getInt(index(offset)).toLong() and 0xFFFFFFFFL

    private fun index(offset: Long): Int = (offset - windowStart).toInt()
}
