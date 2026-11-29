package dev.emyth.app.data.ai.transformers

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * Latent 记忆库自动浮现 Transformer
 * 在每轮请求发出前，调用 latent_passive_recall hook 拉取相关历史记忆并注入（临时模式，不写入对话历史）。
 */
object LatentRecallTransformer : InputMessageTransformer {

    private const val TAG = "LatentRecallTransformer"
    private const val LATENT_URL = "http://127.0.0.1:8766/mcp"
    private const val HOOK_TOKEN = "latent-hook-2026"
    private const val WIRE_VERSION = "passive-recall-w4-v1"
    private const val TIMEOUT_MS = 2500

    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> = withContext(Dispatchers.IO) {
        try {
            val userInput = messages.lastOrNull { it.role == MessageRole.USER }
                ?.parts?.filterIsInstance<UIMessagePart.Text>()
                ?.joinToString("") { it.text }
                ?.trim()
                ?: return@withContext messages

            if (userInput.isEmpty()) return@withContext messages

            val sessionId = sha8("session:" + ctx.assistant.id.toString())
            val turnId = System.currentTimeMillis().toString()
            val deliveryId = sha8("delivery:$sessionId:$turnId")

            val args = JSONObject().apply {
                put("userInput", userInput)
                put("turn", JSONObject().apply {
                    put("sessionId", sessionId)
                    put("turnId", turnId)
                    put("deliveryId", deliveryId)
                })
                put("previousAnchors", JSONArray())
                put("capability", JSONObject().apply {
                    put("host", "emyth")
                    put("hostVersion", "1.1.4")
                    put("mode", "temporary")
                    put("tokenCounter", "utf8-bytes")
                })
            }

            val body = JSONObject().apply {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", "tools/call")
                put("params", JSONObject().apply {
                    put("name", "latent_passive_recall")
                    put("arguments", args)
                })
            }.toString().toByteArray(Charsets.UTF_8)

            val conn = (URL(LATENT_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json, text/event-stream")
                setRequestProperty("Authorization", "Bearer $HOOK_TOKEN")
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
            }
            conn.outputStream.use { it.write(body) }

            if (conn.responseCode !in 200..299) return@withContext messages

            var raw = conn.inputStream.bufferedReader().readText().trim()
            if (raw.startsWith("event:") || raw.startsWith("data:")) {
                raw = raw.lines().filter { it.startsWith("data:") }
                    .joinToString("") { it.removePrefix("data:").trim() }
            }

            val result = JSONObject(raw).optJSONObject("result") ?: return@withContext messages
            val sc = result.optJSONObject("structuredContent") ?: return@withContext messages

            if (sc.optString("status") != "ready") return@withContext messages
            if (sc.optString("wireVersion") != WIRE_VERSION) return@withContext messages
            if (sc.optString("deliveryId") != deliveryId) return@withContext messages

            val content = result.optJSONArray("content")
                ?.let { arr -> (0 until arr.length()).mapNotNull { arr.optJSONObject(it)?.optString("text") } }
                ?.joinToString("\n")
                ?.trim()
                ?: return@withContext messages

            if (content.isEmpty()) return@withContext messages

            Log.d(TAG, "injected ${content.length} bytes")

            val mutable = messages.toMutableList()
            val lastUserIdx = mutable.indexOfLast { it.role == MessageRole.USER }
            val insertIdx = if (lastUserIdx > 0) lastUserIdx else mutable.size
            mutable.add(insertIdx, UIMessage.system(content))
            mutable
        } catch (e: Exception) {
            Log.d(TAG, "passive recall skip: ${e.message}")
            messages
        }
    }

    private fun sha8(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.take(8).joinToString("") { String.format("%02x", it) }
    }
}
