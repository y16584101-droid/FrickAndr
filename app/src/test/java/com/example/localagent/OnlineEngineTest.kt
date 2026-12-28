package com.example.localagent

import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** 各社の代わりに、決まった返事をする小さなサーバー。 */
private class FakeProvider(private val replies: List<(Socket) -> Unit>) {
    class Asked(val line: String, val headers: Map<String, String>, val body: JSONObject)

    val asked = CopyOnWriteArrayList<Asked>()
    private val server = ServerSocket(0, 10, InetAddress.getLoopbackAddress())
    val host = "http://127.0.0.1:${server.localPort}"

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = try {
                    server.accept()
                } catch (e: java.io.IOException) {
                    break
                }
                thread(isDaemon = true) { serve(socket) }
            }
        }
    }

    private fun serve(socket: Socket) = socket.use {
        val input = it.getInputStream()
        fun line(): String {
            val bytes = java.io.ByteArrayOutputStream()
            while (true) {
                val b = input.read()
                if (b < 0 || b == '\n'.code) break
                if (b != '\r'.code) bytes.write(b)
            }
            return bytes.toString("UTF-8")
        }
        val first = line()
        val headers = generateSequence { line().ifEmpty { null } }
            .associate { h -> h.substringBefore(':').lowercase() to h.substringAfter(':').trim() }
        val body = ByteArray(headers.getValue("content-length").toInt())
        java.io.DataInputStream(input).readFully(body)
        asked += Asked(first, headers, JSONObject(body.decodeToString()))
        replies[(asked.size - 1).coerceAtMost(replies.lastIndex)](it)
    }

    fun close() = server.close()

    companion object {
        fun stream(vararg events: String, hang: Boolean = false): (Socket) -> Unit = { socket ->
            val out = socket.getOutputStream()
            out.write("HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\nConnection: close\r\n\r\n".toByteArray())
            events.forEach { event ->
                out.write("event: x\r\ndata: $event\r\n\r\n".toByteArray())
                out.flush()
            }
            if (hang) Thread.sleep(20_000)
        }

        fun status(code: Int, body: String, vararg headers: String): (Socket) -> Unit = { socket ->
            val bytes = body.toByteArray()
            val lines = listOf("HTTP/1.1 $code X", "Content-Length: ${bytes.size}", "Connection: close") + headers
            socket.getOutputStream().apply {
                write((lines.joinToString("\r\n") + "\r\n\r\n").toByteArray())
                write(bytes)
                flush()
            }
        }
    }
}

class OnlineEngineTest {
    private val key = "test-key-0123456789-abcdef"
    private val rejected = mutableListOf<OnlineProvider>()
    private var server: FakeProvider? = null

    @After
    fun close() {
        server?.close()
    }

    private fun engine(provider: OnlineProvider, vararg replies: (Socket) -> Unit): OnlineEngine {
        val fake = FakeProvider(replies.toList()).also { server = it }
        return OnlineEngine({ OnlineChoice(provider, provider.models.first(), key) }, { rejected += it }, fake.host)
    }

    private fun chat(turns: List<ChatTurn> = listOf(ChatTurn(true, "こんにちは")), onPartial: (String) -> Boolean = { true }) =
        LlmRequest(TaskKind.CHAT, ModelMode.ONLINE, null, "system text", 768, { "使わない" }, onPartial, turns, "battery 80%")

    private fun step() = LlmRequest(TaskKind.HEAVY, ModelMode.ONLINE, null, "steps", 160, { "UI budget=$it" })

    private fun ask(engine: OnlineEngine, request: LlmRequest = chat()) =
        runBlocking { withTimeout(15_000) { engine.generate(request) {} } }

    private fun problem(engine: OnlineEngine, request: LlmRequest = chat()): LlmUnavailableException = try {
        ask(engine, request)
        throw AssertionError("失敗するはず")
    } catch (e: LlmUnavailableException) {
        assertFalse(e.message, key in e.message.orEmpty())
        e
    }

    private fun asked() = server!!.asked

