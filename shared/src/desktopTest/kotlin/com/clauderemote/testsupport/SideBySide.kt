package com.clauderemote.testsupport

import java.io.File
import java.util.concurrent.Callable
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.Future

/**
 * Cases of one class that mostly wait for a real limit of a generated script (`timeout 3`, `flock -w 5`) run next to each
 * other: the first [await] starts them all, each `@Test` then waits for its own case and fails with its own error. Only
 * for cases that share nothing (own HOME, own fake server, own files). The class calls [finish] from `@AfterClass`, so
 * a run of a single test leaves nothing of the others behind.
 */
internal class SideBySide(private vararg val cases: Pair<String, () -> Unit>) {
    private val runs: Map<String, Future<*>> by lazy {
        val pool = Executors.newFixedThreadPool(cases.size) { r -> Thread(r, "side-by-side").apply { isDaemon = true } }
        cases.associate { (name, body) -> name to pool.submit(body) }.also { pool.shutdown() }
    }
    @Volatile private var started = false

    fun await(name: String) {
        started = true
        get(runs.getValue(name))
    }

    /** Waits for the cases nobody awaited (their failures belong to their own tests, which did not run). */
    fun finish() {
        if (started) runs.values.forEach { try { it.get() } catch (_: ExecutionException) { } }
    }

    companion object {
        /** Runs [body] for every item, several at a time; the first failure in the order of [items] is thrown once all have ended. */
        fun <T> forEach(items: List<T>, body: (T) -> Unit) {
            val pool = Executors.newFixedThreadPool(minOf(items.size, Runtime.getRuntime().availableProcessors()).coerceIn(1, 8))
            try {
                pool.invokeAll(items.map { Callable { body(it) } }).forEach { get(it) }
            } finally {
                pool.shutdownNow()
            }
        }

        private fun get(f: Future<*>) {
            try { f.get() } catch (e: ExecutionException) { throw e.cause ?: e }
        }

        /**
         * Writes [file] with mode 755 from a child shell. Never through a descriptor of this JVM while other cases start
         * processes: a child forked in that moment holds the descriptor until its exec, and running the file then fails with
         * "Text file busy".
         */
        fun writeExecutable(file: File, text: String): File {
            file.parentFile.mkdirs()
            val p = ProcessBuilder("sh", "-c", "cat > \"\$1\" && chmod 755 \"\$1\"", "sh", file.path).redirectErrorStream(true).start()
            p.outputStream.use { it.write(text.toByteArray(Charsets.UTF_8)) }
            val said = p.inputStream.bufferedReader().readText()
            check(p.waitFor() == 0) { "cannot write ${file.path}: $said" }
            return file
        }
    }
}
