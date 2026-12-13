package wang.harlon.loginbase

import io.ktor.client.HttpClient
import io.ktor.client.HttpClientConfig
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.DefaultRequest
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.delete
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import io.ktor.http.encodeURLParameter
import io.ktor.http.encodeURLPathPart
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/**
 * loginbase 客户端，实现 [PROTOCOL_VERSION] 声明的协议版本。
 * **请当单例持有（每进程一个）**：单飞锁是实例字段（docs/design.md）。
 * 库不解析 JWT——原样存、原样用，客户端没有本地时间依赖。
 *
 * @param baseUrl 服务端挂载点，如 `https://api.example.com/auth`
 */
class AuthClient(
    baseUrl: String,
    private val tokenStore: TokenStore,
    configure: LoginbaseConfig.() -> Unit = {},
) {
    private val base: String = baseUrl.trimEnd('/')

    // 构造期读成不可变字段：调用方事后改 config 对象不影响已建好的 client
    private val localeProvider: () -> String?
    private val injectedEngine: HttpClientEngine?
    private val timeoutMillis: Long
    private val clientInfo: ClientInfo?

    init {
        val config = LoginbaseConfig().apply(configure)
        localeProvider = config.localeProvider
        injectedEngine = config.httpEngine
        timeoutMillis = config.timeoutMillis
        clientInfo = config.client
    }

    private val json = Json {
        ignoreUnknownKeys = true // 服务端加字段不该炸老客户端
    }

    // client 一律由本库自建（消费方最多给 engine，见 [LoginbaseConfig.httpEngine]）：
    // 插件集合因此可控，超时行为确定。惰性：不发 HTTP 的 API（signInUrl、restore）
    // 不该被「classpath 必须有 engine」连坐。
    private val httpDelegate = lazy {
        val engine = injectedEngine
        // 传 engine 的重载走 manageEngine = false，close() 不会关掉消费方的 engine
        if (engine != null) HttpClient(engine) { installPlugins() }
        else HttpClient { installPlugins() }
    }

    private fun HttpClientConfig<*>.installPlugins() {
        install(HttpTimeout) {
            requestTimeoutMillis = timeoutMillis
            connectTimeoutMillis = timeoutMillis
            socketTimeoutMillis = timeoutMillis
        }
        val info = clientInfo ?: return
        install(DefaultRequest) {
            headers.append(HttpHeaders.UserAgent, info.userAgent())
            headers.append(CLIENT_VERSION_HEADER, info.version)
            headers.append(CLIENT_PLATFORM_HEADER, info.platform.wire)
        }
    }

    private val http: HttpClient by httpDelegate

    /** 刷新互斥：见 [refresh] 对单飞的说明 */
    private val refreshMutex = Mutex()

    /**
     * 存储写入互斥（毫秒级；[refreshMutex] 跨 HTTP 往返是秒级）。
     * 嵌套固定 refreshMutex 外、storeMutex 内。
     */
    private val storeMutex = Mutex()

    // 已完成的刷新轮次（单飞共享的载体）。MutableStateFlow：id 要在锁外读，
    // 不能依赖锁的内存语义；id 与 outcome 同对象保证一起读到
    private data class RefreshRound(val id: Int, val outcome: RefreshOutcome?)

    private val lastRound = MutableStateFlow(RefreshRound(id = 0, outcome = null))

    private val _authState = MutableStateFlow<AuthState>(AuthState.Unknown)
    val authState: StateFlow<AuthState> = _authState.asStateFlow()

    /**
     * 从存储恢复登录态。App 启动时调一次，之后 [authState] 才有意义。
     * 顺带排空停泊的 OAuth 回跳（进程在授权期间被回收的场景），结果照常从
     * [oauthResults] 送达；返回**排空之后**的状态。
     */
    suspend fun restore(): AuthState {
        val state = if (tokenStore.load() != null) AuthState.SignedIn
        else AuthState.SignedOut(SignOutReason.NoSession)
        _authState.value = state
        when (val parked = OAuthCallbackParking.take()) {
            is ParkedResult.Callback -> handleOAuthCallback(parked.url)
            is ParkedResult.Outcome -> publish(parked.outcome)
            null -> Unit
        }
        return _authState.value
    }

    /**
     * `POST /code/send`。无论账号是否存在都成功（防枚举）。
     * 邮件语言由 [localeProvider] 决定随请求上报；取不到时字段整个省略、不发 `und`（见 [usableTag]）。
     */
    suspend fun sendCode(email: String): SendCodeResult {
        val payload = buildMap {
            put("email", email)
            resolveLocale()?.let { put("locale", it) }
        }
        val body = request("$base/code/send", payload)
        return SendCodeResult(
            cooldownSeconds = body.intOrNull("cooldownSeconds") ?: DEFAULT_COOLDOWN
        )
    }

    // 每次现取不缓存：用户可能刚切了语言。usableTag 净化的是 provider 的返回值——
    // 消费方拼回落链时可能把 "und" 传进来
    private fun resolveLocale(): String? =
        localeProvider().usableTag() ?: platformLanguageTag()

    /**
     * `POST /code/verify`，成功即建立会话并落盘。
     *
     * **本地已有会话时自动带上 Bearer**（服务端 3.2.0 起）：服务端把当前会话的用户交给 App 裁决——
     * 游客账号绑上这个邮箱（用户不变），或切到该邮箱已有的账号。两种结果响应同构，都是落盘一对新令牌。
     * 自动带而不是让调用方选：忘了带的后果是另建一个新号、游客账号上的权益成孤儿，而且看不出来。
     *
     * 带的 access token 过期时服务端回 401（验证码不焚），这里刷新后用同一个码重试一次；
     * 会话已终结就不带 Bearer 重试，退化为普通登录。
     */
    suspend fun verifyCode(email: String, code: String): AuthSession {
        val url = "$base/code/verify"
        val payload = mapOf("email" to email, "code" to code)
        val token = accessToken()
        val body = if (token == null) {
            request(url, payload)
        } else {
            try {
                request(url, payload, bearer = token)
            } catch (e: LoginbaseException.Api) {
                if (e.status != 401) throw e
                when (val outcome = refresh()) {
                    is RefreshOutcome.Success -> request(url, payload, bearer = outcome.tokens.accessToken)
                    // 原会话已不可达，没有身份可续接
                    is RefreshOutcome.SessionEnded, RefreshOutcome.NoSession -> request(url, payload)
                    // 会话与验证码都还在：如实报错，让用户重试，别在这时悄悄另建新号
                    is RefreshOutcome.Failed -> throw outcome.cause
                }
            }
        }
        return body.toSession().also { persist(it.tokens) }
    }

    // 串行化 signInAsGuest：连点两次不该建出两个账号
    private val guestMutex = Mutex()

    /**
     * `POST /guest`（服务端 3.2.0 起、需服务端提供 `onGuest`）：**无凭证建立会话**，成功即落盘。
     * 用于「没注册也要在服务端有账号」的场景，如未登录购买。之后登录照常走 [sendCode] + [verifyCode]。
     *
     * 库不区分游客：[authState] 照样是 [AuthState.SignedIn]，「这个账号有没有邮箱」由 App 从自己的档案端点取。
     *
     * 服务端不幂等（每次调用建一个新账号），所以**本地已有会话时拒绝执行**、抛 [IllegalStateException]：
     * 覆盖掉已有会话等于丢掉那个账号。调用前先看 [authState]。请求在途时别处登录成功了也一样抛，
     * 已有的会话保留、刚建的游客会话丢弃。这是调用时序的问题而不是认证失败，所以不属于 [LoginbaseException]。
     */
    suspend fun signInAsGuest(): AuthSession = guestMutex.withLock {
        check(tokenStore.load() == null) { "signInAsGuest() requires no existing session" }
        val session = request("$base/guest", emptyMap()).toSession()
        // 请求在途时别处可能已经登录成功：落盘前在 storeMutex 里重读，游客会话绝不覆盖已有会话。
        // 被丢弃的游客账号没有任何凭证指向它，也没有权益，由服务端自行清理
        storeMutex.withLock {
            check(tokenStore.load() == null) { "a session was established while signInAsGuest() was in flight" }
            persist(session.tokens)
        }
        session
    }

    /**
     * 拼登录授权入口，交给**外部浏览器**打开（不要用内嵌 WebView）。Android 直接用
     * browser 模块的 `signIn()`，一般不必手动走这条。
     * 回跳带 `otc`，由 [handleOAuthCallback] 或 [exchangeOtc] 兑换。
     */
    fun signInUrl(provider: OAuthProvider, redirect: String): String = buildString {
        append(base).append("/oauth/").append(provider.id.encodeURLPathPart()).append("/start")
        append("?redirect=").append(redirect.encodeURLParameter())
        // 浏览器发出的 start 带不了 App 的头，版本 / 平台只能走参数（link 的授权 URL 是服务端换来的，
        // 那条轨由 link/start 的请求头覆盖）
        clientInfo?.let {
            append("&client_version=").append(it.version.encodeURLParameter())
            append("&client_platform=").append(it.platform.wire)
        }
    }

    /** `POST /oauth/exchange`：拿 deepLink 回来的 otc 换令牌对，成功即落盘。 */
    suspend fun exchangeOtc(otc: String): AuthSession =
        request("$base/oauth/exchange", mapOf("otc" to otc))
            .toSession()
            .also { persist(it.tokens) }

    private val _oauthResults = MutableSharedFlow<OAuthOutcome>(
        replay = 1, // 兜「投递早于订阅」：进程回收后 restore() 里的处理先于 UI 订阅
        extraBufferCapacity = 1,
    )

    /**
     * 消费方唯一的 OAuth 结果通道（发起 UI 可能随进程消失，结果不走返回值）。
     * **不是历史记录**——处理完调 [consumeOauthResult] 清掉。
     */
    val oauthResults: SharedFlow<OAuthOutcome> = _oauthResults.asSharedFlow()

    /** 声明 [oauthResults] 的当前结果已处理完，清掉 replay 缓存。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    fun consumeOauthResult() {
        _oauthResults.resetReplayCache()
    }

    // 最近一次 otc 兑换及结果（oauthMutex 保护）：otc 单次有效而回跳可能重复送达，
    // 不去重则第二次兑换 invalid_otc，用户刚成功就看到假失败
    private var lastOtcExchange: Pair<String, OAuthOutcome>? = null

    // 保护 lastOtcExchange，并把重复回跳的并发兑换收敛成一次
    private val oauthMutex = Mutex()

    /**
     * 处理一次 OAuth 回跳，**所有通路的唯一汇合点**。
     * 幂等：同一 otc 只兑换一次，重复送入返回缓存结果、不重复投递。
     * 结果必发一份到 [oauthResults]（UI 只看那里），返回值给直接调用方。
     * 不抛业务异常：兑换失败映射 [OAuthOutcome.Failed]，认不出映射 [OAuthOutcome.Unrecognized]。
     */
    suspend fun handleOAuthCallback(url: String): OAuthOutcome =
        when (val parsed = OAuthCallbackParams.parse(url)) {
            is OAuthCallbackParams.Login -> exchangeOtcIdempotent(parsed.otc)
            is OAuthCallbackParams.Linked ->
                publish(OAuthOutcome.Linked(OAuthProvider(parsed.provider)))
            is OAuthCallbackParams.Failed -> publish(OAuthOutcome.Failed(parsed.reason))
            OAuthCallbackParams.Unrecognized -> publish(OAuthOutcome.Unrecognized(url))
        }

    @OptIn(LoginbaseInternalApi::class) // oauthFailureReason 的 opt-in 是给外部模块的墙，库内使用无虞
    private suspend fun exchangeOtcIdempotent(otc: String): OAuthOutcome =
        oauthMutex.withLock {
            // 失败结果同样缓存：重复送达的是同一次流程，答案不该因为问了两遍而变化
            lastOtcExchange?.takeIf { it.first == otc }?.let { return@withLock it.second }
            val outcome = try {
                OAuthOutcome.SignedIn(exchangeOtc(otc))
            } catch (e: CancellationException) {
                throw e // 取消不是结果：不缓存、不投递，下次送达照常兑换
            } catch (e: LoginbaseException) {
                OAuthOutcome.Failed(e.oauthFailureReason())
            }
            lastOtcExchange = otc to outcome
            publish(outcome)
        }

    private suspend fun <T : OAuthOutcome> publish(outcome: T): T {
        _oauthResults.emit(outcome)
        return outcome
    }

    /**
     * 浏览器模块专用投递口（见 [LoginbaseInternalApi]）：取消、开浏览器前的失败这类
     * 不经回跳 URL 的结果也必须走 [oauthResults] 唯一通道。消费方代码不该调它。
     */
    @LoginbaseInternalApi
    suspend fun publishOAuthOutcome(outcome: OAuthOutcome) {
        publish(outcome)
    }

    /**
     * `POST /oauth/{provider}/link/start`：**已登录用户**绑定第二身份，返回授权 URL。
     * 先 POST 再开浏览器：这步要 Bearer 鉴权，浏览器导航带不了头。
     * [clientFlowId] 随 body 上行（服务端 2.1.0 起接收），供消费方埋点跨库对齐。
     * 回跳是 `linked=<provider>` / `error=<reason>`，不产生新会话。
     */
    suspend fun linkUrl(
        provider: OAuthProvider,
        redirect: String,
        clientFlowId: String? = null,
    ): String {
        val token = accessToken()
            ?: throw LoginbaseException.NotAuthenticated(
                "Linking an OAuth identity requires an authenticated session"
            )
        val body = request(
            url = "$base/oauth/${provider.id.encodeURLPathPart()}/link/start",
            // 走 body 而非 query：这步要 Bearer，且授权 URL 由服务端返回，拼在 URL 上服务端看不到
            payload = buildMap {
                put("redirect", redirect)
                clientFlowId?.takeIf { it.isNotBlank() }?.let { put("client_flow_id", it) }
            },
            bearer = token,
        )
        return body.stringOrNull("authorizeUrl")
            ?: throw LoginbaseException.MalformedResponse("authorizeUrl")
    }

    /**
     * `POST /account/delete/code`（服务端 3.1.0 起）：往**账号邮箱**发删号验证码，客户端不传邮箱。
     * 服务端可能拒删（[AuthError.DELETION_BLOCKED]，原因在 [LoginbaseException.Api.reason]），
     * 此时不发信——用户不会收了码才被拒。
     */
    suspend fun sendAccountDeletionCode(): SendCodeResult {
        val body = authedRequest(
            url = "$base/account/delete/code",
            payload = buildMap { resolveLocale()?.let { put("locale", it) } },
            action = "Deleting an account",
        )
        return SendCodeResult(
            cooldownSeconds = body.intOrNull("cooldownSeconds") ?: DEFAULT_COOLDOWN
        )
    }

    /**
     * `POST /account/delete`（服务端 3.1.0 起）：凭删号码删除账号，成功后清本地会话。
     * 与 [signOut] 相反，**先等服务端成功再清本地**：删号失败时用户应仍是登录态，能看到错误并重试。
     */
    suspend fun deleteAccount(code: String) {
        authedRequest(
            url = "$base/account/delete",
            payload = mapOf("code" to code),
            action = "Deleting an account",
        )
        withContext(NonCancellable) { clearLocally() }
    }

    /**
     * 需要 Bearer 的 POST：本地 access token 过期（401）时单飞刷新后重试一次。
     * 刷新失败说明会话已不可用，按未登录处理。
     */
    private suspend fun authedRequest(
        url: String,
        payload: Map<String, String>,
        action: String,
    ): JsonObject {
        val notAuthenticated = { LoginbaseException.NotAuthenticated("$action requires an authenticated session") }
        val token = accessToken() ?: throw notAuthenticated()
        return try {
            request(url, payload, bearer = token)
        } catch (e: LoginbaseException.Api) {
            if (e.status != 401) throw e
            val fresh = accessToken(forceRefresh = true) ?: throw notAuthenticated()
            request(url, payload, bearer = fresh)
        }
    }

    /**
     * 取当前 access token；无会话或刷新失败返回 null。
     * 顺手把还停在 Unknown 的 [authState] 补齐——避免「状态说 Unknown、这里却有令牌」的矛盾。
     * @param forceRefresh 业务请求 401 时传 true，走单飞刷新再重试一次
     */
    suspend fun accessToken(forceRefresh: Boolean = false): String? {
        if (forceRefresh) {
            return when (val outcome = refresh()) {
                is RefreshOutcome.Success -> outcome.tokens.accessToken
                else -> null
            }
        }
        val tokens = tokenStore.load()
        syncStateIfUnknown(tokens)
        return tokens?.accessToken
    }

    // 只在 Unknown 时动手：别的状态是别处按更完整的信息写下的，不该被覆盖
    private fun syncStateIfUnknown(tokens: TokenPair?) {
        if (_authState.value != AuthState.Unknown) return
        _authState.value = if (tokens != null) AuthState.SignedIn
        else AuthState.SignedOut(SignOutReason.NoSession)
    }

    /**
     * `POST /refresh`，**单飞**：同一时刻至多一条真实刷新在飞，排队者复用同轮结果
     * （进锁前记 [lastRound] 编号，进锁后编号变了即有人替我干完了）。
     * **失败也共享**——等待者各自重发会撞穿服务端救活护栏（docs/design.md）。
     */
    suspend fun refresh(): RefreshOutcome {
        val existing = tokenStore.load()
        syncStateIfUnknown(existing) // 与 accessToken 同一条不变式：读过存储就不再是 Unknown
        if (existing == null) {
            return RefreshOutcome.NoSession
                .also { signedOutUnlessAlready(SignOutReason.NoSession) }
        }

        // 【必须在锁外读】记的是「我何时来排队」。挪进锁里判断恒不成立，
        // 单飞静默退化成各刷各的——不报错，只是变慢变贵
        val entryRound = lastRound.value.id

        return refreshMutex.withLock {
            val completed = lastRound.value
            // 【必须排在读存储之前】排后面的话，会话被 401 清掉时等待者会先掉进
            // NoSession 早返回，拿不到 SessionEnded 归因
            if (completed.id != entryRound) {
                return@withLock completed.outcome
                    ?: RefreshOutcome.NoSession // 不可达：id 推进过就必然带着结果
            }

            val current = tokenStore.load() ?: run {
                // 等锁期间会话没了（并发 signOut 或别人刷到 401）。幂等防御；
                // UnlessAlready 保留别人写下的更精确归因。未发一个字节，不记轮次
                signedOutUnlessAlready(SignOutReason.NoSession)
                return@withLock RefreshOutcome.NoSession
            }

            val outcome = runRound(current)
            lastRound.value = RefreshRound(entryRound + 1, outcome)
            outcome
        }
    }

    /** 一次真实的刷新尝试：发请求、判定、必要时落盘。**假定已持有 [refreshMutex]**。 */
    private suspend fun runRound(current: TokenPair): RefreshOutcome {
        val response = try {
            // 请求必有限时（client 自建、[installTimeout] 必然生效），锁不会被永久持有
            http.post("$base/refresh") {
                contentType(ContentType.Application.Json)
                setBody(jsonBody(mapOf("refreshToken" to current.refreshToken)))
            }
        } catch (e: CancellationException) {
            // 只有当前协程确实被取消才传播：ktor 在消费方 close() 自己的 client 时会
            // 连带取消在途请求，那个取消与调用方无关——原样抛会让调用方 launch 静默丢结果
            currentCoroutineContext().ensureActive()
            return refreshFailed(LoginbaseException.Network(e))
        } catch (e: Exception) {
            // 传输层失败（含超时）：会话可能好好的，**绝不清**
            return refreshFailed(LoginbaseException.Network(e))
        }

        if (response.status.value == 401) {
            val body = response.parseJsonOrNull()
            val reason = RefreshFailure.fromWire(
                body?.stringOrNull("reason").orEmpty()
            )
            // 唯一允许清会话的分支：服务端明确说 token 不存在。
            // UnlessAlready：并发 signOut 可能已先写下更准确的归因
            storeMutex.withLock {
                tokenStore.clear()
                signedOutUnlessAlready(SignOutReason.SessionEnded(reason))
            }
            return RefreshOutcome.SessionEnded(reason)
        }
        if (!response.status.isSuccess()) {
            // 5xx / 其他：可能是暂时的，保留会话让调用方重试
            return refreshFailed(
                LoginbaseException.Api(response.status.value, AuthError.INTERNAL)
            )
        }

        val body = response.parseJsonOrNull()
            ?: return refreshFailed(LoginbaseException.MalformedResponse("body"))
        val tokens = body.toTokenPair()
            ?: return refreshFailed(
                LoginbaseException.MalformedResponse("accessToken/refreshToken")
            )

        // 先落盘再宣告成功（没存住就当没刷成）。落盘前在 storeMutex 里重读比对：
        // 等响应期间并发 signOut 可能已清会话，缺这步就是「点了登出半秒后被刷新响应
        // 复活」的老 bug；检查与写入必须原子，只查不锁仍是概率性正确
        val persisted = try {
            storeMutex.withLock {
                if (tokenStore.load()?.refreshToken != current.refreshToken) {
                    false // 会话已被清或被换掉，这对令牌属于上一条会话，丢弃
                } else {
                    persist(tokens)
                    true
                }
            }
        } catch (e: CancellationException) {
            // 取消如实传播。这里不需要 ensureActive 守卫：TokenStore 是我们直接调的，
            // 取消必然来自调用方本身
            throw e
        } catch (e: Exception) {
            return refreshFailed(LoginbaseException.Storage(e))
        }
        if (!persisted) {
            return RefreshOutcome.NoSession // 不碰 authState：清会话那方已写下更准确的原因
        }
        return RefreshOutcome.Success(tokens)
    }

    /**
     * 登出当前会话：先清本地（[authState] 立即变 [AuthState.SignedOut]），再 `DELETE /sessions`。
     * 服务端调用尽力而为——用户点了登出就该立刻是登出的，网络失败与慢都不该拦；本函数仍等
     * DELETE 结束才返回，登出后的 UI 该跟 [authState] 走，别挂在返回之后。
     * **只取 [storeMutex] 不取 [refreshMutex]**：后者可能被在途刷新占几十秒；
     * 与在途刷新的竞态由落盘前重读比对收敛。
     */
    suspend fun signOut(): Unit = signOutInternal("$base/sessions")

    /** 登出该用户全部会话：先清本地，再 `DELETE /sessions/all`。同样尽力而为。 */
    suspend fun signOutAll(): Unit = signOutInternal("$base/sessions/all")

    /**
     * 先清本地、再发 DELETE：闲置连接被静默丢弃时 DELETE 要挂满超时，本地清除排在它后面，
     * 用户就要对着「还登录着」干等（⏱ 2026-09-23 Android 实测 15s）。
     * 本地清除包 [NonCancellable]，调用方被取消也必定完成；DELETE 的取消照常传播。
     */
    private suspend fun signOutInternal(url: String) {
        val token = withContext(NonCancellable) { clearLocally() } ?: return
        try {
            http.delete(url) { header(HttpHeaders.Authorization, "Bearer $token") }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 尽力而为：服务端那条会话最坏自然失效
        }
    }

    // 与 refresh 的「重读比对 + 落盘」在 storeMutex 上互斥，两个顺序都给出正确结果；
    // 缺这把锁，clear 会插进重读与落盘之间，退化回会话复活 bug
    /** @return 清除前的 access token，供随后的 DELETE 使用；本来就没会话时为 null */
    private suspend fun clearLocally(): String? = storeMutex.withLock {
        val token = tokenStore.load()?.accessToken
        tokenStore.clear()
        signedOut(SignOutReason.UserInitiated)
        token
    }

    /**
     * 关闭本库的 [HttpClient]；**不会关你注入的 engine**。按单例用法一辈子不用调，
     * 是给测试与 DI 重建场景准备的；调用后本实例不应再使用。
     */
    fun close() {
        if (httpDelegate.isInitialized()) http.close()
    }

    private suspend fun persist(tokens: TokenPair) {
        tokenStore.save(tokens)
        _authState.value = AuthState.SignedIn
    }

    private fun signedOut(reason: SignOutReason) {
        _authState.value = AuthState.SignedOut(reason)
    }

    /**
     * 幂等防御专用：已是登出态就**不覆盖**——别处可能写了更精确的原因
     * （如 SessionEnded），无条件改写会让 UI 永远弹不出「登录已失效」。
     */
    private fun signedOutUnlessAlready(reason: SignOutReason) {
        if (_authState.value !is AuthState.SignedOut) signedOut(reason)
    }

    /**
     * 刷新失败：置 [AuthState.RefreshFailed]。会话没被清、不是登出。
     * 登出态优先：迟到的刷新失败不把已登出的人改回「还登着」。
     */
    private fun refreshFailed(cause: LoginbaseException): RefreshOutcome.Failed {
        if (_authState.value !is AuthState.SignedOut) {
            _authState.value = AuthState.RefreshFailed(cause)
        }
        return RefreshOutcome.Failed(cause)
    }

    /**
     * POST JSON：2xx 返回响应体，否则按协议抛 [LoginbaseException.Api]；
     * 传输层异常包成 [LoginbaseException.Network]。
     */
    private suspend fun request(
        url: String,
        payload: Map<String, String>,
        bearer: String? = null,
    ): JsonObject {
        val response = try {
            http.post(url) {
                contentType(ContentType.Application.Json)
                if (bearer != null) header(HttpHeaders.Authorization, "Bearer $bearer")
                setBody(jsonBody(payload))
            }
        } catch (e: CancellationException) {
            // 取消不是失败：原样穿透，否则破坏结构化并发
            throw e
        } catch (e: Exception) {
            throw LoginbaseException.Network(e)
        }
        val body = response.parseJsonOrNull()
        if (!response.status.isSuccess()) {
            val raw = body?.stringOrNull("error").orEmpty()
            // raw 为空（网关错误页、空体）时回退 http_<status>，保住诊断信息
            val diagnosable = raw.ifEmpty { "http_${response.status.value}" }
            throw LoginbaseException.Api(
                status = response.status.value,
                error = AuthError.fromWire(raw),
                retryAfterSeconds = body?.intOrNull("retryAfterSeconds"),
                rawError = diagnosable,
                reason = body?.stringOrNull("reason"),
            )
        }
        return body ?: JsonObject(emptyMap())
    }

    private fun jsonBody(payload: Map<String, String>): String =
        json.encodeToString(
            JsonObject.serializer(),
            buildJsonObject { payload.forEach { (k, v) -> put(k, JsonPrimitive(v)) } },
        )

    // 不是协议 JSON（网关错误页、空体）返回 null。不用 runCatching：它连
    // CancellationException 一起吞，破坏结构化并发
    private suspend fun HttpResponse.parseJsonOrNull(): JsonObject? {
        val text = try {
            bodyAsText()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return null
        }
        return try {
            json.parseToJsonElement(text) as? JsonObject
        } catch (_: SerializationException) {
            null
        }
    }

    private fun JsonObject.toTokenPair(): TokenPair? {
        val access = stringOrNull("accessToken")
        val refresh = stringOrNull("refreshToken")
        return if (access.isNullOrEmpty() || refresh.isNullOrEmpty()) null
        else TokenPair(access, refresh)
    }

    private fun JsonObject.toSession(): AuthSession {
        val tokens = toTokenPair()
            ?: throw LoginbaseException.MalformedResponse("accessToken/refreshToken")
        return AuthSession(
            tokens = tokens,
            isNewUser = booleanOrNull("isNewUser"),
            user = this["user"],
        )
    }

    private companion object {
        const val DEFAULT_COOLDOWN = 60
    }
}
