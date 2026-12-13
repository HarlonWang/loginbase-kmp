package wang.harlon.loginbase

import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlin.test.assertIs
import kotlin.test.assertNull

/** 游客会话（服务端 3.2.0）：signInAsGuest + verifyCode 自动带 Bearer */
class GuestSessionTest {

    private val tokens = """{"accessToken":"a1","refreshToken":"r1"}"""

    @Test
    fun `signInAsGuest 打 guest 端点、不带 Bearer，成功即落盘并置 SignedIn`() = authTest {
        val store = InMemoryTokenStore()
        var sawUrl: String? = null
        var sawBearer: String? = null
        var sawBody: String? = null
        val (client, _) = clientWith(store) { request ->
            sawUrl = request.url.toString()
            sawBearer = request.headers[HttpHeaders.Authorization]
            sawBody = (request.body as TextContent).text
            respond("""{"accessToken":"g-a","refreshToken":"g-r","user":{"id":"g1"}}""", HttpStatusCode.OK, jsonHeaders())
        }
        client.restore()
        val session = client.signInAsGuest()
        assertEquals("$BASE/guest", sawUrl)
        assertNull(sawBearer)
        assertEquals("{}", sawBody)
        assertEquals(TokenPair("g-a", "g-r"), session.tokens)
        assertNull(session.isNewUser)
        assertEquals(TokenPair("g-a", "g-r"), store.load())
        assertEquals(AuthState.SignedIn, client.authState.value)
    }

    @Test
    fun `本地已有会话时 signInAsGuest 拒绝执行，不打服务端、不动会话`() = authTest {
        val store = InMemoryTokenStore(TokenPair("a0", "r0"))
        var calls = 0
        val (client, _) = clientWith(store) {
            calls++
            respond(tokens, HttpStatusCode.OK, jsonHeaders())
        }
        assertFailsWith<IllegalStateException> { client.signInAsGuest() }
        assertEquals(0, calls)
        assertEquals(TokenPair("a0", "r0"), store.load())
    }

    @Test
    fun `signInAsGuest 在途时别处登录成功，游客会话不覆盖已有会话`() = authTest {
        val store = InMemoryTokenStore()
        val (client, _) = clientWith(store) {
            // 模拟 /guest 往返期间另一条登录流程已经落盘
            store.save(TokenPair("real-a", "real-r"))
            respond(tokens, HttpStatusCode.OK, jsonHeaders())
        }
        client.restore()
        assertFailsWith<IllegalStateException> { client.signInAsGuest() }
        assertEquals(TokenPair("real-a", "real-r"), store.load())
    }

    @Test
    fun `并发 signInAsGuest 只建一个账号`() = authTest {
        val store = InMemoryTokenStore()
        var calls = 0
        val (client, _) = clientWith(store) {
            calls++
            respond(tokens, HttpStatusCode.OK, jsonHeaders())
        }
        val results = List(4) { async { runCatching { client.signInAsGuest() } } }.awaitAll()
        assertEquals(1, calls)
        assertEquals(1, results.count { it.isSuccess })
        assertEquals(3, results.count { it.exceptionOrNull() is IllegalStateException })
    }

    @Test
    fun `服务端未启用或限流时原样抛出，不落盘`() = authTest {
        val store = InMemoryTokenStore()
        var status = HttpStatusCode.NotFound
        var body = """{"error":"not_configured"}"""
        val (client, _) = clientWith(store) { respond(body, status, jsonHeaders()) }
        client.restore()

        assertEquals(AuthError.NOT_CONFIGURED, assertFailsWith<LoginbaseException.Api> { client.signInAsGuest() }.error)

        status = HttpStatusCode.TooManyRequests
        body = """{"error":"too_many_requests","retryAfterSeconds":3600}"""
        val limited = assertFailsWith<LoginbaseException.Api> { client.signInAsGuest() }
        assertEquals(AuthError.TOO_MANY_REQUESTS, limited.error)
        assertEquals(3600, limited.retryAfterSeconds)

        assertNull(store.load())
        assertIs<AuthState.SignedOut>(client.authState.value)
    }

    @Test
    fun `verifyCode 无会话时不带 Bearer`() = authTest {
        var sawBearer: String? = "unset"
        val (client, _) = clientWith(InMemoryTokenStore()) { request ->
            sawBearer = request.headers[HttpHeaders.Authorization]
            respond(tokens, HttpStatusCode.OK, jsonHeaders())
        }
        client.verifyCode("a@x.com", "123456")
        assertNull(sawBearer)
    }

    @Test
    fun `verifyCode 有会话时自动带 Bearer，成功后落盘新令牌`() = authTest {
        val store = InMemoryTokenStore(TokenPair("g-a", "g-r"))
        var sawBearer: String? = null
        val (client, _) = clientWith(store) { request ->
            sawBearer = request.headers[HttpHeaders.Authorization]
            respond("""{"accessToken":"a1","refreshToken":"r1","isNewUser":true}""", HttpStatusCode.OK, jsonHeaders())
        }
        client.restore()
        val session = client.verifyCode("a@x.com", "123456")
        assertEquals("Bearer g-a", sawBearer)
        assertEquals(true, session.isNewUser)
        assertEquals(TokenPair("a1", "r1"), store.load())
        assertEquals(AuthState.SignedIn, client.authState.value)
    }

