package com.simpletavern.testing.fakes

import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.net.SocketTimeoutException
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * A fake OpenAI-compatible chat endpoint on 127.0.0.1, so the real backend path (preset, HTTP, SSE parsing, saving)
 * can be exercised with no key, no cost and no computer. Ported from tools/mock-llm/server.py.
 *
 * The model name picks the behaviour (see [Mode]): a thinking reply, a fast one, a slow one, a stream cut off
 * halfway, a stream that never sends a first token, or an HTTP error. Each reply starts with its request number,
 * so a regeneration is told apart from the version before it.
 *
 * [charsPerSecond] paces the stream; tests pass something large to run quickly. [port] 0 picks a free port.
 */
class FakeLlmServer(
    private val port: Int = DEFAULT_PORT,
    @Volatile var charsPerSecond: Double = 200.0,
    // Check a public custom header on the wire. Never collect authorization or cookies.
    private val onTitleHeader: ((String?) -> Unit)? = null,
) {
    enum class Mode(val model: String, val label: String) {
        THINK("fake-think", "思考后回复"),
        FAST("fake-fast", "直接回复（快）"),
        SLOW("fake-slow", "慢（每秒 15 字）"),
        CUT("fake-cut", "回复到一半断开"),
        HANG("fake-hang", "迟迟不出字"),
        ERROR_500("fake-500", "报错 500"),
        ERROR_401("fake-401", "报错 401（key 无效）"),
        ERROR_429("fake-429", "报错 429（限流）"),
        TOOL("fake-tool", "先调一个工具再回复");

        companion object {
            fun of(model: String?): Mode = entries.firstOrNull { it.model == model } ?: THINK
        }
    }

    /** One request as received, for tests to look at. */
    class Request(val path: String, val model: String, val stream: Boolean, val messages: JSONArray, val body: JSONObject)

    val requests: MutableList<Request> = CopyOnWriteArrayList()
    private val scriptedStreams = ConcurrentLinkedQueue<List<String>>()

    /** Supply exact SSE data frames for the next generation, including native providers and fragmented calls. */
    fun enqueueStream(vararg frames: String) {
        scriptedStreams.add(frames.toList())
    }

    private val served = AtomicInteger()
    @Volatile private var socket: ServerSocket? = null

    /** The port actually bound, after [start]. */
    val boundPort: Int get() = socket?.localPort ?: -1
    val baseUrl: String get() = "http://127.0.0.1:$boundPort"
    val running: Boolean get() = socket?.isClosed == false

    @Synchronized
    fun start(): FakeLlmServer {
        if (running) return this
        val s = ServerSocket(port, 16, InetAddress.getByName("127.0.0.1")).apply { reuseAddress = true }
        socket = s
        thread(name = "fake-llm-accept", isDaemon = true) {
            while (!s.isClosed) {
                val client = try { s.accept() } catch (_: IOException) { break }
                thread(name = "fake-llm-conn", isDaemon = true) { client.use { serve(it) } }
            }
        }
        return this
    }

    @Synchronized
    fun stop() {
        socket?.close()
        socket = null
    }

    private fun serve(client: Socket) {
        val input = BufferedInputStream(client.getInputStream())
        val out = client.getOutputStream()
        val head = readHead(input) ?: return
        val (method, path) = head.first.split(' ').let { it.getOrElse(0) { "" } to it.getOrElse(1) { "/" } }
        onTitleHeader?.invoke(head.second["x-title"])
        val length = head.second["content-length"]?.toIntOrNull() ?: 0
        val body = String(readFully(input, length), Charsets.UTF_8)
        try {
            when {
                method == "GET" && path.trimEnd('/').endsWith("/models") -> json(out, 200, models())
                method == "POST" -> chat(client, input, out, path, if (body.isBlank()) JSONObject() else JSONObject(body))
                else -> json(out, 404, error("not found: $method $path", "not_found"))
            }
        } catch (_: SocketException) {
            // The client went away (stopped generation): nothing to do.
        } catch (_: IOException) {
        }
    }

    private fun chat(client: Socket, input: InputStream, out: OutputStream, path: String, req: JSONObject) {
        val model = req.optString("model", Mode.THINK.model)
        val stream = req.optBoolean("stream", false) || path.substringBefore('?').endsWith(":streamGenerateContent")
        requests += Request(path, model, stream, req.optJSONArray("messages") ?: JSONArray(), req)
        val mode = Mode.of(model)
        when (mode) {
            Mode.ERROR_500 -> return json(out, 500, error("fake upstream failure", "server_error"))
            Mode.ERROR_401 -> return json(out, 401, error("Incorrect API key provided", "invalid_api_key"))
            Mode.ERROR_429 -> return json(out, 429, error("Rate limit reached, try again later", "rate_limit_exceeded"))
            else -> Unit
        }
        // Only requests that get a reply are numbered; one left hanging never answers.
        val n = if (mode == Mode.HANG) 0 else served.incrementAndGet()
        val reply = "（第 $n 次回复）" + REPLY
        if (!stream) {
            val message = JSONObject().put("role", "assistant").put("content", reply.take(40))
            return json(out, 200, JSONObject().put("id", "fake-$n").put("object", "chat.completion").put("model", model)
                .put("choices", JSONArray().put(JSONObject().put("index", 0).put("message", message).put("finish_reason", "stop")))
                .put("usage", usage()))
        }
        out.write(("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n").toByteArray())
        out.flush()
        scriptedStreams.poll()?.let { frames ->
            for (frame in frames) out.write(("data: $frame\n\n").toByteArray(Charsets.UTF_8))
            out.flush()
            return
        }
        if (mode == Mode.HANG) {
            // Headers but no token: the client waits until it is stopped (it then closes, read sees the end) or ten minutes pass.
            client.soTimeout = 250
            val until = System.currentTimeMillis() + 600_000
            while (System.currentTimeMillis() < until) {
                try { if (input.read() < 0) break } catch (_: SocketTimeoutException) {}
            }
            return
        }
        val speed = if (mode == Mode.SLOW) 15.0 else if (mode == Mode.FAST) charsPerSecond * 5 else charsPerSecond
        val step = 4
        val pause = (step / speed * 1000).toLong()
        fun send(delta: JSONObject, finish: String? = null) {
            val choice = JSONObject().put("index", 0).put("delta", delta).put("finish_reason", finish ?: JSONObject.NULL)
            val chunk = JSONObject().put("id", "fake-$n").put("object", "chat.completion.chunk").put("model", model)
                .put("choices", JSONArray().put(choice))
            out.write(("data: $chunk\n\n").toByteArray(Charsets.UTF_8))
            out.flush()
        }
        send(JSONObject().put("role", "assistant"))
        val think = mode != Mode.FAST && req.optString("reasoning_effort") != "none"
        if (think) for (i in REASONING.indices step step) {
            send(JSONObject().put("reasoning_content", REASONING.substring(i, minOf(i + step, REASONING.length))))
            if (pause > 0) Thread.sleep(pause)
        }
        val call = if (mode == Mode.TOOL) toolCall(req) else null
        if (call != null) {
            val (name, arguments) = call
            send(JSONObject().put("tool_calls", JSONArray().put(JSONObject().put("index", 0).put("id", "call_$n").put("type", "function")
                .put("function", JSONObject().put("name", name).put("arguments", arguments.toString())))))
            send(JSONObject(), "tool_calls")
            val tail = JSONObject().put("id", "fake-$n").put("object", "chat.completion.chunk").put("choices", JSONArray()).put("usage", usage())
            out.write(("data: $tail\n\ndata: [DONE]\n\n").toByteArray(Charsets.UTF_8))
            out.flush()
            return
        }
        val said = toolResult(req)?.let { "（第 $n 次回复）工具返回：${it.take(80)}\n\n" + REPLY } ?: reply
        val end = if (mode == Mode.CUT) said.length / 2 else said.length
        for (i in 0 until end step step) {
            send(JSONObject().put("content", said.substring(i, minOf(i + step, end))))
            if (pause > 0) Thread.sleep(pause)
        }
        if (mode == Mode.CUT) {
            // Reset rather than a clean close, the way a dropped network looks to the client.
            client.setSoLinger(true, 0)
            client.close()
            return
        }
        send(JSONObject(), "stop")
        val tail = JSONObject().put("id", "fake-$n").put("object", "chat.completion.chunk").put("choices", JSONArray()).put("usage", usage())
        out.write(("data: $tail\n\ndata: [DONE]\n\n").toByteArray(Charsets.UTF_8))
        out.flush()
    }

    /**
     * For `fake-tool`: the call to make, or null once a tool has answered. It calls the declared tool whose name
     * the player's last message mentions, else ask_user, else get_time_info, else the first one declared.
     */
    private fun toolCall(req: JSONObject): Pair<String, JSONObject>? {
        val declared = req.optJSONArray("tools") ?: return null
        val names = (0 until declared.length()).mapNotNull { declared.optJSONObject(it)?.optJSONObject("function")?.optString("name") }
        if (names.isEmpty() || toolResult(req) != null) return null
        val messages = req.optJSONArray("messages") ?: JSONArray()
        val said = (messages.length() - 1 downTo 0).map { messages.getJSONObject(it) }.firstOrNull { it.optString("role") == "user" }
            ?.let { m -> m.optJSONArray("content")?.let { parts -> (0 until parts.length()).joinToString(" ") { parts.getJSONObject(it).optString("text") } }
                ?: m.optString("content") }.orEmpty()
        val name = names.filter { it in said }.maxByOrNull { it.length } ?: listOf("ask_user", "get_time_info").firstOrNull { it in names } ?: names.first()
        val note = "假模型写的一行字\n"
        return name to when (name) {
            "ask_user" -> JSONObject().put("questions", JSONArray()
                .put(JSONObject().put("id", "q1").put("question", "今晚想吃什么？").put("options", JSONArray().put("包子").put("面条")).put("selection_type", "single"))
                .put(JSONObject().put("id", "q2").put("question", "还有什么想说的？").put("selection_type", "text")))
            "eval_javascript" -> JSONObject().put("code", "[1, 2, 3].map(x => x * 2).join(',')")
            "clipboard_tool" -> JSONObject().put("action", "read")
            "shell" -> JSONObject().put("command", "ls -la")
            "list_dir" -> JSONObject().put("path", ".")
            "read_file", "delete_file" -> JSONObject().put("path", "note.txt")
            "create_file" -> JSONObject().put("path", "note.txt").put("content", note)
            "edit_file" -> JSONObject().put("path", "note.txt").put("content", "改过的一行字\n").put("expected", note)
            "rename_file" -> JSONObject().put("from", "note.txt").put("to", "note2.txt")
            else -> JSONObject()
        }
    }

    /** The text of a tool result that ends the conversation so far, if one does. */
    private fun toolResult(req: JSONObject): String? {
        val messages = req.optJSONArray("messages") ?: return null
        val last = messages.optJSONObject(messages.length() - 1) ?: return null
        return if (last.optString("role") == "tool") last.optString("content") else null
    }

    private fun models() = JSONObject().put("object", "list").put("data", JSONArray().apply {
        Mode.entries.forEach { put(JSONObject().put("id", it.model).put("object", "model")) }
    })

    private fun usage() = JSONObject().put("prompt_tokens", 100).put("completion_tokens", 300).put("total_tokens", 400)

    private fun error(message: String, code: String) =
        JSONObject().put("error", JSONObject().put("message", message).put("type", code).put("code", code))

    private fun json(out: OutputStream, status: Int, body: JSONObject) {
        val bytes = body.toString().toByteArray(Charsets.UTF_8)
        val reason = when (status) { 200 -> "OK"; 401 -> "Unauthorized"; 404 -> "Not Found"; 429 -> "Too Many Requests"; else -> "Internal Server Error" }
        out.write(("HTTP/1.1 $status $reason\r\nContent-Type: application/json\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n").toByteArray())
        out.write(bytes)
        out.flush()
    }

    /** The request line and lower-cased headers, or null if the client closed first. */
    private fun readHead(input: InputStream): Pair<String, Map<String, String>>? {
        val lines = mutableListOf<String>()
        val line = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return null
            if (b == '\n'.code) {
                val text = line.toString().trimEnd('\r')
                line.clear()
                if (text.isEmpty()) break
                lines += text
            } else line.append(b.toChar())
        }
        if (lines.isEmpty()) return null
        val headers = lines.drop(1).mapNotNull { h ->
            val i = h.indexOf(':')
            if (i <= 0) null else h.substring(0, i).trim().lowercase() to h.substring(i + 1).trim()
        }.toMap()
        return lines.first() to headers
    }

    private fun readFully(input: InputStream, length: Int): ByteArray {
        val buf = ByteArray(length)
        var read = 0
        while (read < length) {
            val r = input.read(buf, read, length - read)
            if (r < 0) break
            read += r
        }
        return buf
    }

    companion object {
        /** Kept apart from tools/mock-llm's 8765, which adb reverse may already hold on the device. */
        const val DEFAULT_PORT = 8770
        const val KEY = "sk-fake-local"

        val REASONING = ("用户这句话很短，先判断语气：像是试探，也像是随口一问。角色此刻刚收完摊，手上还沾着面粉，" +
            "回答不宜太长，但要留一个钩子让对话继续。先写动作，再写一句话，最后用环境收尾。" +
            "注意不要替用户做决定，也不要复述设定。").repeat(4)
        val REPLY = ("他把最后一笼包子挪到靠窗的位置，抬头看了你一眼。\n\n" +
            "“这么晚还没吃？”他擦了擦手，从蒸笼底下摸出两个还冒着热气的，“趁热，凉了皮就硬了。”\n\n" +
            "窗外的路灯忽明忽暗，**有只猫蹲在台阶上**，尾巴一下一下扫着落叶。\n\n" +
            "> 有些话，留到明天再说也不迟。\n\n" +
            "*他没再问什么，只是把收音机的声音调小了一点。*")
    }
}
