/*
 * Copyright 2024-2026 Embabel Pty Ltd.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.embabel.agent.sandbox

import org.slf4j.LoggerFactory
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.StringReader
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Runs the I/O of a started [Process] within a deadline and with bounded memory.
 *
 * - stdout and stderr are drained on their own threads into a [BoundedCapture] each, which keeps a head
 *   and a tail of at most `maxOutputBytes` in total and counts what it drops from the middle.
 * - stdin, when given, is written on its own thread, started after the drains, so a command that never
 *   reads its stdin cannot block the caller past the deadline. A write that fails because the command
 *   exited or closed its stdin is not an error by itself.
 * - On timeout the process is destroyed, forcibly if it outlives a short grace.
 * - After the process ends, the drains are joined with a bound: a descendant that inherited the pipes
 *   and outlives the process cannot hang the caller; what was read by then is returned.
 * - If the calling thread is interrupted while waiting, the process is destroyed forcibly and the
 *   [InterruptedException] is rethrown.
 */
internal object BoundedProcessIo {

    private val logger = LoggerFactory.getLogger(BoundedProcessIo::class.java)

    /** How long a polite destroy may take before the process is destroyed forcibly. */
    val DESTROY_GRACE: Duration = 1.seconds

    /** How long, after the process ends, the output drains and the stdin writer may take to finish. */
    val DRAIN_GRACE: Duration = 5.seconds

    private const val CHUNK = 8192

    /**
     * @param process a started process; this function owns its streams from now on
     * @param stdin text to write to the process's stdin as UTF-8, or null to close stdin at once
     * @param timeout how long the process may run, counted from this call
     * @param maxOutputBytes the most bytes kept from each of stdout and stderr
     * @param onStdoutLine called for each stdout line as it arrives (line terminators as
     *   [BufferedReader.readLine] sees them); a line longer than [maxOutputBytes] is cut to that length.
     *   It is called on a drain thread, and not after this function returns or throws, except that a
     *   call already in progress then may still finish.
     */
    fun run(
        process: Process,
        stdin: String?,
        timeout: Duration,
        maxOutputBytes: Int,
        onStdoutLine: ((String) -> Unit)? = null,
        drainGrace: Duration = DRAIN_GRACE,
        destroyGrace: Duration = DESTROY_GRACE,
    ): ProcessOutcome {
        val started = TimeSource.Monotonic.markNow()
        val stdout = BoundedCapture(maxOutputBytes)
        val stderr = BoundedCapture(maxOutputBytes)
        val lines = onStdoutLine?.let { LineEmitter(maxOutputBytes.coerceAtLeast(1), it) }

        val stdoutThread = drain("stdout", process.inputStream, stdout, lines)
        val stderrThread = drain("stderr", process.errorStream, stderr, null)

        val stopWriting = AtomicBoolean(false)
        val writer = if (stdin == null) {
            closeQuietly(process.outputStream)
            null
        } else {
            daemon("stdin") { writeStdin(process, stdin, stopWriting) }
        }

        val completed = try {
            process.waitFor(timeout.inWholeMilliseconds, TimeUnit.MILLISECONDS).also { completed ->
                if (!completed) {
                    process.destroy()
                    if (!process.waitFor(destroyGrace.inWholeMilliseconds, TimeUnit.MILLISECONDS)) {
                        process.destroyForcibly()
                        process.waitFor(destroyGrace.inWholeMilliseconds, TimeUnit.MILLISECONDS)
                    }
                }
            }
        } catch (e: InterruptedException) {
            // The caller gave up, while waiting or during the destroy grace: don't leave the command
            // running, or the writer feeding it.
            process.destroyForcibly()
            stopWriting.set(true)
            writer?.interrupt()
            lines?.close()
            throw e
        }
        val duration = started.elapsedNow()
        stopWriting.set(true)
        writer?.interrupt()

        val joinDeadline = TimeSource.Monotonic.markNow() + drainGrace
        try {
            for (thread in listOfNotNull(stdoutThread, stderrThread, writer)) {
                val left = -joinDeadline.elapsedNow()
                if (left.isPositive()) thread.join(left.inWholeMilliseconds.coerceAtLeast(1))
            }
        } finally {
            // A drain still running has output from a descendant: the caller's callback is done with.
            lines?.close()
        }
        if (stdoutThread.isAlive || stderrThread.isAlive) {
            logger.debug("Output still open {} after the process ended; returning what was read", drainGrace)
        }

        return ProcessOutcome(
            exitCode = if (completed) process.exitValue() else null,
            stdout = stdout.snapshot(),
            stderr = stderr.snapshot(),
            duration = duration,
        )
    }

