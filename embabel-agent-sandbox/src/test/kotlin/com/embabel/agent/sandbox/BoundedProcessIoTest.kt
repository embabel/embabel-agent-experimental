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

import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import java.time.Duration as JavaDuration
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

class BoundedProcessIoTest {

    @Nested
    inner class Capture {

        private fun capture(limit: Int, vararg chunks: ByteArray): CapturedOutput =
            BoundedCapture(limit).apply { chunks.forEach { append(it, 0, it.size) } }.snapshot()

        @Test
        fun `output within the limit is kept whole`() {
            val out = capture(16, "hello ".toByteArray(), "world".toByteArray())

            assertEquals("hello world", out.text())
            assertEquals(0, out.omittedBytes)
            assertFalse(out.truncated)
        }

        @Test
        fun `output at exactly the limit is kept whole`() {
            val out = capture(10, "0123456789".toByteArray())

            assertEquals("0123456789", out.text())
            assertFalse(out.truncated)
        }

        @Test
        fun `longer output keeps head and tail and counts the middle`() {
            val bytes = (0 until 100).joinToString("") { (it % 10).toString() }.toByteArray()

            val out = capture(10, bytes)

            assertEquals("01234\n[... 90 bytes of output omitted ...]\n56789", out.text())
            assertEquals(90, out.omittedBytes)
        }

        @Test
        fun `the tail is the last bytes however the stream was chunked`() {
            val text = (0 until 1000).joinToString(",")
            val chunked = text.toByteArray().toList().chunked(7).map { it.toByteArray() }.toTypedArray()

            val out = capture(64, *chunked)

            assertTrue(out.text().startsWith(text.take(32)))
            assertTrue(out.text().endsWith(text.takeLast(32)))
            assertEquals(text.length - 64L, out.omittedBytes)
        }

        @Test
        fun `a cut never splits a multi-byte character`() {
            // 2-, 3- and 4-byte characters around every possible cut point
            val text = "aé€😀".repeat(20)
            val bytes = text.toByteArray()
            for (limit in 1..40) {
                for (chunk in listOf(1, 3, bytes.size)) {
                    val chunks = bytes.toList().chunked(chunk).map { it.toByteArray() }.toTypedArray()
                    val out = capture(limit, *chunks)
                    if (!out.truncated) {
                        assertEquals(text, out.text())
                        continue
                    }
                    val (head, tail) = out.text().split(Regex("\n\\[\\.\\.\\. \\d+ bytes of output omitted \\.\\.\\.]\n"))
                    assertFalse('�' in out.text(), "replacement char at limit $limit chunk $chunk")
                    assertTrue(text.startsWith(head), "head at limit $limit")
                    assertTrue(text.endsWith(tail), "tail at limit $limit")
                    assertEquals(
                        bytes.size.toLong(),
                        head.toByteArray().size + tail.toByteArray().size + out.omittedBytes,
                        "kept + omitted at limit $limit chunk $chunk",
                    )
                }
            }
        }

        @Test
        fun `lines keeps the line structure and trims carriage returns`() {
            val out = capture(1024, "a\r\nb\n\nc\r\n".toByteArray())

            assertEquals("a\nb\n\nc", out.lines())
        }

        @Test
        fun `lines puts the marker on a line of its own`() {
            val out = capture(10, "one\ntwo\nthree\nfour\n".toByteArray())

            assertEquals("one\nt\n[... 9 bytes of output omitted ...]\nfour", out.lines())
        }
    }

