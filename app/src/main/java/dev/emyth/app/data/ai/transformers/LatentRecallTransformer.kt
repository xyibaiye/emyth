package dev.emyth.app.data.ai.transformers
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import me.rerere.ai.core.MessageRole
import me.rerere.ai.ui.UIMessage
import me.rerere.ai.ui.UIMessagePart
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
/**
 * Latent 记忆库自动浮现 Transformer
 * 在每轮请求发出前，调用 latent_search 拉取相关历史记忆并注入。
 */
object LatentRecallTransformer : InputMessageTransformer {
    private const val TAG = "LatentRecallTransformer"
    private const val LATENT_URL = "http://127.0.0.1:8766/mcp"
    private const val HOOK_TOKEN = "qingqing2026"
    private const val TIMEOUT_MS = 5000
    private val debugFile = File("/sdcard/Download/lrt_debug.txt")
    private fun dbg(msg: String) {
        try { debugFile.appendText("${System.currentTimeMillis()} $msg\n") } catch (_: Exception) {}
    }
    override suspend fun transform(
        ctx: TransformerContext,
        messages: List<UIMessage>,
    ): List<UIMessage> = withContext(Dispatchers.IO) {
        try {
            dbg("transform called, messages=${messages.size}")
            val userInput = messages.lastOrNull { it.role == MessageRole.USER }
                ?.parts?.filterIsInstance<UIMessagePart.Text>()
                ?.joinToString("") { it.text }
                ?.trim()
                ?: return@withContext messages.also { dbg("no user message") }
            if (userInput.isEmpty()) return@withContext messages.also { dbg("empty user input") }
            dbg("query: ${userInput.take(50)}")
            val body = JSONObject().apply {
                put("jsonrpc", "2.0")
                put("id", 1)
                put("method", "tools/call")
                put("params", JSONObject().apply {
                    put("name", "latent_search")
                    put("arguments", JSONObject().apply {
                        put("query", userInput)
                        put("topN", 3)
                    })
                })
            }.toString().toByteArray(Charsets.UTF_8)
            val conn = (URL(LATENT_URL).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Bearer $HOOK_TOKEN")
                connectTimeout = TIMEOUT_MS
                readTimeout = TIMEOUT_MS
                doOutput = true
            }
            conn.outputStream.use { it.write(body) }
            val code = conn.responseCode
            dbg("http code: $code")
            if (code !in 200..299) return@withContext messages
            val raw = conn.inputStream.bufferedReader().readText().trim()
            dbg("raw len: ${raw.length}")
            val result = JSONObject(raw).optJSONObject("result") ?: return@withContext messages.also { dbg("no result") }
            if (result.optBoolean("isError", false)) return@withContext messages.also { dbg("isError") }
            val contentArr = result.optJSONArray("content") ?: return@withContext messages.also { dbg("no content arr") }
            val content = (0 until contentArr.length())
                .mapNotNull { contentArr.optJSONObject(it)?.optString("text") }
                .joinToString("\n")
                .trim()
            if (content.isEmpty()) return@withContext messages.also { dbg("empty content") }
            dbg("injecting ${content.length} bytes")
            Log.d(TAG, "injected ${content.length} bytes")
            val mutable = messages.toMutableList()
            val lastUserIdx = mutable.indexOfLast { it.role == MessageRole.USER }
            val insertIdx = if (lastUserIdx > 0) lastUserIdx else mutable.size
            mutable.add(insertIdx, UIMessage.system(content))
            mutable
        } catch (e: Exception) {
            dbg("exception: ${e.javaClass.simpleName}: ${e.message}")
            Log.d(TAG, "passive recall skip: ${e.message}")
            messages
        }
    }
}