    private fun writeStdin(process: Process, stdin: String, stop: AtomicBoolean) {
        val bytes = stdin.toByteArray(Charsets.UTF_8)
        try {
            process.outputStream.use { out ->
                var offset = 0
                while (offset < bytes.size && !stop.get()) {
                    val n = minOf(CHUNK, bytes.size - offset)
                    out.write(bytes, offset, n)
                    offset += n
                }
            }
        } catch (e: IOException) {
            // The command exited or closed its stdin before reading all of it: its exit code and output
            // say how it went.
            logger.debug("stdin not fully written: {}", e.message)
        }
    }

    private fun drain(name: String, stream: InputStream, capture: BoundedCapture, lines: LineEmitter?): Thread =
        daemon(name) {
            val buffer = ByteArray(CHUNK)
            try {
                stream.use {
                    while (true) {
                        val n = it.read(buffer)
                        if (n < 0) break
                        capture.append(buffer, 0, n)
                        lines?.feed(buffer, 0, n)
                    }
                }
            } catch (e: IOException) {
                logger.debug("{} closed: {}", name, e.message)
            }
            lines?.finish()
        }

    private fun daemon(name: String, body: () -> Unit): Thread =
        Thread(body, "sandbox-$name").apply { isDaemon = true; start() }

    private fun closeQuietly(stream: java.io.Closeable) {
        try {
            stream.close()
        } catch (_: IOException) {
        }
    }
}

/**
 * What [BoundedProcessIo.run] saw.
 *
 * @param exitCode the exit code, or null if the process timed out and was destroyed
 */
internal class ProcessOutcome(
    val exitCode: Int?,
    val stdout: CapturedOutput,
    val stderr: CapturedOutput,
    val duration: Duration,
) {
    val timedOut: Boolean get() = exitCode == null
}

/**
 * Keeps the first and last bytes of a stream, at most [limitBytes] in all, and counts the bytes dropped
 * from the middle. Thread-safe: one thread appends while another may take a [snapshot].
 */
internal class BoundedCapture(private val limitBytes: Int) {

    init {
        require(limitBytes >= 0) { "limitBytes must not be negative: $limitBytes" }
    }

    private val headLimit = (limitBytes + 1) / 2
    private val tailLimit = limitBytes - headLimit
    private val head = ByteArrayOutputStream(minOf(headLimit, 8192))

    /** Ring buffer for the tail, allocated once the head is full. */
    private var tail: ByteArray? = null
    private var tailStart = 0
    private var tailSize = 0
    private var omitted = 0L

    @Synchronized
    fun append(bytes: ByteArray, offset: Int, length: Int) {
        var off = offset
        var len = length
        val toHead = minOf(len, headLimit - head.size())
        if (toHead > 0) {
            head.write(bytes, off, toHead)
            off += toHead
            len -= toHead
        }
        if (len == 0) return
        if (tailLimit == 0) {
            omitted += len
            return
        }
        val ring = tail ?: ByteArray(tailLimit).also { tail = it }
        if (len >= tailLimit) {
            omitted += tailSize + (len - tailLimit)
            System.arraycopy(bytes, off + len - tailLimit, ring, 0, tailLimit)
            tailStart = 0
            tailSize = tailLimit
            return
        }
        val overflow = tailSize + len - tailLimit
        if (overflow > 0) {
            tailStart = (tailStart + overflow) % tailLimit
            tailSize -= overflow
            omitted += overflow
        }
        var pos = (tailStart + tailSize) % tailLimit
        var remaining = len
        while (remaining > 0) {
            val n = minOf(remaining, tailLimit - pos)
            System.arraycopy(bytes, off, ring, pos, n)
            off += n
            remaining -= n
            pos = (pos + n) % tailLimit
        }
        tailSize += len
    }

    @Synchronized
    fun snapshot(): CapturedOutput {
        val tailBytes = ByteArray(tailSize)
        tail?.let { ring ->
            val first = minOf(tailSize, tailLimit - tailStart)
            System.arraycopy(ring, tailStart, tailBytes, 0, first)
            System.arraycopy(ring, 0, tailBytes, first, tailSize - first)
        }
        return CapturedOutput.of(head.toByteArray(), tailBytes, omitted)
    }
}

/**
 * Output kept by a [BoundedCapture]. When bytes were dropped, the head ends and the tail starts on
 * whole UTF-8 characters: a character split by the cut is dropped too, and counted in [omittedBytes].
 *
 * @param omittedBytes bytes of the stream not kept; 0 when the whole stream was kept
 */
