package app.axzora.chat.p2p

import android.util.Log
import app.axzora.chat.util.AppConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Reassembles multi-chunk P2P media transfers.
 * Mirrors BLE FragmentManager logic with a 30-second timeout and strict memory bounds.
 */
class P2PChunkAssembler {

    companion object {
        private const val TAG = "P2PChunkAssembler"
        private const val TIMEOUT_MS = 30_000L
        private const val CLEANUP_INTERVAL_MS = 10_000L
        private const val MAX_CHUNKS = 4096
        private const val MAX_PENDING_TRANSFERS = 32
        private const val MAX_TOTAL_BYTES = AppConstants.Media.MAX_FILE_SIZE_BYTES
    }

    private data class ChunkState(
        val chunks: MutableMap<Int, ByteArray> = mutableMapOf(),
        val contentType: String,
        val fileName: String,
        val totalChunks: Int,
        var totalBytes: Long = 0L,
        val timestamp: Long = System.currentTimeMillis()
    )

    // Completed result tuple: (raw bytes, contentType, fileName)
    data class AssembledMedia(val bytes: ByteArray, val contentType: String, val fileName: String)

    private val pending = ConcurrentHashMap<String, ChunkState>()
    private val totalPendingBytes = AtomicLong(0L)
    private val job = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.IO + job)

    init {
        scope.launch {
            while (isActive) {
                delay(CLEANUP_INTERVAL_MS)
                cleanup()
            }
        }
    }

    /**
     * Add a received chunk.
     * @return AssembledMedia when all chunks have arrived; null otherwise.
     */
    fun addChunk(
        chunkId: String,
        chunkIndex: Int,
        totalChunks: Int,
        contentType: String,
        fileName: String,
        chunkData: ByteArray
    ): AssembledMedia? {
        if (chunkId.isBlank()) {
            Log.w(TAG, "Rejecting chunk with blank chunkId")
            return null
        }
        if (totalChunks !in 1..MAX_CHUNKS) {
            Log.w(TAG, "Rejecting chunk for $chunkId: invalid totalChunks=$totalChunks (allowed 1..$MAX_CHUNKS)")
            return null
        }
        if (chunkIndex !in 0 until totalChunks) {
            Log.w(TAG, "Rejecting chunk for $chunkId: chunkIndex=$chunkIndex out of bounds for totalChunks=$totalChunks")
            return null
        }
        if (chunkData.isEmpty() || chunkData.size.toLong() > MAX_TOTAL_BYTES) {
            Log.w(TAG, "Rejecting chunk for $chunkId: invalid chunkData size=${chunkData.size}")
            return null
        }

        // Enforce cap on concurrent pending transfers before inserting a new chunkId
        var state = pending[chunkId]
        if (state == null) {
            if (pending.size >= MAX_PENDING_TRANSFERS) {
                cleanup()
                if (pending.size >= MAX_PENDING_TRANSFERS) {
                    Log.w(TAG, "Rejecting new chunk transfer $chunkId: max pending transfers ($MAX_PENDING_TRANSFERS) reached")
                    return null
                }
            }
            val newState = ChunkState(contentType = contentType, fileName = fileName, totalChunks = totalChunks)
            state = pending.putIfAbsent(chunkId, newState) ?: newState
        }

        synchronized(state.chunks) {
            // Re-verify transfer is still active in `pending` after acquiring lock so a concurrent
            // cleanup()/removePendingTransfer() cannot cause us to mutate orphaned state or leak totalPendingBytes.
            if (pending[chunkId] !== state) {
                Log.w(TAG, "Ignoring chunk for $chunkId: transfer expired or removed concurrently")
                return null
            }

            if (state.totalChunks != totalChunks) {
                Log.w(TAG, "Rejecting chunk for $chunkId: mismatched totalChunks=$totalChunks (expected ${state.totalChunks})")
                return null
            }

            val previousSize = state.chunks[chunkIndex]?.size?.toLong() ?: 0L
            val deltaBytes = chunkData.size.toLong() - previousSize
            val projectedTransferBytes = state.totalBytes + deltaBytes
            val projectedGlobalBytes = totalPendingBytes.addAndGet(deltaBytes)

            if (projectedTransferBytes > MAX_TOTAL_BYTES || projectedGlobalBytes > MAX_TOTAL_BYTES) {
                totalPendingBytes.addAndGet(-deltaBytes)
                Log.w(TAG, "Rejecting transfer $chunkId: size limit exceeded (transfer=$projectedTransferBytes, global=$projectedGlobalBytes, max=$MAX_TOTAL_BYTES)")
                removePendingTransfer(chunkId, state)
                return null
            }

            state.chunks[chunkIndex] = chunkData
            state.totalBytes = projectedTransferBytes
            Log.d(TAG, "Chunk $chunkIndex/$totalChunks received for $chunkId")

            if (state.chunks.size == totalChunks) {
                // O(N) reassembly using ByteArrayOutputStream
                val output = ByteArrayOutputStream(state.totalBytes.toInt().coerceAtLeast(0))
                for (i in 0 until totalChunks) {
                    val part = state.chunks[i]
                    if (part == null) {
                        Log.w(TAG, "Missing chunk $i for $chunkId")
                        return null
                    }
                    output.write(part)
                }
                val assembled = output.toByteArray()
                removePendingTransfer(chunkId, state)
                Log.d(TAG, "Reassembled ${assembled.size} bytes for $chunkId")
                return AssembledMedia(assembled, state.contentType, state.fileName)
            }
        }
        return null
    }

    private fun removePendingTransfer(chunkId: String, state: ChunkState) {
        if (pending.remove(chunkId, state)) {
            val bytes = state.totalBytes
            state.chunks.clear()
            state.totalBytes = 0L
            if (bytes > 0L) {
                totalPendingBytes.addAndGet(-bytes)
            }
        }
    }

    private fun cleanup() {
        val cutoff = System.currentTimeMillis() - TIMEOUT_MS
        val expired = pending.entries.filter { it.value.timestamp < cutoff }
        expired.forEach { (key, state) ->
            synchronized(state.chunks) {
                if (pending[key] === state) {
                    removePendingTransfer(key, state)
                    Log.d(TAG, "Expired incomplete chunk transfer: $key")
                }
            }
        }
    }

    fun shutdown() {
        job.cancel()
        pending.entries.forEach { (key, state) ->
            synchronized(state.chunks) {
                if (pending[key] === state) {
                    removePendingTransfer(key, state)
                }
            }
        }
    }
}