    @Test
    fun geminiStreamsTextAndKeepsTheKeyOutOfTheAddress() {
        val seen = mutableListOf<String>()
        val engine = engine(
            OnlineProvider.GEMINI,
            FakeProvider.stream(
                """{"candidates":[{"content":{"role":"model","parts":[{"text":"考え中","thought":true}]}}]}""",
                """{"candidates":[{"content":{"role":"model","parts":[{"text":"こん"}]}}]}""",
                """{"candidates":[{"content":{"role":"model","parts":[{"text":"にちは"}]},"finishReason":"STOP"}]}""",
            ),
        )
        val reply = ask(engine, chat { seen.add(it) })
        assertEquals("こんにちは", reply.text)
        assertEquals(listOf("こん", "こんにちは"), seen)
        assertEquals("Gemini 3.8 Flash（オンライン）", reply.engine)
        val sent = asked().single()
        assertEquals("POST /v1beta/models/gemini-3.8-flash:streamGenerateContent?alt=sse HTTP/1.1", sent.line)
        assertEquals(key, sent.headers["x-goog-api-key"])
        assertTrue("battery 80%" in sent.body.getJSONObject("system_instruction").toString())
        assertFalse(sent.body.getJSONObject("generationConfig").has("thinkingConfig"))
    }

    @Test
    fun claudeIgnoresThinkingAndSendsTurnsInOrder() {
        val engine = engine(
            OnlineProvider.CLAUDE,
            FakeProvider.stream(
                """{"type":"message_start","message":{}}""",
                """{"type":"content_block_delta","index":0,"delta":{"type":"thinking_delta","thinking":"うーん"}}""",
                """{"type":"ping"}""",
                """{"type":"content_block_delta","index":1,"delta":{"type":"text_delta","text":"はい"}}""",
                """{"type":"message_delta","delta":{"stop_reason":"end_turn"}}""",
                """{"type":"message_stop"}""",
            ),
        )
        val turns = listOf(
            ChatTurn(false, "先頭の返事は送らない"),
            ChatTurn(true, "1つ目"),
            ChatTurn(true, "続けて2つ目"),
            ChatTurn(false, "返事"),
            ChatTurn(true, "3つ目"),
        )
        assertEquals("はい", ask(engine, chat(turns)).text)
        val sent = asked().single()
        assertEquals(key, sent.headers["x-api-key"])
        assertEquals("2026-10-21", sent.headers["anthropic-version"])
        val messages = sent.body.getJSONArray("messages")
        val shape = (0 until messages.length()).map(messages::getJSONObject).map { it.getString("role") to it.getString("content") }
        assertEquals(listOf("user" to "1つ目\n続けて2つ目", "assistant" to "返事", "user" to "3つ目"), shape)
        listOf("temperature", "top_p", "top_k", "thinking", "tool_choice").forEach { assertFalse(it, sent.body.has(it)) }
    }

    @Test
    fun openAiIsAskedNotToStore() {
        val engine = engine(
            OnlineProvider.OPENAI,
            FakeProvider.stream(
                """{"type":"response.created","response":{}}""",
                """{"type":"response.output_text.delta","delta":"どう"}""",
                """{"type":"response.output_text.delta","delta":"ぞ"}""",
                """{"type":"response.incomplete","response":{"incomplete_details":{"reason":"max_output_tokens"}}}""",
            ),
        )
        assertTrue(ask(engine).text.startsWith("どうぞ\n\n（長さの上限"))
        val sent = asked().single()
        assertEquals("Bearer $key", sent.headers["authorization"])
        assertFalse(sent.body.getBoolean("store"))
        assertEquals("medium", sent.body.getJSONObject("reasoning").getString("effort"))
    }

    @Test
    fun stepsEndAsSoonAsTheActionIsComplete() {
        val engine = engine(
            OnlineProvider.CLAUDE,
            FakeProvider.stream(
                """{"type":"content_block_delta","delta":{"type":"text_delta","text":"{\"action\":"}}""",
                """{"type":"content_block_delta","delta":{"type":"text_delta","text":"\"home\"}"}}""",
                hang = true,
            ),
        )
        val started = System.nanoTime()
        assertEquals("""{"action":"home"}""", ask(engine, step()).text)
        assertTrue((System.nanoTime() - started) / 1_000_000 < 5_000)
        val body = asked().single().body
        assertEquals("low", body.getJSONObject("output_config").getString("effort"))
        assertEquals("UI budget=12000", body.getJSONArray("messages").getJSONObject(0).getString("content"))
    }

