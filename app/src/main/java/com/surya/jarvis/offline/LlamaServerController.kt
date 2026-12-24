package com.surya.jarvis.offline

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Rooted controller for /data/local/tmp/llama-b13689/llama-server on Redmi 7A.
 * Checks if already running before spawning to avoid socket bind conflicts.
 */
object LlamaServerController {
    private const val TAG = "LlamaServerController"
    private const val SERVER_DIR = "/data/local/tmp/llama-b13689"
    private const val MODEL_PATH = "/data/local/tmp/llama.cpp/jarvis-router-0.5b-Q4_0.gguf"
    private const val LOG_PATH = "/data/local/tmp/llama-server.log"

    suspend fun isRunning(): Boolean = withContext(Dispatchers.IO) {
        val out = runSu("pidof llama-server")
        out.isNotBlank()
    }

    suspend fun start(noRepack: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (isRunning()) {
            Log.i(TAG, "llama-server already running; skipping spawn")
            return@withContext true
        }
        val repackFlag = if (noRepack) " --no-repack" else ""
        val cmd = "cd $SERVER_DIR && LD_LIBRARY_PATH=. nohup ./llama-server " +
            "-m $MODEL_PATH -ngl 0 -t 6 -np 1 -c 256 -ctk q8_0 -ctv q8_0 " +
            "--host 127.0.0.1 --port 8080$repackFlag </dev/null >$LOG_PATH 2>&1 &"
        runSu(cmd)
        true
    }

    suspend fun stop(): Boolean = withContext(Dispatchers.IO) {
        runSu("pkill -f llama-server || killall llama-server || true")
        true
    }

    private fun runSu(command: String): String {
        return try {
            val proc = ProcessBuilder("su", "-c", command)
                .redirectErrorStream(true)
                .start()
            val output = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            output
        } catch (e: Exception) {
            Log.w(TAG, "su command failed: ${e.message}")
            ""
        }
    }
}
