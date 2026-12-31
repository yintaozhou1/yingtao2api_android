package com.all.yt.net

import android.net.Uri
import com.all.yt.data.Account
import com.all.yt.data.AppRepository
import com.all.yt.data.AuthSession
import com.all.yt.data.ChatDelta
import com.all.yt.data.ChatRequest
import com.all.yt.data.ChatResult
import com.all.yt.data.ChatToolCall
import com.all.yt.data.CheckinResult
import com.all.yt.data.CheckinStatus
import com.all.yt.data.ModelInfo
import com.all.yt.data.QuotaSnapshot
import com.all.yt.data.TokenUsage
import com.all.yt.data.jwtExpMs
import com.all.yt.data.sha256Bytes
import com.all.yt.data.sha256Raw
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.UUID

data class TraeLoginResult(
    val accessToken: String,
    val refreshToken: String,
    val expiresAt: Long,
    val refreshExpiresAt: Long,
    val userId: String,
    val nickname: String,
    val enterpriseId: String,
    val machineId: String,
    val deviceId: String,
    val apiHost: String = TraeApi.OAUTH_HOST,
)

object TraeApi {
    const val AGENT_HOST = "https://trae-api-cn.mchost.guru"
    const val UG_HOST = "https://api.trae.cn"
    const val OAUTH_HOST = "https://api.trae.com.cn"
    const val CONSOLE_HOST = "https://www.trae.cn"
    const val CLIENT_ID = "en1oxy7wnw8j9n"
    const val APP_ID = "6eefa01c-1036-4c7e-9ca5-d891f63bfcd8"
    const val IDE_VERSION = "0.1.52"
    // 2026-12-20 实测：version code 20261124 的目录从 20261001 的 79 个升到 81 个，
    // deepseek-v4.1-flash-1214 / doubao-seed-2.2-turbo 仅从该版本开始出现。
    const val IDE_VERSION_CODE = "20261124"
    const val PLUGIN_VERSION = "2.3.62834"
    const val USER_AGENT = "Trae/0.1.52"
    const val CALLBACK_PORT = 18080
    const val CALLBACK_PATH = "/authorize"
    private const val DEFAULT_FUNCTION = "solo_work_lite"
    private const val MAX_COMPLETION_TOKENS = 64000
    private const val MAX_CONTEXT = 1000000
    private const val PROMPT_MAX_TOKENS = 936000

    private val PRIORITY_FUNCTIONS = listOf(
        "solo_agent", "solo_work_lite", "solo_agent_remote", "solo_work_remote",
        "solo_agent_lite", "chat_v3", "builder_v3", "solo_coder", "solo_design_lite",
        "solo_design_remote", "git_ai", "code_reviewer", "code_review_summary",
        "multimodal", "system_diagnosis",
    )

    fun startAuth(callbackPort: Int = CALLBACK_PORT): AuthSession {
        val machineId = randomHex(32)
        val deviceId = (1_000_000_000_000_000L + SecureRandom().nextLong().let { (it and Long.MAX_VALUE) } % 2_999_999_999_999_998L).toString()
        val trace = (machineId + deviceId).takeLast(16).padStart(16, '0')
        val callback = "http://127.0.0.1:$callbackPort$CALLBACK_PATH"
        val url = Uri.parse("$CONSOLE_HOST/authorization").buildUpon()
            .appendQueryParameter("login_version", "1")
            .appendQueryParameter("auth_from", "solo")
            .appendQueryParameter("login_channel", "native_ide")
            .appendQueryParameter("plugin_version", PLUGIN_VERSION)
            .appendQueryParameter("auth_type", "local")
            .appendQueryParameter("client_id", CLIENT_ID)
            .appendQueryParameter("redirect", "0")
            .appendQueryParameter("login_trace_id", trace)
            .appendQueryParameter("auth_callback_url", callback)
            .appendQueryParameter("machine_id", machineId)
            .appendQueryParameter("device_id", deviceId)
            .appendQueryParameter("x_device_id", deviceId)
            .appendQueryParameter("x_machine_id", machineId)
            .appendQueryParameter("x_device_brand", "PC")
            .appendQueryParameter("x_device_type", "PC")
            .appendQueryParameter("x_os_version", "1.0")
            .appendQueryParameter("x_app_version", IDE_VERSION)
            .appendQueryParameter("x_app_type", "stable")
            .build()
            .toString()
        return AuthSession(
            authUrl = url,
            machineId = machineId,
            deviceId = deviceId,
        )
    }

    suspend fun completeCallback(callbackUrl: String, machineId: String, deviceId: String): TraeLoginResult {
        val uri = Uri.parse(callbackUrl)
        val userInfo = parseJsonParam(uri.getQueryParameter("userInfo"))
        val userJwt = parseJsonParam(uri.getQueryParameter("userJwt"))
        val refreshFromQuery = uri.getQueryParameter("refreshToken").orEmpty()
        val refresh = refreshFromQuery.ifBlank { userJwt?.optString("RefreshToken").orEmpty() }
        val userId = userInfo?.optString("UserID").orEmpty()
        val nickname = userInfo?.optString("ScreenName").orEmpty()
        val tenantId = userInfo?.optString("TenantID").orEmpty()
        if (refresh.isNotBlank()) {
            val exchanged = exchangeToken(refresh, OAUTH_HOST)
            return exchanged.copy(
                userId = userId,
                nickname = nickname,
                enterpriseId = tenantId,
                machineId = machineId,
                deviceId = deviceId,
            )
        }
        val directToken = userJwt?.optString("Token").orEmpty()
        if (directToken.isNotBlank()) {
            return TraeLoginResult(
                accessToken = directToken,
                refreshToken = refresh,
                expiresAt = jwtExpMs(directToken),
                refreshExpiresAt = 0L,
                userId = userId,
                nickname = nickname,
                enterpriseId = tenantId,
                machineId = machineId,
                deviceId = deviceId,
            )
        }
        val code = uri.getQueryParameter("code") ?: uri.getQueryParameter("authCode")
        if (!code.isNullOrBlank()) {
            error("TRAE 当前回调只返回授权码，暂不支持该授权码交换流程，请重新登录")
        }
        error("TRAE 回调缺少 refreshToken / userJwt.Token")
    }