    @Test
    fun `verifyCode 的 Bearer 过期 401 时刷新后用同一个码重试`() = authTest {
        val store = InMemoryTokenStore(TokenPair("stale", "g-r"))
        val verifies = mutableListOf<Pair<String?, String>>()
        val (client, _) = clientWith(store) { request ->
            when (request.url.encodedPath) {
                "/auth/refresh" -> respond("""{"accessToken":"fresh","refreshToken":"g-r2"}""", HttpStatusCode.OK, jsonHeaders())
                else -> {
                    val bearer = request.headers[HttpHeaders.Authorization]
                    verifies += bearer to (request.body as TextContent).text
                    if (bearer == "Bearer stale") respond("""{"error":"Invalid token"}""", HttpStatusCode.Unauthorized, jsonHeaders())
                    else respond(tokens, HttpStatusCode.OK, jsonHeaders())
                }
            }
        }
        client.verifyCode("a@x.com", "123456")
        assertEquals(listOf<String?>("Bearer stale", "Bearer fresh"), verifies.map { it.first })
        assertTrue("a@x.com" in verifies[0].second && "123456" in verifies[0].second, verifies[0].second)
        assertEquals(verifies[0].second, verifies[1].second)
        assertEquals(TokenPair("a1", "r1"), store.load())
    }

    @Test
    fun `verifyCode 的 Bearer 401 且会话已终结时不带 Bearer 重试，退化为普通登录`() = authTest {
        val store = InMemoryTokenStore(TokenPair("stale", "dead"))
        val bearers = mutableListOf<String?>()
        var refreshCalls = 0
        val (client, _) = clientWith(store) { request ->
            when (request.url.encodedPath) {
                "/auth/refresh" -> respond(
                    """{"error":"invalid_refresh_token","reason":"session_not_found"}""",
                    HttpStatusCode.Unauthorized,
                    jsonHeaders(),
                ).also { refreshCalls++ }
                else -> {
                    val bearer = request.headers[HttpHeaders.Authorization]
                    bearers += bearer
                    if (bearer != null) respond("""{"error":"Invalid token"}""", HttpStatusCode.Unauthorized, jsonHeaders())
                    else respond(tokens, HttpStatusCode.OK, jsonHeaders())
                }
            }
        }
        client.restore()
        client.verifyCode("a@x.com", "123456")
        // 不带 Bearer 重试必须是刷新判了会话终结之后的事，不能一见 401 就丢掉绑定
        assertEquals(1, refreshCalls)
        assertEquals(listOf<String?>("Bearer stale", null), bearers)
        assertEquals(TokenPair("a1", "r1"), store.load())
        assertEquals(AuthState.SignedIn, client.authState.value)
    }

    @Test
    fun `verifyCode 的 Bearer 401 而刷新打不通时如实抛出，会话保留、不另建新号`() = authTest {
        val store = InMemoryTokenStore(TokenPair("stale", "g-r"))
        val bearers = mutableListOf<String?>()
        var refreshCalls = 0
        val (client, _) = clientWith(store) { request ->
            when (request.url.encodedPath) {
                "/auth/refresh" -> respond("oops", HttpStatusCode.BadGateway).also { refreshCalls++ }
                else -> {
                    bearers += request.headers[HttpHeaders.Authorization]
                    respond("""{"error":"Invalid token"}""", HttpStatusCode.Unauthorized, jsonHeaders())
                }
            }
        }
        val failure = assertFailsWith<LoginbaseException> { client.verifyCode("a@x.com", "123456") }
        // 抛出的得是刷新那次的失败，不是把第一次验码的 401 原样丢给调用方
        assertTrue(refreshCalls >= 1, "应当先尝试刷新")
        assertTrue(failure !is LoginbaseException.Api || failure.status != 401, "不应原样抛出验码的 401：$failure")
        assertEquals(listOf<String?>("Bearer stale"), bearers)
        assertEquals(TokenPair("stale", "g-r"), store.load())
    }

    @Test
    fun `verifyCode 带 Bearer 时验证码错误照常抛出，会话不变`() = authTest {
        val store = InMemoryTokenStore(TokenPair("g-a", "g-r"))
        val (client, _) = clientWith(store) {
            respond("""{"error":"invalid_code"}""", HttpStatusCode.BadRequest, jsonHeaders())
        }
        val e = assertFailsWith<LoginbaseException.Api> { client.verifyCode("a@x.com", "000000") }
        assertEquals(AuthError.INVALID_CODE, e.error)
        assertEquals(TokenPair("g-a", "g-r"), store.load())
    }
}
