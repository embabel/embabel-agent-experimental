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
package com.embabel.agent.sandbox.docker

import com.embabel.agent.sandbox.ExecutionRequest
import com.embabel.agent.sandbox.ExecutionResult
import com.embabel.agent.sandbox.SandboxConfig
import org.junit.jupiter.api.Assertions.assertTimeoutPreemptively
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.time.Duration
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

/**
 * [DockerSandboxSession.execute] against a fake Docker CLI: `docker exec` runs the command on the host,
 * so no daemon is needed.
 */
@DisabledOnOs(OS.WINDOWS)
class DockerSandboxSessionExecuteTest {

    @TempDir
    lateinit var dir: Path

    private fun session(maxOutputBytes: Int = SandboxConfig.DEFAULT_MAX_OUTPUT_BYTES): DockerSandboxSession {
        val script = dir.resolve("docker")
        Files.writeString(
            script,
            """
            #!/bin/sh
            case "${'$'}1" in
              run) echo 4f2a9c1e7b3d0123 ;;
              exec)
                shift
                while [ ${'$'}# -gt 0 ]; do
                  case "${'$'}1" in
                    -i) shift ;;
                    -w|-e) shift 2 ;;
                    *) break ;;
                  esac
                done
                shift
                exec "${'$'}@" ;;
            esac
            """.trimIndent() + "\n",
        )
        script.toFile().setExecutable(true)
        return DockerSandboxSession(
            label = "t",
            config = SandboxConfig(enabled = true, maxOutputBytes = maxOutputBytes),
            ttl = 1.hours,
            docker = script.toString(),
        )
    }

    private fun sh(script: String, stdin: String? = null, timeout: kotlin.time.Duration = 30.seconds, onLine: ((String) -> Unit)? = null) =
        ExecutionRequest(command = listOf("sh", "-c", script), stdin = stdin, timeout = timeout, stdoutCallback = onLine)

    @Test
    fun `small output is unchanged`() {
        val lines = mutableListOf<String>()

        val result = session().execute(sh("printf 'a\\r\\nb\\n\\nc\\n'; printf 'warn\\n' >&2", onLine = { lines += it }))

        assertIs<ExecutionResult.Completed>(result)
        assertEquals(0, result.exitCode)
        assertEquals("a\nb\n\nc", result.stdout)
        assertEquals("warn\n", result.stderr)
        assertEquals(listOf("a", "b", "", "c"), lines)
        assertEquals(0, result.stdoutTruncatedBytes)
        assertEquals(0, result.stderrTruncatedBytes)
        assertTrue(!result.truncated)
    }

    @Test
    fun `large output keeps its head and tail within the limit and reports the cut`() {
        val result = session(maxOutputBytes = 65536).execute(
            sh("echo HEAD; head -c 20000000 /dev/zero | tr '\\0' x; echo; echo TAIL; head -c 300000 /dev/zero >&2"),
        )

        assertIs<ExecutionResult.Completed>(result)
        assertTrue(result.stdout.startsWith("HEAD\nxxx"))
        assertTrue(result.stdout.endsWith("xxx\nTAIL"))
        assertContains(result.stdout, "bytes of output omitted")
        assertTrue(result.stdout.length < 65536 + 100)
        assertEquals("HEAD\n".length + 20_000_000L + "\nTAIL\n".length - 65536, result.stdoutTruncatedBytes)
        assertEquals(300_000L - 65536, result.stderrTruncatedBytes)
        assertTrue(result.truncated)
    }

    @Test
    fun `endless stderr returns at the timeout with a bounded partial stderr`() {
        val result = assertTimeoutPreemptively<ExecutionResult>(Duration.ofSeconds(20)) {
            session(maxOutputBytes = 4096).execute(sh("yes error >&2", timeout = 1.seconds))
        }

        assertIs<ExecutionResult.TimedOut>(result)
        assertTrue(result.partialStderr!!.length < 4096 + 100)
        assertTrue(result.stderrTruncatedBytes > 0)
    }

    @Test
    fun `large stdin to a command that never reads it returns at the timeout`() {
        val result = assertTimeoutPreemptively<ExecutionResult>(Duration.ofSeconds(20)) {
            session().execute(sh("sleep 60", stdin = "x".repeat(10_000_000), timeout = 1.seconds))
        }

        assertIs<ExecutionResult.TimedOut>(result)
    }

    @Test
    fun `a command that exits while its stdin is being written completes`() {
        val result = assertTimeoutPreemptively<ExecutionResult>(Duration.ofSeconds(20)) {
            session().execute(sh("head -c 5", stdin = "y".repeat(10_000_000)))
        }

        assertIs<ExecutionResult.Completed>(result)
        assertEquals(0, result.exitCode)
        assertEquals("yyyyy", result.stdout)
    }

    @Test
    fun `stdin is passed to a command that reads it`() {
        val result = session().execute(sh("tr a-z A-Z", stdin = "hello\nworld\n"))

        assertIs<ExecutionResult.Completed>(result)
        assertEquals("HELLO\nWORLD", result.stdout)
    }
}