    @Nested
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Uses sh")
    inner class Run {

        private fun sh(script: String): Process = ProcessBuilder("sh", "-c", script).start()

        @Test
        fun `small output is returned as written`() {
            val lines = mutableListOf<String>()

            val outcome = BoundedProcessIo.run(
                sh("printf 'a\\r\\nb\\n\\nc'; printf 'oops\\n' >&2; exit 3"),
                stdin = null,
                timeout = 10.seconds,
                maxOutputBytes = 1024,
                onStdoutLine = { lines += it },
            )

            assertEquals(3, outcome.exitCode)
            assertEquals("a\nb\n\nc", outcome.stdout.lines())
            assertEquals("oops\n", outcome.stderr.text())
            assertEquals(listOf("a", "b", "", "c"), lines)
        }

        @Test
        fun `endless output stays within the limit until the timeout`() {
            val outcome = assertTimeoutPreemptively<ProcessOutcome>(JavaDuration.ofSeconds(20)) {
                BoundedProcessIo.run(
                    sh("yes 0123456789; "),
                    stdin = null,
                    timeout = 1.seconds,
                    maxOutputBytes = 4096,
                )
            }

            assertNull(outcome.exitCode)
            assertTrue(outcome.timedOut)
            assertTrue(outcome.stdout.truncated)
            assertTrue(outcome.stdout.text().toByteArray().size < 4096 + 100)
        }

        @Test
        fun `large output keeps head and tail and reports the cut`() {
            val outcome = BoundedProcessIo.run(
                sh("echo HEAD; head -c 5000000 /dev/zero | tr '\\0' x; echo; echo TAIL"),
                stdin = null,
                timeout = 30.seconds,
                maxOutputBytes = 65536,
            )

            assertEquals(0, outcome.exitCode)
            val lines = outcome.stdout.lines()
            assertTrue(lines.startsWith("HEAD\nxxx"))
            assertTrue(lines.endsWith("xxx\nTAIL"))
            assertTrue(lines.contains("bytes of output omitted"))
            assertEquals("HEAD\n".length + 5_000_000L + "\nTAIL\n".length - 65536, outcome.stdout.omittedBytes)
        }

        @Test
        fun `stdin is written to a command that reads it`() {
            val input = "line\n".repeat(200_000) // 1 MB, larger than a pipe buffer

            val outcome = BoundedProcessIo.run(sh("wc -c"), input, 30.seconds, 1024)

            assertEquals(0, outcome.exitCode)
            assertEquals(input.length.toString(), outcome.stdout.text().trim())
        }

        @Test
        fun `large stdin to a command that never reads it returns at the timeout`() {
            val outcome = assertTimeoutPreemptively<ProcessOutcome>(JavaDuration.ofSeconds(20)) {
                BoundedProcessIo.run(sh("sleep 60"), "x".repeat(10_000_000), 1.seconds, 1024)
            }

            assertTrue(outcome.timedOut)
            assertTrue(outcome.duration < 10.seconds, "took ${outcome.duration}")
        }

        @Test
        fun `a command that exits while stdin is being written completes normally`() {
            val outcome = assertTimeoutPreemptively<ProcessOutcome>(JavaDuration.ofSeconds(20)) {
                BoundedProcessIo.run(sh("head -c 10; exit 0"), "y".repeat(10_000_000), 10.seconds, 1024)
            }

            assertEquals(0, outcome.exitCode)
            assertEquals("yyyyyyyyyy", outcome.stdout.text())
        }

        @Test
        fun `a descendant holding the output open cannot hang the caller`() {
            val outcome = assertTimeoutPreemptively<ProcessOutcome>(JavaDuration.ofSeconds(20)) {
                BoundedProcessIo.run(
                    sh("echo started; sleep 60 & exit 0"),
                    stdin = null,
                    timeout = 10.seconds,
                    maxOutputBytes = 1024,
                    drainGrace = 500.milliseconds,
                )
            }

            assertEquals(0, outcome.exitCode)
            assertEquals("started\n", outcome.stdout.text())
        }

        @Test
        fun `a failing line callback does not stop the output being drained`() {
            var calls = 0

            val outcome = BoundedProcessIo.run(
                sh("head -c 1000000 /dev/zero | tr '\\0' '\\n'; echo end"),
                stdin = null,
                timeout = 30.seconds,
                maxOutputBytes = 1024,
                onStdoutLine = { calls++; error("boom") },
            )

            assertNotNull(outcome.exitCode)
            assertEquals(1, calls)
            assertTrue(outcome.stdout.text().endsWith("end\n"))
        }

        @Test
        fun `an endless line without a newline reaches the callback cut to the limit`() {
            val lines = mutableListOf<String>()

            val outcome = BoundedProcessIo.run(
                sh("head -c 5000000 /dev/zero | tr '\\0' x"),
                stdin = null,
                timeout = 30.seconds,
                maxOutputBytes = 1024,
                onStdoutLine = { lines += it },
            )

            assertEquals(0, outcome.exitCode)
            assertEquals(listOf("x".repeat(1024)), lines)
            assertEquals(5_000_000L - 1024, outcome.stdout.omittedBytes)
        }

        @Test
        fun `an interrupted caller destroys the process`() {
            val process = sh("sleep 60")
            try {
                var thrown: Throwable? = null
                val caller = Thread {
                    try {
                        BoundedProcessIo.run(process, "x".repeat(10_000_000), 60.seconds, 1024)
                    } catch (e: Throwable) {
                        thrown = e
                    }
                }
                caller.start()
                Thread.sleep(300)
                caller.interrupt()
                caller.join(10_000)

                assertIs<InterruptedException>(thrown)
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "process still running after the caller was interrupted")
            } finally {
                process.destroyForcibly()
            }
        }

        @Test
        fun `a timed-out process that ignores SIGTERM is killed after the destroy grace`() {
            val process = sh("trap '' TERM; exec sleep 60")
            try {
                val outcome = assertTimeoutPreemptively<ProcessOutcome>(JavaDuration.ofSeconds(20)) {
                    BoundedProcessIo.run(process, null, 500.milliseconds, 1024, destroyGrace = 500.milliseconds)
                }

                assertTrue(outcome.timedOut)
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "process still running after the destroy grace")
            } finally {
                process.destroyForcibly()
            }
        }

        @Test
        fun `an interrupt during the destroy grace still kills a process that ignores SIGTERM`() {
            // The trap is inherited through exec, so the process itself ignores the polite destroy.
            val process = sh("trap '' TERM; exec sleep 60")
            try {
                var thrown: Throwable? = null
                val caller = Thread {
                    try {
                        BoundedProcessIo.run(process, null, 500.milliseconds, 1024, destroyGrace = 60.seconds)
                    } catch (e: Throwable) {
                        thrown = e
                    }
                }
                caller.start()
                Thread.sleep(2_000) // past the timeout: the caller now waits out the destroy grace
                caller.interrupt()
                caller.join(10_000)

                assertIs<InterruptedException>(thrown)
                assertTrue(process.waitFor(5, TimeUnit.SECONDS), "process still running after the caller was interrupted")
            } finally {
                process.destroyForcibly()
            }
        }

        @Test
        fun `the line callback is not called after run returns`() {
            val lines = java.util.Collections.synchronizedList(mutableListOf<String>())

            val outcome = BoundedProcessIo.run(
                // A descendant keeps stdout open and writes after the command has exited.
                sh("echo early; (sleep 2; echo late) & exit 0"),
                stdin = null,
                timeout = 10.seconds,
                maxOutputBytes = 1024,
                onStdoutLine = { lines += it },
                drainGrace = 200.milliseconds,
            )
            Thread.sleep(4_000) // well past the descendant's write

            assertEquals(0, outcome.exitCode)
            assertEquals(listOf("early"), lines.toList())
        }
    }
}
