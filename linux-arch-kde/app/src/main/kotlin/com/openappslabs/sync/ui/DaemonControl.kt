/*
 * Copyright (c) 2026 Open Apps Labs
 *
 * This file is part of Atena Sync
 */

package com.openappslabs.sync.ui

import java.io.File
import java.net.HttpURLConnection
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Restarts the local daemon without asking the user to open a terminal.
 *
 * The daemon runs outside the GUI process, so this is an OS-level operation:
 * when a user service supervises it (the KDE autostart entry becomes one), the
 * restart goes through systemd; otherwise the process is stopped and the
 * installed launcher is started again. In both cases the GUI waits for the
 * loopback API to answer before reporting success.
 */
object DaemonControl {

    private const val LOOPBACK_HEALTH = "http://127.0.0.1:18765/health"
    private const val DAEMON_MAIN = "com.openappslabs.sync.MainKt"
    private const val HEALTH_TIMEOUT_MS = 20_000L

    fun restart(): Result<String> = runCatching {
        val before = daemonPids()
        val unit = userServiceUnit()
        if (unit != null) {
            // The unit can be failed while a leftover process still holds the
            // ports (an install that started the launcher directly). Reload,
            // stop both, then start the supervised daemon from scratch.
            run(listOf("systemctl", "--user", "daemon-reload"), timeoutSeconds = 10)
            run(listOf("systemctl", "--user", "stop", unit), timeoutSeconds = 20)
            stopLeftovers()
            val started = run(listOf("systemctl", "--user", "start", unit), timeoutSeconds = 30)
            if (started == 0 && awaitRestarted(before)) {
                return@runCatching "Daemon reiniciado pelo systemd"
            }
            // Do not leave a half-restarted daemon behind: fall back cleanly.
            run(listOf("systemctl", "--user", "stop", unit), timeoutSeconds = 20)
            stopLeftovers()
        }
        // No supervisor, no working systemd session or a unit that failed to
        // come back: start the installed launcher ourselves.
        manualRestart()
        if (!awaitRestarted(before)) {
            error("o daemon não respondeu em ${HEALTH_TIMEOUT_MS / 1000}s após o reinício")
        }
        "Daemon reiniciado"
    }

    private fun manualRestart() {
        stopLeftovers()
        val launcher = launcherPath()
            ?: error("launcher do daemon não encontrado em ~/.local/bin ou ~/.local/opt")
        val log = logFile().apply { parentFile?.mkdirs() }
        ProcessBuilder(launcher.absolutePath)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.appendTo(log))
            .start()
    }

    /** Stops any JVM running the daemon main class, supervised or not. */
    private fun stopLeftovers() {
        run(listOf("pkill", "-f", DAEMON_MAIN), timeoutSeconds = 5)
        if (!waitUntilStopped(5_000)) {
            run(listOf("pkill", "-9", "-f", DAEMON_MAIN), timeoutSeconds = 5)
            waitUntilStopped(3_000)
        }
    }

    /** Healthy and running on a process that is not the pre-restart one. */
    private fun awaitRestarted(before: Set<String>): Boolean {
        if (!awaitHealth(HEALTH_TIMEOUT_MS)) return false
        val after = daemonPids()
        return after.isNotEmpty() && after != before
    }

    /** PIDs currently running the daemon main class. */
    private fun daemonPids(): Set<String> = runCatching {
        val process = ProcessBuilder("pgrep", "-f", DAEMON_MAIN)
            .redirectErrorStream(true)
            .start()
        val text = process.inputStream.bufferedReader().use { it.readText() }
        process.waitFor(2, TimeUnit.SECONDS)
        text.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }.getOrDefault(emptySet())

    /** User unit that supervises the daemon, if any (package or KDE autostart). */
    private fun userServiceUnit(): String? {
        val output = capture(
            listOf(
                "systemctl", "--user", "list-units", "--type=service", "--all",
                "--plain", "--no-legend", "--no-pager"
            ),
            timeoutSeconds = 5
        ) ?: return null
        return output.lineSequence()
            .map { it.trim().substringBefore(' ').trim() }
            .filter { it.endsWith(".service") }
            .firstOrNull { unit ->
                // KDE's xdg-autostart generator escapes the hyphen: atena\x2dsync
                val name = unit.replace("\\x2d", "-")
                name.contains("atena-sync") && !name.contains("atena-sync-ui")
            }
    }

    private fun launcherPath(): File? {
        val home = System.getProperty("user.home") ?: return null
        val candidates = listOf(
            File(home, ".local/bin/atena-sync"),
            File(home, ".local/opt/atena-sync/bin/atena-sync"),
            File("/usr/local/bin/atena-sync"),
            File("/usr/bin/atena-sync")
        )
        return candidates.firstOrNull { it.isFile && it.canExecute() }
    }

    private fun logFile(): File {
        val data = System.getenv("XDG_DATA_HOME")?.takeIf { it.isNotBlank() }
            ?: "${System.getProperty("user.home")}/.local/share"
        return File(data, "atena-sync/daemon.log")
    }

    private fun awaitHealth(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (healthy()) return true
            Thread.sleep(300)
        }
        return healthy()
    }

    private fun healthy(): Boolean = runCatching {
        val connection = (URI(LOOPBACK_HEALTH).toURL().openConnection() as HttpURLConnection).apply {
            connectTimeout = 800
            readTimeout = 800
            requestMethod = "GET"
        }
        try {
            connection.responseCode in 200..299
        } finally {
            connection.disconnect()
        }
    }.getOrDefault(false)

    private fun waitUntilStopped(timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!running()) return true
            Thread.sleep(200)
        }
        return !running()
    }

    private fun running(): Boolean = runCatching {
        val process = ProcessBuilder("pgrep", "-f", DAEMON_MAIN)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()
        process.waitFor(2, TimeUnit.SECONDS) && process.exitValue() == 0
    }.getOrDefault(false)

    private fun run(command: List<String>, timeoutSeconds: Long): Int = runCatching {
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start()
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            -1
        } else {
            process.exitValue()
        }
    }.getOrDefault(-1)

    private fun capture(command: List<String>, timeoutSeconds: Long): String? = runCatching {
        val process = ProcessBuilder(command)
            .redirectErrorStream(true)
            .start()
        val text = process.inputStream.bufferedReader().use { it.readText() }
        if (!process.waitFor(timeoutSeconds, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            return@runCatching null
        }
        text
    }.getOrNull()
}