    @Test
    fun wrongKeyIsExplainedWithoutShowingIt() {
        OnlineProvider.entries.forEach { provider ->
            val (code, body) = if (provider == OnlineProvider.GEMINI) {
                400 to """{"error":{"code":400,"message":"bad $key","status":"INVALID_ARGUMENT","details":[{"reason":"API_KEY_INVALID"}]}}"""
            } else {
                401 to """{"error":{"type":"authentication_error","message":"bad $key"}}"""
            }
            val e = problem(engine(provider, FakeProvider.status(code, body)))
            assertTrue(provider.name, e is OnlineKeyException)
            close()
        }
        assertEquals(OnlineProvider.entries.toList(), rejected)
    }

    @Test
    fun otherFailuresNeverRepeatTheKey() {
        val e = problem(engine(OnlineProvider.CLAUDE, FakeProvider.status(400, """{"error":{"message":"odd $key"}}""")))
        assertEquals("Anthropicのエラー 400: odd （キー）", e.message)
        assertTrue(rejected.isEmpty())
    }

    @Test
    fun waitsAndRetriesWhenBusy() {
        val engine = engine(
            OnlineProvider.CLAUDE,
            FakeProvider.status(529, """{"error":{"type":"overloaded_error"}}""", "Retry-After: 0"),
            FakeProvider.stream(
                """{"type":"content_block_delta","delta":{"type":"text_delta","text":"お待たせ"}}""",
                """{"type":"message_stop"}""",
            ),
        )
        assertEquals("お待たせ", ask(engine).text)
        assertEquals(2, asked().size)
    }

    @Test
    fun doesNotRetryWhenTheBalanceIsGone() {
        val gone = FakeProvider.status(429, """{"error":{"code":"credit_balance_exhausted"}}""", "Retry-After: 0")
        assertTrue("残高" in problem(engine(OnlineProvider.OPENAI, gone)).message.orEmpty())
        assertEquals(1, asked().size)
    }

    @Test
    fun refusalIsNotShownAsAnAnswer() {
        val claude = FakeProvider.stream("""{"type":"message_delta","delta":{"stop_reason":"refusal"}}""", """{"type":"message_stop"}""")
        assertTrue("答えられない" in problem(engine(OnlineProvider.CLAUDE, claude)).message.orEmpty())
        close()
        val gemini = FakeProvider.stream("""{"promptFeedback":{"blockReason":"SAFETY"}}""")
        assertTrue("答えられない" in problem(engine(OnlineProvider.GEMINI, gemini)).message.orEmpty())
    }

    @Test
    fun aRedirectIsNotFollowedWithTheKey() {
        val away = FakeProvider.status(307, "", "Location: http://127.0.0.1:1/")
        assertTrue("307" in problem(engine(OnlineProvider.OPENAI, away)).message.orEmpty())
        assertEquals(1, asked().size)
    }

    @Test
    fun aBrokenAnswerKeepsWhatArrived() {
        val half = FakeProvider.stream("""{"type":"response.output_text.delta","delta":"途中まで"}""")
        assertTrue(ask(engine(OnlineProvider.OPENAI, half)).text.startsWith("途中まで\n\n（通信が途中で切れました"))
    }

    @Test
    fun stoppingEndsTheRequestAtOnce() = runBlocking {
        val engine = engine(
            OnlineProvider.CLAUDE,
            FakeProvider.stream("""{"type":"content_block_delta","delta":{"type":"text_delta","text":"長い"}}""", hang = true),
        )
        val job = launch(Dispatchers.Default) {
            engine.generate(chat()) {}
            fail("止まるはず")
        }
        withTimeout(5_000) { while (asked().isEmpty()) delay(20) }
        delay(500)
        withTimeout(3_000) { job.cancelAndJoin() }
    }

    @Test
    fun saysSoWhenThereIsNoKeyOrNoNetwork() {
        val none = OnlineEngine(choice = { null })
        assertTrue(problem(none) is OnlineKeyException)
        val provider = OnlineProvider.GEMINI
        val offline = OnlineEngine({ OnlineChoice(provider, provider.models.first(), key) }, {}, "http://127.0.0.1:1")
        assertEquals("インターネットにつながりませんでした", problem(offline).message)
    }

    @Test
    fun keysAreTidiedOrRefused() {
        assertEquals(key, KeyVault.tidy("  $key\n"))
        listOf("", "short", "これはキーではない文字列です。長さは足りています", "x".repeat(600)).forEach {
            assertEquals(null, KeyVault.tidy(it))
        }
    }
}