    suspend fun exchangeToken(refreshToken: String, apiHost: String): TraeLoginResult {
        val body = JSONObject()
            .put("ClientID", CLIENT_ID)
            .put("RefreshToken", refreshToken)
            .put("ClientSecret", "-")
            .put("UserID", "")
        val headers = mapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json",
            "User-Agent" to USER_AGENT,
        )
        val result = Http.request(
            "POST",
            "${apiHost.trimEnd('/')}/cloudide/api/v3/trae/oauth/ExchangeToken",
            headers,
            body.toString(),
            15_000,
            30_000,
        )
        if (result.code == 401 || result.code == 403) {
            throw ApiException(401, result.body, "TRAE 登录态已过期，请重新登录")
        }
        if (result.code !in 200..299) {
            throw ApiException(result.code, result.body, "TRAE 刷新令牌失败（HTTP ${result.code}）")
        }
        val root = runCatching { JSONObject(result.body) }.getOrNull()
            ?: throw ApiException(result.code, result.body, "TRAE 令牌响应不是 JSON")
        val obj = root.optJSONObject("Result") ?: root.optJSONObject("result") ?: root
        val token = firstString(obj, "Token", "token", "accessToken")
        if (token.isBlank()) {
            val message = firstString(obj, "Message", "message", "Error", "error")
            throw ApiException(result.code, result.body, message.ifBlank { "TRAE 令牌响应缺少 Token" })
        }
        val newRefresh = firstString(obj, "RefreshToken", "refreshToken").ifBlank { refreshToken }
        var expiresAt = parseTime(firstValue(obj, "TokenExpireAt", "tokenExpireAt"))
        if (expiresAt <= 0L) {
            val duration = firstLong(obj, "TokenExpireDuration", "tokenExpireDuration")
            if (duration > 0) expiresAt = System.currentTimeMillis() + duration * 1000L
        }
        if (expiresAt <= 0L) expiresAt = jwtExpMs(token)
        var refreshExpires = parseTime(firstValue(obj, "RefreshExpireAt", "refreshExpireAt"))
        if (refreshExpires <= 0L) {
            val duration = firstLong(obj, "RefreshExpireDuration", "refreshExpireDuration")
            if (duration > 0) refreshExpires = System.currentTimeMillis() + duration * 1000L
        }
        return TraeLoginResult(
            accessToken = token,
            refreshToken = newRefresh,
            expiresAt = expiresAt,
            refreshExpiresAt = refreshExpires,
            userId = "",
            nickname = "",
            enterpriseId = "",
            machineId = "",
            deviceId = "",
            apiHost = apiHost,
        )
    }

    suspend fun fetchUserInfo(account: Account): Account {
        val body = JSONObject().put("ReqSource", "IDE").put("IDEVersion", IDE_VERSION)
        val headers = mapOf(
            "Content-Type" to "application/json",
            "Accept" to "application/json",
            "User-Agent" to USER_AGENT,
            "X-Cloudide-Token" to account.accessToken,
        )
        val host = account.apiHost.ifBlank { OAUTH_HOST }.trimEnd('/')
        val result = runCatching {
            Http.request("POST", "$host/cloudide/api/v3/trae/GetUserInfo", headers, body.toString(), 15_000, 30_000)
        }.getOrNull() ?: return account
        if (result.code !in 200..299) return account
        val root = runCatching { JSONObject(result.body) }.getOrNull() ?: return account
        val obj = root.optJSONObject("Result") ?: root.optJSONObject("result") ?: return account
        val uid = traeString(obj, "UserID", "userId", "uid").ifBlank { account.userId }
        val name = traeString(obj, "ScreenName", "screenName").ifBlank { account.nickname }
        val enterprise = traeString(obj, "EnterpriseID", "enterpriseId").ifBlank { account.enterpriseId }
        val phone = traeString(obj, "NonPlainTextMobile", "nonPlainTextMobile")
        val email = traeString(obj, "NonPlainTextEmail", "nonPlainTextEmail")
        return account.copy(
            userId = uid,
            nickname = name,
            enterpriseId = enterprise,
            phone = phone.ifBlank { account.phone },
            email = email.ifBlank { account.email },
        )
    }

    suspend fun refresh(account: Account): Account {
        if (account.refreshToken.isBlank()) throw ApiException(401, "", "缺少 refresh_token，请重新登录")
        val host = account.apiHost.ifBlank { OAUTH_HOST }
        val result = exchangeToken(account.refreshToken, host)
        return account.copy(
            accessToken = result.accessToken,
            refreshToken = result.refreshToken.ifBlank { account.refreshToken },
            expiresAt = result.expiresAt,
            refreshExpiresAt = result.refreshExpiresAt.takeIf { it > 0 } ?: account.refreshExpiresAt,
            apiHost = host,
            needsRelogin = false,
        )
    }

    fun wireDeviceId(account: Account): String {
        val raw = account.deviceId
        if (raw.isNotBlank() && raw.length <= 16 && raw.all(Char::isDigit) && raw.toLongOrNull()?.let { it in 1..3_999_999_999_999_999L } == true) {
            return raw
        }
        val seed = account.deviceId.ifBlank { account.userId }
        if (seed.isBlank()) return ""
        val hash = sha256Bytes("trae-wire-device:$seed")
        val value = ByteBuffer.wrap(hash, 0, 8).long
        val mapped = 1_000_000_000_000_000L + java.lang.Long.remainderUnsigned(value, 2_999_999_999_999_999L)
        return mapped.toString()
    }

    private fun checkinDeviceId(account: Account, generation: Int): String {
        val base = account.deviceId.ifBlank { account.machineId }
        if (base.isBlank() || account.userId.isBlank()) return ""
        val seed = buildString {
            append("trae-checkin\u0000")
            append(base)
            append("\u0000")
            append(account.userId)
            if (generation > 0) {
                append("\u0000retry\u0000")
                append(generation)
            }
        }
        val hash = sha256Bytes(seed)
        val value = ByteBuffer.wrap(hash, 0, 8).long
        return (1_000_000_000_000_000L + java.lang.Long.remainderUnsigned(value, 9_000_000_000_000_000L)).toString()
    }

    private fun seededStream(seed: String, label: String, length: Int): ByteArray {
        val prefix = "$label:$seed".toByteArray(Charsets.UTF_8)
        val out = java.io.ByteArrayOutputStream()
        var counter = 0
        while (out.size() < length) {
            val input = ByteArray(prefix.size + 4)
            System.arraycopy(prefix, 0, input, 0, prefix.size)
            input[prefix.size] = (counter ushr 24).toByte()
            input[prefix.size + 1] = (counter ushr 16).toByte()
            input[prefix.size + 2] = (counter ushr 8).toByte()
            input[prefix.size + 3] = counter.toByte()
            out.write(sha256Raw(input))
            counter++
        }
        return out.toByteArray().copyOf(length)
    }

    private fun marketUserId(uid: String): String {
        val bytes = seededStream(uid, "market", 16)
        bytes[6] = ((bytes[6].toInt() and 0x0f) or 0x40).toByte()
        bytes[8] = ((bytes[8].toInt() and 0x3f) or 0x80).toByte()
        val hex = bytes.joinToString("") { "%02x".format(it) }
        return "${hex.substring(0, 8)}-${hex.substring(8, 12)}-${hex.substring(12, 16)}-${hex.substring(16, 20)}-${hex.substring(20)}"
    }

    private fun sessionId(uid: String): String = seededStream(uid, "sess", 32).joinToString("") { "%02x".format(it) }

    private fun checkinHeaders(account: Account, generation: Int): Map<String, String> {
        val uid = account.userId
        val device = checkinDeviceId(account, generation)
        val traceId = randomHex(32)
        return mapOf(
            "Content-Type" to "application/json",
            "Accept" to "*/*",
            "Accept-Language" to "zh-CN",
            "User-Agent" to "VSCode 1.107.1 (TRAE SOLO CN)",
            "Authorization" to "Cloud-IDE-JWT ${account.accessToken}",
            "X-Market-Client-Id" to "VSCode 1.107.1",
            "X-Market-User-Id" to marketUserId(uid),
            "X-User-Region" to "CN",
            "X-Device-Id" to device,
            "X-Lgw-Req-Sdk-Type" to "3",
            "Package-Type" to "stable_cn",
            "X-Lscbd-Aid" to "787976",
            "X-Lscbd-Platform" to "windows",
            "App-Version" to IDE_VERSION,
            "X-Tt-Trace-Id" to "00-$traceId-01",
            "Vscode-Sessionid" to sessionId(uid),
            "X-Request-Id" to UUID.randomUUID().toString(),
            "Sec-Fetch-Dest" to "empty",
            "Sec-Fetch-Mode" to "no-cors",
            "Sec-Fetch-Site" to "none",
        )
    }

    suspend fun checkinStatus(account: Account): CheckinStatus {
        val result = Http.postJson(
            "$UG_HOST/trae/api/v2/ug/checkin_credits/status",
            checkinHeaders(account, 0),
            "{}",
            30_000,
        )
        val root = runCatching { JSONObject(result.body) }.getOrNull()
            ?: throw ApiException(result.code, result.body, "TRAE 签到状态响应不是 JSON")
        val code = root.optInt("code", -1)
        if (result.code !in 200..299 || code != 0) {
            val message = root.optString("message").ifBlank { "TRAE 签到状态查询失败（code=$code）" }
            throw ApiException(result.code, result.body, message)
        }
        val data = root.optJSONObject("data")
        fun readBool(key: String, default: Boolean): Boolean =
            if (root.has(key) && !root.isNull(key)) root.optBoolean(key, default)
            else data?.optBoolean(key, default) ?: default
        fun readDouble(key: String): Double {
            val value = if (root.has(key) && !root.isNull(key)) root.optDouble(key, 0.0)
            else data?.optDouble(key, 0.0) ?: 0.0
            return value.takeIf { it.isFinite() } ?: 0.0
        }
        fun readInt(key: String): Int =
            if (root.has(key) && !root.isNull(key)) root.optInt(key, 0) else data?.optInt(key, 0) ?: 0
        val checkedIn = readBool("checked_in", false)
        val enabled = readBool("enable", true)
        return CheckinStatus(
            active = enabled,
            todayCheckedIn = checkedIn,
            dailyCredit = readDouble("credits"),
            totalCredits = readDouble("total_credits"),
            streakDays = readInt("streak_days"),
            claimable = enabled && !checkedIn,
            message = if (checkedIn) "今日已签到" else "可签到",
        )
    }

    suspend fun checkin(account: Account, knownStatus: CheckinStatus? = null): CheckinResult {
        // 先查状态：已签到的账号不能再发 claim（上游幂等返回 code=0 会被误当成新签到成功）。
        // 调用方已经查过就复用，不再多打一次。
        val before = knownStatus ?: runCatching { checkinStatus(account) }.getOrNull()
        if (before != null) {
            if (!before.active) return CheckinResult(false, message = "签到活动未开启")
            if (before.todayCheckedIn) {
                return CheckinResult(
                    ok = true,
                    alreadyCheckedIn = true,
                    credit = 0.0,
                    streakDays = before.streakDays,
                    message = "今日已签到",
                )
            }
        }
        var generation = 0
        var lastError = "TRAE 签到失败"
        while (generation <= 4) {
            try {
                val result = Http.postJson(
                    "$UG_HOST/trae/api/v2/ug/checkin_credits/claim",
                    checkinHeaders(account, generation),
                    "{}",
                    30_000,
                )
                val root = runCatching { JSONObject(result.body) }.getOrNull()
                if (root == null) {
                    lastError = "TRAE 签到响应不是 JSON（HTTP ${result.code}）"
                    if (result.code >= 500) {
                        generation++
                        continue
                    }
                    return CheckinResult(false, message = lastError)
                }
                val code = root.optInt("code", -1)
                when {
                    code == 0 -> {
                        if (result.code !in 200..299) {
                            return CheckinResult(false, message = "TRAE 签到失败（HTTP ${result.code}）")
                        }
                        val status = try {
                            checkinStatus(account)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (_: Throwable) {
                            null
                        }
                        val rawMessage = root.optString("message").ifBlank { "签到成功" }
                        val already = rawMessage.contains("已签到") || rawMessage.contains("已领取")
                        return CheckinResult(
                            ok = true,
                            alreadyCheckedIn = already,
                            credit = if (already) 0.0 else (status?.dailyCredit ?: 0.0),
                            streakDays = status?.streakDays ?: before?.streakDays ?: 0,
                            message = if (already) "今日已签到" else rawMessage,
                        )
                    }
                    code == 9074 -> {
                        generation++
                        lastError = "设备号被上游拒绝，已更换设备号重试"
                    }
                    else -> {
                        return CheckinResult(
                            false,
                            message = root.optString("message").ifBlank { "TRAE 签到失败（code=$code）" },
                        )
                    }
                }
            } catch (e: Throwable) {
                lastError = e.message ?: "TRAE 签到网络失败"
                generation++
                if (generation > 4) break
                kotlinx.coroutines.delay(1000L)
            }
        }
        return CheckinResult(false, message = lastError)
    }

    /** TRAE 列表按不同客户端身份返回的模型数量不同：IDE 3.4.x 会多出 -350K/-500K 等模型。 */
    private data class TraeListClient(val appVersion: String, val ideVersion: String, val code: String)

    private val TRAE_LIST_CLIENTS = listOf(
        TraeListClient("default", IDE_VERSION, IDE_VERSION_CODE), // 当前已用身份（上游实测 81 个）
        TraeListClient("0.1.69", "0.1.69", "20260917"), // TRAE SOLO CN 0.1.69
        TraeListClient("3.4.30", "3.4.30", "20261201"), // 3.4.x IDE（多出 -350K/-500K 等）
    )

    suspend fun fetchModels(account: Account, includeFallback: Boolean): List<ModelInfo> {
        val body = JSONObject().apply {
            put("functions", JSONArray(listOf(
                "ui_builder_v2", "solo_coder", "chat_v3", "solo_builder", "builder_v3",
                "builder", "chat", "inline_chat", "git_ai", "custom_agent_generation",
                "utils", "code_reviewer", "code_review_summary", "solo_agent",
                "solo_agent_remote", "solo_work_remote", "solo_agent_lite",
                "solo_work_lite", "solo_design_lite", "solo_design_remote",
                "multimodal", "system_diagnosis",
            )))
            put("agent_type", "")
            put("current_config_info", JSONObject().put("config_name", "").put("is_custom_model", false))
            put("mode_type", 0)
            put("access_type", 0)
            put("ab_force_vids", "")
            put("ab_autotest_advanced_mode", 0)
            put("show_custom_model", true)
        }
        val baseHeaders = chatHeaders(account, stream = false, acceptJson = true)
        // 并发询问三个客户端身份并按 config_name 合并（先到为主，后来的只补缺）。
        val roots = coroutineScope {
            TRAE_LIST_CLIENTS.map { client ->
                async {
                    runCatching {
                        val headers = baseHeaders + mapOf(
                            "X-App-Version" to client.appVersion,
                            "X-App-Version-Code" to client.code,
                            "X-Ide-Version" to client.ideVersion,
                            "X-Ide-Version-Code" to client.code,
                        )
                        val result = Http.request(
                            "POST",
                            "$AGENT_HOST/api/ide/v1/batch_get_detail_param",
                            headers,
                            body.toString(),
                            15_000,
                            30_000,
                        )
                        if (result.code in 200..299) JSONObject(result.body) else null
                    }.getOrNull()
                }
            }.awaitAll().filterNotNull()
        }
        val merged = mergeTraeModelRoots(roots)
        val online = merged?.let { runCatching { parseModelResponse(account.channel, it) }.getOrDefault(emptyList()) }.orEmpty()
        if (online.isNotEmpty()) return online
        return if (includeFallback) fallbackModels(account.channel) else emptyList()
    }

    /** 按 function 合并非同一客户端身份的条目；同身份内按 config_name 去重，跨身份保留供解析阶段优选。 */
    private fun mergeTraeModelRoots(roots: List<JSONObject>): JSONObject? {
        val byFunction = LinkedHashMap<String, MutableList<JSONObject>>()
        for (root in roots) {
            val configs = root.optJSONArray("function_configs") ?: root.optJSONArray("FunctionConfigs") ?: continue
            val seenInRoot = HashMap<String, MutableSet<String>>()
            for (i in 0 until configs.length()) {
                val group = configs.optJSONObject(i) ?: continue
                val function = traeString(group, "function", "Function")
                if (function !in PRIORITY_FUNCTIONS) continue
                val list = group.optJSONArray("config_info_list") ?: group.optJSONArray("ConfigInfoList") ?: continue
                val entries = byFunction.getOrPut(function) { ArrayList() }
                val seenIds = seenInRoot.getOrPut(function) { HashSet() }
                for (j in 0 until list.length()) {
                    val entry = list.optJSONObject(j) ?: continue
                    val id = traeString(entry, "config_name", "ConfigName")
                    if (id.isBlank() || !seenIds.add(id)) continue
                    entries.add(entry)
                }
            }
        }
        val groups = JSONArray()
        for ((function, entries) in byFunction) {
            if (entries.isEmpty()) continue
            val items = JSONArray()
            entries.forEach { items.put(it) }
            groups.put(JSONObject().put("function", function).put("config_info_list", items))
        }
        if (groups.length() == 0) return null
        return JSONObject().put("function_configs", groups)
    }

    private data class TraeParsedEntry(
        val info: ModelInfo,
        val isCustomModel: Boolean,
        val hasReasoningOptions: Boolean,
        val raw: JSONObject,
    )

    private data class TraeMaxInfo(
        val most: Int,
        val window: Int,
        val function: String,
    )

    private const val TRAE_MAX_SUFFIX = "-max"

    private data class TraeReasoningConfig(
        val options: List<String>,
        val defaultLevel: String,
        val supportThinking: Boolean?,
    )

    /**
     * 与上游 parseTraeBatchModelList 逐项对齐：
     * - 根/分组/条目字段同时接受 snake_case 与 PascalCase；
     * - 只接受 TRAE_CHANNELS 白名单内的 function；
     * - 按响应原始顺序处理；同 id 重复时：仅一方有思考档位则留该方，
     *   双方都有则只换排名更高的通道，双方都无则保留后遇到的；
     * - 去重之后再剔除自定义模型（上游 listAllModels 的 isTraeModelCallable）。
     */
    private fun parseModelResponse(channel: String, root: JSONObject): List<ModelInfo> {
        val configs = root.optJSONArray("function_configs") ?: root.optJSONArray("FunctionConfigs") ?: return emptyList()
        val rankOf = PRIORITY_FUNCTIONS.withIndex().associate { it.value to it.index }
        val byId = LinkedHashMap<String, TraeParsedEntry>()
        val chosenRank = HashMap<String, Int>()
        val allById = LinkedHashMap<String, MutableList<TraeParsedEntry>>()
        for (i in 0 until configs.length()) {
            val group = configs.optJSONObject(i) ?: continue
            val function = traeString(group, "function", "Function")
            val rank = rankOf[function] ?: continue
            val list = group.optJSONArray("config_info_list") ?: group.optJSONArray("ConfigInfoList") ?: continue
            for (j in 0 until list.length()) {
                val entry = list.optJSONObject(j) ?: continue
                val parsed = parseTraeConfigEntry(channel, function, entry) ?: continue
                // 自定义模型对网关不可调用，提前剔除，避免占住同 id 的普通模型条目。
                if (parsed.isCustomModel) continue
                val id = parsed.info.modelId
                allById.getOrPut(id) { ArrayList() }.add(parsed)
                val incumbent = byId[id]
                if (incumbent == null) {
                    byId[id] = parsed
                    chosenRank[id] = rank
                    continue
                }
                val incumbentHas = incumbent.hasReasoningOptions
                val candidateHas = parsed.hasReasoningOptions
                if (incumbentHas && !candidateHas) continue
                if (incumbentHas && candidateHas) {
                    if (rank >= (chosenRank[id] ?: 0)) continue
                }
                byId[id] = parsed
                chosenRank[id] = rank
            }
        }
        val selected = byId.values.toList()
        val selectedIds = selected.map { it.info.modelId }.toSet()
        val result = ArrayList<ModelInfo>()
        for (entry in selected) {
            val info = entry.info
            result.add(info)
            // Max 模式变体：与上游 magpie 的 `MAX = "-max"` 一致，有 __max 详表且 max 窗口大于 dev 时生成。
            if ((info.modelId + TRAE_MAX_SUFFIX) in selectedIds) continue
            val max = findTraeMaxInfo(info.function, allById[info.modelId].orEmpty()) ?: continue
            result.add(
                ModelInfo(
                    channel = channel,
                    modelId = info.modelId + TRAE_MAX_SUFFIX,
                    displayName = info.displayName + " (Max)",
                    contextWindow = max.window,
                    maxOutputTokens = if (max.most > 0) max.most else info.maxOutputTokens,
                    supportsImages = info.supportsImages,
                    multiplier = info.multiplier,
                    originalMultiplier = info.originalMultiplier,
                    billingNote = info.billingNote,
                    reasoningEfforts = info.reasoningEfforts,
                    defaultEffort = info.defaultEffort,
                    function = max.function,
                    configName = info.modelId,
                    maxMode = true,
                    maxContextWindow = max.window,
                    maxModeOutputTokens = if (max.most > 0) max.most else info.maxModeOutputTokens,
                    fetchedAt = info.fetchedAt,
                ),
            )
        }
        return result
    }

    /** 与上游 maxModel 一致：在同一个模型的所有条目里找 __max 详表与更大的 max 窗口。 */
    private fun findTraeMaxInfo(
        selectedFunction: String,
        entries: List<TraeParsedEntry>,
    ): TraeMaxInfo? {
        if (entries.isEmpty()) return null
        val ordered = entries.sortedBy { if (it.info.function == selectedFunction) 0 else 1 }
        var at: TraeParsedEntry? = null
        var atDetail: Pair<String, Int>? = null
        for (entry in ordered) {
            val detail = findTraeMaxDetail(entry)
            if (detail != null) {
                at = entry
                atDetail = detail
                break
            }
        }
        if (at == null || atDetail == null) return null
        val orderedFromAt = listOf(at) + ordered.filter { it !== at }
        val window = firstTraeContextValue(orderedFromAt, listOf("max", "Max"))
        if (window <= 0) return null
        val devBudget = firstTraeContextValue(orderedFromAt, listOf("dev", "Dev"))
        if (window <= devBudget) return null
        return TraeMaxInfo(atDetail.second, window, at.info.function)
    }

    private fun findTraeMaxDetail(entry: TraeParsedEntry): Pair<String, Int>? {
        val arr = entry.raw.optJSONArray("model_detail_list") ?: entry.raw.optJSONArray("ModelDetailList") ?: return null
        for (i in 0 until arr.length()) {
            val detail = arr.optJSONObject(i) ?: continue
            val name = traeString(detail, "model_name")
            if (name.endsWith("__max")) {
                val most = traeLong(detail, "max_tokens", "MaxTokens")?.takeIf { it > 0 }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt() ?: 0
                return name to most
            }
        }
        return null
    }

    private fun firstTraeContextValue(entries: List<TraeParsedEntry>, keys: List<String>): Int {
        for (entry in entries) {
            val raw = (entry.raw.opt("context_window_tokens") ?: entry.raw.opt("ContextWindowTokens")) as? JSONObject ?: continue
            for (key in keys) {
                val value = traeLong(raw, key)
                if (value != null && value > 0) return value.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
            }
        }
        return 0
    }

    private fun parseTraeConfigEntry(channel: String, function: String, entry: JSONObject): TraeParsedEntry? {
        val id = traeString(entry, "config_name", "ConfigName")
        if (id.isBlank()) return null
        val usage = traeString(entry, "usage", "Usage")
        if (usage.isNotBlank() && usage != "chat_completion") return null
        if (traeBool(entry, "config_switch", "ConfigSwitch") == false) return null
        if (traeBool(entry, "is_invisible_to_user", "IsInvisibleToUser") == true) return null
        val display = (entry.opt("display_config") ?: entry.opt("DisplayConfig")) as? JSONObject
        val displayName = display?.let { traeString(it, "display_name") }?.takeIf { it.isNotBlank() } ?: id
        val isCustomModel = display?.let { traeBool(it, "is_custom_model", "IsCustomModel") } ?: false
        val reasoning = readTraeReasoningConfig(entry)
        val hasReasoning = reasoning != null && reasoning.supportThinking != false && reasoning.options.isNotEmpty()
        val efforts = if (hasReasoning) reasoning.options else emptyList()
        val defaultEffort = if (hasReasoning) {
            val declared = reasoning.defaultLevel
            if (declared.isNotBlank() && efforts.contains(declared)) declared else strongestTraeEffort(efforts)
        } else null
        val rateInfo = parseTraeRate(entry)
        val candidate = ModelInfo(
            channel = channel,
            modelId = id,
            displayName = displayName,
            contextWindow = readTraeContextWindow(entry) ?: 0,
            maxOutputTokens = readTraeDetailMaxTokens(entry, "__dev") ?: 0,
            supportsImages = display?.let { traeBool(it, "multimodal", "Multimodal") } ?: false,
            multiplier = rateInfo.first,
            originalMultiplier = rateInfo.second,
            reasoningEfforts = efforts,
            defaultEffort = defaultEffort,
            function = function,
            configName = id,
            maxMode = display?.let { traeBool(it, "max_mode", "MaxMode") } ?: false,
            maxContextWindow = readTraeMaxContextWindow(entry) ?: 0,
            maxModeOutputTokens = readTraeDetailMaxTokens(entry, "__max") ?: 0,
            fetchedAt = System.currentTimeMillis(),
        )
        return TraeParsedEntry(candidate, isCustomModel, hasReasoning, entry)
    }

    private fun readTraeReasoningConfig(entry: JSONObject): TraeReasoningConfig? {
        val raw = (entry.opt("reasoning_effort_config") ?: entry.opt("ReasoningEffortConfig")) as? JSONObject ?: return null
        val options = ArrayList<String>()
        val rawOptions = raw.optJSONArray("options") ?: raw.optJSONArray("Options")
        if (rawOptions != null) {
            for (i in 0 until rawOptions.length()) {
                when (val item = rawOptions.opt(i)) {
                    is String -> item.trim().takeIf { it.isNotEmpty() }?.let { options.add(it) }
                    is JSONObject -> traeString(item, "openclawLevel", "level", "Level").trim()
                        .takeIf { it.isNotEmpty() }?.let { options.add(it) }
                }
            }
        }
        val defaultLevel = traeString(raw, "default_level", "DefaultLevel")
        val supportThinking = traeBool(raw, "support_thinking", "SupportThinking")
        if (options.isEmpty() && defaultLevel.isBlank() && supportThinking == null) return null
        return TraeReasoningConfig(options, defaultLevel, supportThinking)
    }

    private fun effortRank(name: String): Int = when (name.trim().lowercase()) {
        "minimal", "light" -> 1
        "low" -> 2
        "medium" -> 3
        "high" -> 4
        "xhigh", "extra_high" -> 5
        "max" -> 6
        else -> -1
    }

    private fun strongestTraeEffort(options: List<String>): String? {
        if (options.isEmpty()) return null
        if (options.contains("max")) return "max"
        var best: String? = null
        var bestRank = -1
        for (option in options) {
            val rank = effortRank(option)
            if (rank > bestRank) {
                best = option
                bestRank = rank
            }
        }
        return best ?: options.last()
    }

    private fun readTraeContextWindow(entry: JSONObject): Int? {
        val raw = (entry.opt("context_window_tokens") ?: entry.opt("ContextWindowTokens")) as? JSONObject ?: return null
        val value = traeLong(raw, "dev", "Dev", "max", "Max") ?: return null
        return value.takeIf { it > 0 }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
    }

    private fun readTraeMaxContextWindow(entry: JSONObject): Int? {
        val raw = (entry.opt("context_window_tokens") ?: entry.opt("ContextWindowTokens")) as? JSONObject ?: return null
        val value = traeLong(raw, "max", "Max") ?: return null
        return value.takeIf { it > 0 }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
    }

    private fun readTraeDetailMaxTokens(entry: JSONObject, suffix: String): Int? {
        val raw = entry.optJSONArray("model_detail_list") ?: entry.optJSONArray("ModelDetailList") ?: return null
        val details = ArrayList<JSONObject>()
        for (i in 0 until raw.length()) raw.optJSONObject(i)?.let { details.add(it) }
        if (details.isEmpty()) return null
        val preferred = details.firstOrNull { traeString(it, "model_name").endsWith(suffix) }
        val chosen = preferred ?: details.first()
        val value = traeLong(chosen, "max_tokens", "MaxTokens") ?: return null
        return value.takeIf { it > 0 }?.coerceAtMost(Int.MAX_VALUE.toLong())?.toInt()
    }

    private fun parseTraeRate(entry: JSONObject): Pair<Double, Double?> {
        val raw = traeString(entry, "display_contact_config", "DisplayContactConfig")
        if (raw.isBlank()) return 1.0 to null
        val config = runCatching { JSONObject(raw) }.getOrNull() ?: return 1.0 to null
        var rate = 1.0
        val rateObj = config.optJSONObject("consumption_rate") ?: config.optJSONObject("ConsumptionRate")
        if (rateObj != null && traeBool(rateObj, "enable") != false) {
            val data = rateObj.optJSONObject("data") ?: rateObj.optJSONObject("Data")
            val value = data?.let { traeDouble(it, "rate") }
            if (value != null && value >= 0) rate = value
        }
        var original: Double? = null
        val discountObj = config.optJSONObject("activity_discount") ?: config.optJSONObject("ActivityDiscount")
        if (discountObj != null && traeBool(discountObj, "enable") != false) {
            val data = discountObj.optJSONObject("data") ?: discountObj.optJSONObject("Data")
            val current = data?.optJSONObject("current") ?: data?.optJSONObject("Current")
            if (current != null) {
                val type = traeString(current, "discount_type", "discountType").trim().lowercase()
                if (type.isNotEmpty() && type != "none") {
                    val before = traeDouble(current, "before_consumption_rate", "beforeConsumptionRate")
                    val after = traeDouble(current, "consumption_rate", "consumptionRate")
                    if (before != null && before > 0 && (after == null || before > after)) {
                        var endsAt = 0L
                        if (data != null) {
                            val keys = data.keys()
                            while (keys.hasNext()) {
                                val value = data.opt(keys.next())
                                if (value is JSONObject) {
                                    val end = traeLong(value, "end_at", "endAt")
                                    if (end != null && end > 0) {
                                        endsAt = end
                                        break
                                    }
                                }
                            }
                        }
                        if (endsAt == 0L || endsAt > System.currentTimeMillis() / 1000L) original = before
                    }
                }
            }
        }
        return rate to original
    }

    /** 上游 readStringField：接受字符串与有限数值，空字符串继续尝试下一个别名。 */
    private fun traeString(source: JSONObject, vararg keys: String): String {
        for (key in keys) {
            if (!source.has(key) || source.isNull(key)) continue
            when (val value = source.opt(key)) {
                is String -> if (value.isNotBlank()) return value
                is Number -> if (value.toDouble().isFinite()) return value.toString()
            }
        }
        return ""
    }

    private fun traeLong(source: JSONObject, vararg keys: String): Long? {
        for (key in keys) {
            if (!source.has(key) || source.isNull(key)) continue
            when (val value = source.opt(key)) {
                is Number -> if (value.toDouble().isFinite()) return value.toLong()
                is String -> value.trim().toLongOrNull()?.let { return it }
            }
        }
        return null
    }

    private fun traeDouble(source: JSONObject, vararg keys: String): Double? {
        for (key in keys) {
            if (!source.has(key) || source.isNull(key)) continue
            when (val value = source.opt(key)) {
                is Number -> if (value.toDouble().isFinite()) return value.toDouble()
                is String -> value.trim().toDoubleOrNull()?.takeIf { it.isFinite() }?.let { return it }
            }
        }
        return null
    }

    private fun traeBool(source: JSONObject, vararg keys: String): Boolean? {
        for (key in keys) {
            if (!source.has(key) || source.isNull(key)) continue
            when (val value = source.opt(key)) {
                is Boolean -> return value
                is Number -> return value.toInt() != 0
                is String -> when (value.trim().lowercase()) {
                    "true", "1" -> return true
                    "false", "0" -> return false
                }
            }
        }
        return null
    }

    suspend fun chat(
        account: Account,
        model: ModelInfo,
        request: ChatRequest,
        timeoutMs: Int = 120_000,
        onDelta: (ChatDelta) -> Unit,
        idleTimeoutMs: Int = timeoutMs,
    ): ChatResult {
        // 2026-12-23 起 llm_utils_chat 被端点级 403 access_rejected 拒绝；优先走官方 3.4.44 的 v5 通道。
        // 2026-12-29 起 v5/generate 也会对部分账号返回 403 + 4011 access_rejected [U002]（
        // magpie-community/plugins#2998、dsh-connect-trae#170）；此时回退官方 3.4.46 的
        // create_agent_task（TraeV3），并在 1 小时内让该账号优先走 v3。
        val preferV3 = TraeV3.isV3Preferred(account.id, model.modelId)
        var v3Tried = false
        // 已经向客户端交出过正文/推理/工具增量后，绝不能再回退到另一通道重复播放。
        var emitted = false
        val guardedDelta: (ChatDelta) -> Unit = { delta ->
            if (delta.content.isNotEmpty() || delta.reasoning.isNotEmpty() || delta.toolCallIndex >= 0) {
                emitted = true
            }
            onDelta(delta)
        }
        if (preferV3) {
            v3Tried = true
            val v3 = TraeV3.chat(account, model, request, timeoutMs, guardedDelta, idleTimeoutMs)
            if (v3 != null) {
                if (v3.ok) return v3
                // 已输出过内容后失败：原样返回，不再尝试其它版本，避免两段回答拼接在同一个流里。
                if (emitted) return v3
                // v3 对本次请求本身拒绝（如 4001 模型不支持、400 超长）：直接返回，别把请求再打一遍 v5。
                if (v3.statusCode != 401 && v3.statusCode != 429) return v3
                TraeV3.clearV3Preferred(account.id, model.modelId)
            }
        }
        val v5 = TraeV5.chat(account, model, request, timeoutMs, guardedDelta, idleTimeoutMs)
        if (v5 != null) {
            if (v5.ok) return v5
            if (emitted) return v5
            val rejected = v5.statusCode == 429 && (v5.error.contains("4011") || v5.error.contains("access_rejected"))
            if (rejected && !v3Tried) {
                val v3 = TraeV3.chat(account, model, request, timeoutMs, guardedDelta, idleTimeoutMs)
                if (v3 != null) {
                    if (v3.ok) {
                        TraeV3.markV3Preferred(account.id, model.modelId)
                        return v3
                    }
                    // v5 被端点拒绝且 v3 也失败：v3 的报错更贴近真实原因（如 4001 模型不支持、4011 账号级拒绝）。
                    // 已经输出过内容时无论如何都不再返回 v5，避免两段回答拼接。
                    if (emitted || v3.statusCode != 404) return v3
                }
            }
            return v5
        }
        if (!v3Tried) {
            val v3 = TraeV3.chat(account, model, request, timeoutMs, guardedDelta, idleTimeoutMs)
            if (v3 != null) return v3
        }
        return chatLegacy(account, model, request, timeoutMs, guardedDelta, idleTimeoutMs)
    }

    private suspend fun chatLegacy(
        account: Account,
        model: ModelInfo,
        request: ChatRequest,
        timeoutMs: Int = 120_000,
        onDelta: (ChatDelta) -> Unit,
        idleTimeoutMs: Int = timeoutMs,
    ): ChatResult {
        val started = System.currentTimeMillis()
        val body = buildChatBody(model, request)
        val text = StringBuilder()
        val reasoning = StringBuilder()
        val toolBuilders = LinkedHashMap<Int, ToolAccumulator>()
        var usage = TokenUsage()
        var finishReason = "stop"
        var errorMessage: String? = null
        var errorCode = ""
        var firstDeltaAt = 0L
        var sawEvent = false
        var sawDone = false
        var currentEvent = ""
        Http.withSse(
            "$AGENT_HOST/api/agent/v3/llm_utils_chat",
            chatHeaders(account, stream = true),
            body.toString(),
            15_000,
            readTimeoutMs = timeoutMs,
        ) { connection ->
            val watchdog = Http.IdleWatchdog(idleTimeoutMs.toLong().coerceAtLeast(10_000L)) {
                runCatching { connection.disconnect() }
            }
            try {
                watchdog.start()
                Http.readLines(watchdog.wrap(connection.inputStream)) { line ->
                    when {
                        line.startsWith("event:") -> currentEvent = line.removePrefix("event:").trim()
                        line.startsWith("data:") -> {
                            val data = line.removePrefix("data:").trim()
                            if (data.isNotEmpty()) {
                                sawEvent = true
                                val obj = runCatching { JSONObject(data) }.getOrNull()
                                if (obj != null) {
                                    when (currentEvent) {
                                        "output" -> {
                                            val response = obj.optString("response", "")
                                            val reasoningContent = obj.optString("reasoning_content", "")
                                            if (response.isNotEmpty()) {
                                                if (firstDeltaAt == 0L) firstDeltaAt = System.currentTimeMillis()
                                                text.append(response)
                                                onDelta(ChatDelta(content = response))
                                            }
                                            if (reasoningContent.isNotEmpty()) {
                                                if (firstDeltaAt == 0L) firstDeltaAt = System.currentTimeMillis()
                                                reasoning.append(reasoningContent)
                                                onDelta(ChatDelta(reasoning = reasoningContent))
                                            }
                                            obj.optJSONArray("tool_calls")?.let { calls ->
                                                for (i in 0 until calls.length()) {
                                                    val call = calls.optJSONObject(i) ?: continue
                                                    val index = call.optInt("index", i)
                                                    val acc = toolBuilders.getOrPut(index) { ToolAccumulator() }
                                                    val id = call.optString("id")
                                                    if (id.isNotEmpty()) acc.id = id
                                                    val fn = call.optJSONObject("function") ?: call.optJSONObject("function_call")
                                                    val name = fn?.optString("name").orEmpty()
                                                    if (name.isNotEmpty()) acc.name = name
                                                    val args = fn?.optString("arguments").orEmpty()
                                                    if (args.isNotEmpty()) {
                                                        if (firstDeltaAt == 0L) firstDeltaAt = System.currentTimeMillis()
                                                        acc.arguments.append(args)
                                                    }
                                                    onDelta(ChatDelta(toolCallIndex = index, toolCallId = id, toolCallName = name, toolArgumentsDelta = args))
                                                }
                                            }
                                        }
                                        "token_usage" -> {
                                            TraeUsage.parse(obj)?.let { usage = it }
                                        }
                                        "done" -> {
                                            sawDone = true
                                            finishReason = obj.optString("finish_reason", "stop").ifBlank { "stop" }
                                        }
                                        "error" -> {
                                            val code = obj.optInt("code", 0)
                                            val message = obj.optString("message").ifBlank { "TRAE 上游错误 code=$code" }
                                            errorCode = code.takeIf { it != 0 }?.toString().orEmpty()
                                            errorMessage = message
                                        }
                                    }
                                }
                            }
                            currentEvent = ""
                        }
                    }
                    // 收到 done 或 error 立即停读，不再等上游关闭 TCP。
                    !sawDone && errorMessage == null
                }
                if (watchdog.timedOut && !sawDone && errorMessage == null) {
                    throw java.net.SocketTimeoutException("TRAE SSE 空闲超过 ${idleTimeoutMs / 1000}s 未产出新数据")
                }
            } finally {
                watchdog.cancel()
            }
        }
        val calls = toolBuilders.toSortedMap().map { (_, acc) ->
            ChatToolCall(
                id = acc.id.ifBlank { "call_${acc.name.ifBlank { "tool" }}" },
                name = acc.name,
                arguments = acc.arguments.toString().ifBlank { "{}" },
            )
        }.filter { it.name.isNotBlank() }
        val now = System.currentTimeMillis()
        if (!sawEvent && errorMessage == null) errorMessage = "TRAE 上游返回空事件流"
        if (errorMessage == null && !sawDone) errorMessage = "TRAE 上游事件流提前结束"
        val outStatus = if (errorMessage == null) 200 else {
            OpenAiSseAccumulator.classifyUpstreamFailure(errorCode.ifBlank { null }, errorMessage.orEmpty(), 502)
        }
        return ChatResult(
            ok = errorMessage == null,
            text = text.toString(),
            reasoning = reasoning.toString(),
            toolCalls = calls,
            finishReason = if (calls.isNotEmpty() && finishReason == "stop") "tool_calls" else finishReason,
            usage = usage,
            error = errorMessage.orEmpty(),
            statusCode = outStatus,
            ttftMs = if (firstDeltaAt > 0) firstDeltaAt - started else 0L,
            durationMs = now - started,
            channel = account.channel,
            model = model.modelId,
            accountId = account.id,
        )
    }

    private data class ToolAccumulator(
        var id: String = "",
        var name: String = "",
        val arguments: StringBuilder = StringBuilder(),
    )

    /** 账号可用额度：POST /trae/api/v2/pay/ide_user_ent_usage，汇总各资源包剩余 credits。 */
    suspend fun fetchQuotaSnapshot(account: Account): QuotaSnapshot? {
        val result = runCatching {
            Http.postJson(
                "$UG_HOST/trae/api/v2/pay/ide_user_ent_usage",
                checkinHeaders(account, 0),
                "{\"require_usage\":true,\"req_source\":2}",
                30_000,
            )
        }.getOrNull() ?: return null
        if (result.code != 200) return null
        val root = runCatching { JSONObject(result.body) }.getOrNull() ?: return null
        val packs = root.optJSONArray("user_entitlement_pack_list") ?: return null
        if (packs.length() == 0) return null
        var total = 0.0
        for (i in 0 until packs.length()) {
            val entry = packs.optJSONObject(i) ?: continue
            val quota = entry.optJSONObject("entitlement_base_info")?.optJSONObject("quota") ?: continue
            val limit = quota.optDouble("credits_limit", 0.0).takeIf { it.isFinite() } ?: 0.0
            if (limit <= 0.0) continue
            val used = (entry.optJSONObject("usage")?.optDouble("credits_amount", 0.0)?.takeIf { it.isFinite() } ?: 0.0)
                .coerceAtLeast(0.0)
            total += (limit - used).coerceAtLeast(0.0)
        }
        return QuotaSnapshot(total, "credits", ChannelApi.formatQuota(total, "credits"))
    }

    private fun chatHeaders(account: Account, stream: Boolean, acceptJson: Boolean = false): Map<String, String> {
        val headers = mutableMapOf(
            "Content-Type" to "application/json",
            "Accept" to if (acceptJson || !stream) "application/json" else "text/event-stream",
            "User-Agent" to USER_AGENT,
            "Authorization" to "Cloud-IDE-JWT ${account.accessToken}",
            "X-Cloudide-Token" to account.accessToken,
            "X-Ide-Token" to account.accessToken,
            "X-Uid" to account.userId,
            "X-App-Id" to APP_ID,
            "X-App-Version" to "default",
            "X-Ide-Version" to IDE_VERSION,
            "X-Ide-Version-Code" to IDE_VERSION_CODE,
            "X-App-Version-Code" to IDE_VERSION_CODE,
            "X-Ide-Version-Type" to "stable",
            "X-Device-Type" to "macos",
            "X-OS-Version" to "macOS 15.7.4",
            "X-Device-Brand" to "Apple",
            "Request-Traffic-Type" to "prod",
        )
        if (account.machineId.isNotBlank()) headers["X-Machine-Id"] = account.machineId
        wireDeviceId(account).takeIf { it.isNotBlank() }?.let { headers["X-Device-Id"] = it }
        return headers
    }

    private fun buildChatBody(model: ModelInfo, request: ChatRequest): JSONObject {
        val body = JSONObject()
        val messages = JSONArray()
        request.messages.forEach { msg ->
            val obj = JSONObject()
            obj.put("role", msg.role)
            if (msg.role == "assistant") {
                obj.put("content", msg.content)
                if (msg.toolCalls.isNotEmpty()) {
                    val calls = JSONArray()
                    msg.toolCalls.forEach { call ->
                        if (call.name.isBlank()) return@forEach
                        calls.put(
                            JSONObject()
                                .put("id", call.id)
                                .put("type", "function")
                                .put(
                                    "function_call",
                                    JSONObject().put("name", call.name).put("arguments", call.arguments),
                                ),
                        )
                    }
                    if (calls.length() > 0) obj.put("tool_calls", calls)
                }
            } else if (msg.role == "tool") {
                obj.put("role", "tool")
                obj.put("tool_call_id", msg.toolCallId)
                obj.put("content", msg.content)
            } else {
                if (msg.rawContentJson != null) {
                    obj.put("content", JSONArray(msg.rawContentJson))
                } else {
                    val parts = JSONArray()
                    if (msg.content.isNotEmpty()) parts.put(JSONObject().put("type", "text").put("text", msg.content))
                    obj.put("content", parts)
                }
            }
            messages.put(obj)
        }
        val maxMode = model.maxMode
        val maxTokens = if (maxMode) {
            model.maxModeOutputTokens.takeIf { it > 0 } ?: MAX_COMPLETION_TOKENS
        } else {
            request.maxTokens?.coerceAtLeast(1) ?: model.maxOutputTokens.takeIf { it > 0 } ?: MAX_COMPLETION_TOKENS
        }
        val wireModel = model.configName.ifBlank { model.modelId }
        body.put("model", wireModel)
        body.put("config_name", wireModel)
        body.put("function", model.function.ifBlank { DEFAULT_FUNCTION })
        body.put("messages", messages)
        body.put("stream", true)
        body.put("max_tokens", maxTokens)
        request.temperature?.let { body.put("temperature", it) }
        if (request.stop.isNotEmpty()) body.put("stop", JSONArray(request.stop))
        val effort = request.reasoningEffort?.takeIf { it.isNotBlank() } ?: model.defaultEffort
        if (!effort.isNullOrBlank() && (model.reasoningEfforts.isEmpty() || model.reasoningEfforts.contains(effort))) {
            body.put("reasoning_effort", effort)
        }
        if (request.tools.isNotEmpty() && request.toolChoice != "none") {
            val tools = JSONArray()
            request.tools.forEach { tool ->
                tools.put(
                    JSONObject()
                        .put("type", "function")
                        .put(
                            "function",
                            JSONObject()
                                .put("name", tool.name)
                                .put("description", tool.description)
                                .put("parameters", tool.parametersJson),
                        ),
                )
            }
            body.put("tools", tools)
            request.toolChoice?.let { choice ->
                if (choice == "auto" || choice == "required") body.put("tool_choice", choice)
            }
        }
        if (maxMode) {
            body.put(
                "model_auto_selection",
                JSONObject()
                    .put("strategy", "max")
                    .put("fallback_to_advance_model", JSONObject.NULL)
                    .put("entitlement_id", JSONObject.NULL),
            )
            body.put("model_selection_strategy", "max")
            body.put("mode_type", 1)
            body.put("context_window_size", model.maxContextWindow.takeIf { it > 0 } ?: MAX_CONTEXT)
            body.put("prompt_max_tokens", PROMPT_MAX_TOKENS)
        }
        return body
    }

    private fun fallbackModels(channel: String): List<ModelInfo> = FALLBACK
        .filterNot { it.hidden }
        .map { m ->
            ModelInfo(
                channel = channel,
                modelId = m.id,
                displayName = m.name,
                contextWindow = 200000,
                maxOutputTokens = 0,
                supportsImages = false,
                multiplier = 1.0,
                function = DEFAULT_FUNCTION,
                configName = m.id,
                billingNote = AppRepository.FALLBACK_NOTE,
                fetchedAt = System.currentTimeMillis(),
            )
        }

    private data class FallbackModel(val id: String, val name: String, val hidden: Boolean = false)

    private val FALLBACK = listOf(
        FallbackModel("DeepSeek-V4-Flash-Official", "DeepSeek V4 Flash Official"),
        FallbackModel("Doubao-Seed-2.1-Pro", "Doubao Seed 2.1 Pro"),
        FallbackModel("seed-code-pro-0430", "Seed Code Pro 0430"),
        FallbackModel("Doubao-Seed-2.1-Turbo", "Doubao Seed 2.1 Turbo"),
        FallbackModel("Doubao-Seed-2.0-Code", "Doubao Seed 2.0 Code"),
        FallbackModel("glm-5.2", "GLM-5.2"),
        FallbackModel("glm-5-turbo", "GLM-5 Turbo"),
        FallbackModel("glm-5", "GLM-5"),
        FallbackModel("DeepSeek-V4-Pro", "DeepSeek V4 Pro"),
        FallbackModel("DeepSeek-V4-Flash", "DeepSeek V4 Flash"),
        FallbackModel("kimi-k3", "Kimi K3"),
        FallbackModel("kimi-k2.7-code", "Kimi K2.7 Code"),
        FallbackModel("kimi-k2.6", "Kimi K2.6"),
        FallbackModel("minimax-m3", "MiniMax M3"),
        FallbackModel("qwen-3.7-plus", "Qwen 3.7 Plus"),
        FallbackModel("sagitta", "Sagitta"),
        FallbackModel("aquila", "Aquila"),
        FallbackModel("custom_model_gemini", "Custom Gemini"),
        FallbackModel("custom_model_placeholder", "Custom Placeholder"),
        FallbackModel("custom_model_1M_text", "Custom 1M Text"),
        FallbackModel("custom_model_1M", "Custom 1M"),
        FallbackModel("custom_model_kimi", "Custom Kimi"),
        FallbackModel("custom_model_claude", "Custom Claude"),
        FallbackModel("custom_model_gpt-5", "Custom GPT-5"),
        FallbackModel("custom_model_no-fc", "Custom No-FC"),
        FallbackModel("custom_model_deepseek_chat", "Custom DeepSeek Chat"),
        FallbackModel("custom_model_deepseek_reasoner", "Custom DeepSeek Reasoner"),
        FallbackModel("custom_model_deepseek_v4", "Custom DeepSeek V4"),
        FallbackModel("browser_use_subagent", "Browser Use Subagent", true),
        FallbackModel("explore_sub_agent_v13", "Explore Sub Agent V13", true),
        FallbackModel("explore_sub_agent_v2", "Explore Sub Agent V2", true),
        FallbackModel("summary", "Summary", true),
    )

    private fun parseJsonParam(raw: String?): JSONObject? {
        if (raw.isNullOrBlank()) return null
        return runCatching { JSONObject(raw) }.getOrNull()
            ?: runCatching { JSONObject(Uri.decode(raw)) }.getOrNull()
    }

    private fun parseTime(value: Any?): Long = when (value) {
        null -> 0L
        is Number -> value.toLong().let { if (it > 1_000_000_000_000L) it else it * 1000L }
        is String -> value.trim().toLongOrNull()?.let { if (it > 1_000_000_000_000L) it else it * 1000L } ?: 0L
        else -> 0L
    }

    private fun firstString(obj: JSONObject, vararg keys: String): String {
        for (key in keys) {
            if (obj.has(key) && !obj.isNull(key)) {
                val value = obj.opt(key)
                if (value is String && value.isNotBlank()) return value
            }
        }
        return ""
    }

    private fun firstValue(obj: JSONObject, vararg keys: String): Any? {
        for (key in keys) if (obj.has(key) && !obj.isNull(key)) return obj.opt(key)
        return null
    }

    private fun firstLong(obj: JSONObject, vararg keys: String): Long {
        val value = firstValue(obj, *keys) ?: return 0L
        return when (value) {
            is Number -> value.toLong()
            is String -> value.toLongOrNull() ?: 0L
            else -> 0L
        }
    }

    private fun randomHex(length: Int): String {
        val bytes = ByteArray((length + 1) / 2)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }.take(length)
    }
}