internal class CapturedOutput private constructor(
    private val head: ByteArray,
    private val tail: ByteArray,
    val omittedBytes: Long,
) {

    val truncated: Boolean get() = omittedBytes > 0

    /** The output as text, with a marker line where bytes were dropped. */
    fun text(): String =
        if (!truncated) String(head + tail, Charsets.UTF_8)
        else String(head, Charsets.UTF_8) + marker() + String(tail, Charsets.UTF_8)

    /**
     * The output as its lines (split as [BufferedReader.readLine] splits, carriage returns trimmed)
     * joined with `\n`, with a marker line where bytes were dropped.
     */
    fun lines(): String =
        if (!truncated) joinLines(text())
        else joinLines(String(head, Charsets.UTF_8)) + marker() + joinLines(String(tail, Charsets.UTF_8))

    private fun marker() = "\n[... $omittedBytes bytes of output omitted ...]\n"

    companion object {

        fun of(head: ByteArray, tail: ByteArray, omitted: Long): CapturedOutput {
            if (omitted == 0L) return CapturedOutput(head, tail, 0)
            val headEnd = completeUtf8Prefix(head)
            val tailStart = utf8Start(tail)
            return CapturedOutput(
                head.copyOf(headEnd),
                tail.copyOfRange(tailStart, tail.size),
                omitted + (head.size - headEnd) + tailStart,
            )
        }

        private fun joinLines(text: String): String =
            BufferedReader(StringReader(text)).lineSequence().joinToString("\n") { it.trimEnd('\r') }

        private fun isContinuation(b: Byte) = (b.toInt() and 0xC0) == 0x80

        /** Length of [bytes] without a trailing UTF-8 sequence that is cut short. */
        fun completeUtf8Prefix(bytes: ByteArray): Int {
            val size = bytes.size
            var i = size - 1
            while (i >= 0 && i >= size - 4 && isContinuation(bytes[i])) i--
            if (i < 0 || i < size - 4) return size
            val lead = bytes[i].toInt() and 0xFF
            val sequenceLength = when {
                lead and 0x80 == 0 -> 1
                lead and 0xE0 == 0xC0 -> 2
                lead and 0xF0 == 0xE0 -> 3
                lead and 0xF8 == 0xF0 -> 4
                else -> 1
            }
            return if (i + sequenceLength > size) i else size
        }

        /** Index of the first byte of [bytes] that does not continue a sequence begun before it. */
        fun utf8Start(bytes: ByteArray): Int {
            var i = 0
            while (i < minOf(3, bytes.size) && isContinuation(bytes[i])) i++
            return i
        }
    }
}

/**
 * Splits a byte stream into lines as [BufferedReader.readLine] does (`\n`, `\r` or `\r\n` ends a line)
 * and hands each to [sink], cut to [maxLineBytes]. If [sink] throws, or once [close] is called, [sink]
 * is not called again, and the stream is still drained.
 */
private class LineEmitter(private val maxLineBytes: Int, private val sink: (String) -> Unit) {

    private val logger = LoggerFactory.getLogger(LineEmitter::class.java)
    private val line = ByteArrayOutputStream()
    private var cut = false
    private var lastWasCr = false
    private var failed = false

    @Volatile
    private var closed = false

    /** Stops calls to [sink]; called from another thread than the one feeding this. */
    fun close() {
        closed = true
    }

    fun feed(bytes: ByteArray, offset: Int, length: Int) {
        for (i in offset until offset + length) {
            when (val b = bytes[i]) {
                CR -> {
                    emit()
                    lastWasCr = true
                }

                LF -> {
                    if (!lastWasCr) emit()
                    lastWasCr = false
                }

                else -> {
                    lastWasCr = false
                    if (line.size() < maxLineBytes) line.write(b.toInt()) else cut = true
                }
            }
        }
    }

    fun finish() {
        if (line.size() > 0) emit()
    }

    private fun emit() {
        var bytes = line.toByteArray()
        if (cut) bytes = bytes.copyOf(CapturedOutput.completeUtf8Prefix(bytes))
        line.reset()
        cut = false
        if (failed || closed) return
        try {
            sink(String(bytes, Charsets.UTF_8))
        } catch (e: Exception) {
            failed = true
            logger.warn("stdout line callback failed; no further lines will be passed to it: {}", e.message)
        }
    }

    private companion object {
        const val CR = '\r'.code.toByte()
        const val LF = '\n'.code.toByte()
    }
}
