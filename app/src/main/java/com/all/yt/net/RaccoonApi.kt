package com.all.yt.net

import android.util.Base64
import com.all.yt.data.Account
import com.all.yt.data.AppRepository
import com.all.yt.data.Channel
import com.all.yt.data.ChatDelta
import com.all.yt.data.ChatRequest
import com.all.yt.data.ChatResult
import com.all.yt.data.CheckinResult
import com.all.yt.data.CheckinStatus
import com.all.yt.data.ModelInfo
import com.all.yt.data.QuotaSnapshot
import com.all.yt.data.jwtExpMs
import org.json.JSONArray
import org.json.JSONObject
import java.security.SecureRandom
import java.time.ZoneId
import java.time.ZonedDateTime
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

data class RaccoonQrPoll(
    val status: String,
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAt: Long = 0L,
)

data class RaccoonDailyClaim(
    val claimToken: String,
    val points: Double,
)

object RaccoonApi {
    const val HOST = "https://xiaohuanxiong.com"
    private const val AUTH_PREFIX = "/api/web/auth/v1"
    private const val LLM_PREFIX = "/api/web/llm/v2"
    private const val POINTS_PREFIX = "/api/web/points/v1"
    private const val DESKTOP_PREFIX = "/api/web/desktop/v1"
    private const val CLIENT_PLATFORM = "desktop-windows"
    private const val CLIENT_VERSION = "v1.0.35"
    private const val WEB_UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/142.0.0.0 Safari/537.36"
    private const val PRODUCT_UA = "Raccoon Work/1.0.35 (Windows)"
    private const val PHONE_KEY = "senseraccoon2023"

    fun generateQrCode(): String {
        val bytes = ByteArray(16)
        SecureRandom().nextBytes(bytes)
        return bytes.joinToString("") { "%02x".format(it) }
    }

    fun buildQrImageUrl(code: String): String =
        "$HOST/login/mp?code=$code&appname=${Http.encode("商汤小浣熊官网")}"

    suspend fun pollQr(code: String): RaccoonQrPoll {
        val result = Http.postJson(
            "$HOST$AUTH_PREFIX/login_with_qrcode_code",
            mapOf("Accept" to "application/json"),
            JSONObject().put("qrcode_code", code).toString(),
            60_000,
        )
        val envelope = parseEnvelope(result)
        if (envelope.code != 0) return RaccoonQrPoll("pending")
        val data = envelope.data ?: return RaccoonQrPoll("pending")
        val status = data.optString("status")
        return when (status) {
            "canceled" -> RaccoonQrPoll("canceled")
            "logging" -> RaccoonQrPoll("logging")
            "success" -> {
                val access = data.optString("access_token")
                if (access.isBlank()) RaccoonQrPoll("pending")
                else RaccoonQrPoll(
                    status = "success",
                    accessToken = access,
                    refreshToken = data.optString("refresh_token"),
                    expiresAt = jwtExpMs(access),
                )
            }
            else -> RaccoonQrPoll("pending")
        }
    }

    suspend fun sendSms(phone: String, captchaParam: String) {
        if (!Regex("^1[3-9]\\d{9}$").matches(phone.trim())) error("请输入有效的 11 位手机号")
        val body = JSONObject()
            .put("captcha_param", captchaParam)
            .put("nation_code", "86")
            .put("phone", encryptPhone(phone.trim()))
        val result = Http.postJson(
            "$HOST$AUTH_PREFIX/send_sms",
            mapOf("Accept" to "application/json"),
            body.toString(),
            60_000,
        )
        val envelope = parseEnvelope(result)
        if (envelope.code != 0) {
            if (envelope.code == 100006) error("图形验证码校验失败，请重新完成滑块验证")
            error(envelope.message.ifBlank { envelope.details }.ifBlank { "下发短信验证码失败" })
        }
    }

    suspend fun loginSms(phone: String, smsCode: String): Account {
        val body = JSONObject()
            .put("nation_code", "86")
            .put("phone", encryptPhone(phone.trim()))
            .put("sms_code", smsCode.trim())
        val result = Http.postJson(
            "$HOST$AUTH_PREFIX/login_with_sms",
            mapOf("Accept" to "application/json"),
            body.toString(),
            60_000,
        )
        val envelope = parseEnvelope(result)
        if (envelope.code != 0) {
            error(envelope.message.ifBlank { envelope.details }.ifBlank { "短信登录失败" })
        }
        val data = envelope.data ?: error("短信登录响应缺少 data")
        val access = data.optString("access_token")
        if (access.isBlank()) error("短信登录响应缺少 access_token")
        return Account(
            channel = Channel.RACCOON.id,
            accessToken = access,
            refreshToken = data.optString("refresh_token"),
            expiresAt = jwtExpMs(access),
            officeIdentity = data.optString("office_identity"),
            phone = phone.trim(),
        )
    }

    suspend fun refresh(account: Account): Account {
        if (account.refreshToken.isBlank()) throw ApiException(401, "", "缺少 refresh_token，请重新登录")
        val result = Http.postJson(
            "$HOST$AUTH_PREFIX/refresh",
            mapOf("Accept" to "application/json"),
            JSONObject().put("refresh_token", account.refreshToken).toString(),
            60_000,
        )
        val envelope = parseEnvelope(result)
        if (result.code == 401 || envelope.code == 200003) {
            throw ApiException(401, result.body, "Raccoon 登录态已过期，请重新登录")
        }
        if (envelope.code != 0) throw ApiException(result.code, result.body, envelope.message.ifBlank { "刷新失败" })
        val data = envelope.data ?: throw ApiException(result.code, result.body, "刷新响应缺少 data")
        val access = data.optString("access_token")
        if (access.isBlank()) throw ApiException(result.code, result.body, "刷新响应缺少 access_token")
        val refresh = data.optString("refresh_token").ifBlank { account.refreshToken }
        return account.copy(
            accessToken = access,
            refreshToken = refresh,
            expiresAt = jwtExpMs(access),
            needsRelogin = false,
        )
    }

    suspend fun fetchUserInfo(account: Account): Account {
        val result = runCatching {
            Http.get("$HOST$AUTH_PREFIX/user_info", authHeaders(account))
        }.getOrNull() ?: return account
        if (result.code !in 200..299) return account
        val envelope = parseEnvelope(result)
        if (envelope.code != 0) return account
        val data = envelope.data ?: return account
        return account.copy(
            userId = data.optString("id").ifBlank { account.userId },
            nickname = data.optString("name").ifBlank { account.nickname },
            officeIdentity = data.optString("office_identity").ifBlank { account.officeIdentity },
            phone = data.optString("phone").ifBlank { account.phone },
            email = data.optString("email").ifBlank { account.email },
        )
    }

    suspend fun fetchModels(account: Account, includeFallback: Boolean): List<ModelInfo> {
        val online = runCatching {
            val result = Http.get("$HOST$LLM_PREFIX/model_catalog", authHeaders(account), 20_000)
            if (result.code !in 200..299) emptyList()
            else parseModels(JSONObject(result.body))
        }.getOrDefault(emptyList())
        if (online.isNotEmpty()) return online
        return if (includeFallback) fallbackModels() else emptyList()
    }

    private fun parseModels(root: JSONObject): List<ModelInfo> {
        if (root.optInt("code", -1) != 0) return emptyList()
        val data = root.optJSONObject("data") ?: return emptyList()
        val categories = data.optJSONArray("categories") ?: return emptyList()
        val result = LinkedHashMap<String, ModelInfo>()
        for (i in 0 until categories.length()) {
            val category = categories.optJSONObject(i) ?: continue
            if (category.optString("type") != "chat") continue
            val models = category.optJSONArray("models") ?: continue
            for (j in 0 until models.length()) {
                val model = models.optJSONObject(j) ?: continue
                if (model.has("visible") && !model.optBoolean("visible", true)) continue
                val id = model.optString("name").trim()
                if (id.isBlank() || result.containsKey(id)) continue
                val description = model.optString("description").trim().ifBlank { id }
                val effective = model.optDouble("billing_effective_multiplier", 1.0).takeIf { it.isFinite() && it >= 0 } ?: 1.0
                val base = model.optDouble("billing_multiplier", effective).takeIf { it.isFinite() && it >= 0 } ?: effective
                val params = model.optJSONObject("params")
                val context = params?.optInt("context_window", 0)?.takeIf { it > 0 }
                    ?: model.optInt("context_window", 0).takeIf { it > 0 } ?: 0
                val maxTokens = params?.optInt("max_tokens", 0)?.takeIf { it > 0 } ?: 0
                val tags = model.optJSONArray("tags")?.let { arr ->
                    (0 until arr.length()).map { arr.optString(it).lowercase() }
                }.orEmpty()
                val vision = tags.any { it == "vision" || it == "image" || it == "image-understanding" } ||
                    id == "sn-deepseek-v4-1-flash" || id == "sn-glm-5-3-flash"
                result[id] = ModelInfo(
                    channel = Channel.RACCOON.id,
                    modelId = id,
                    displayName = description,
                    contextWindow = context,
                    maxOutputTokens = maxTokens,
                    supportsImages = vision,
                    multiplier = effective,
                    originalMultiplier = if (base > effective + 0.0001) base else null,
                    billingNote = model.optString("billing_status_note"),
                    fetchedAt = System.currentTimeMillis(),
                )
            }
        }
        return result.values.toList()
    }

    suspend fun chat(
        account: Account,
        model: ModelInfo,
        request: ChatRequest,
        timeoutMs: Int = 120_000,
        onDelta: (ChatDelta) -> Unit,
        idleTimeoutMs: Int = timeoutMs,
    ): ChatResult {
        val started = System.currentTimeMillis()
        val headers = mutableMapOf(
            "Accept" to "text/event-stream",
            "Content-Type" to "application/json",
            "Authorization" to "Bearer ${account.accessToken}",
            "X-Org-Code" to account.officeIdentity,
            "X-Raccoon-Language" to "zh",
            "X-Client-Platform" to CLIENT_PLATFORM,
            "User-Agent" to PRODUCT_UA,
        )
        val body = buildChatBody(model, request)
        val accumulator = OpenAiSseAccumulator(onDelta)
        try {
            Http.withSse(
                "$HOST$LLM_PREFIX/chat/completions",
                headers,
                body.toString(),
                15_000,
                readTimeoutMs = timeoutMs,
            ) { connection ->
                val watchdog = Http.IdleWatchdog(idleTimeoutMs.toLong().coerceAtLeast(10_000L)) {
                    runCatching { connection.disconnect() }
                }
                try {
                    watchdog.start()
                    SseReader.read(watchdog.wrap(connection.inputStream)) { frame ->
                        accumulator.feed(frame)
                        !accumulator.isTerminal
                    }
                    if (watchdog.timedOut && !accumulator.isTerminal && accumulator.errorMessage == null) {
                        throw java.net.SocketTimeoutException("Raccoon SSE 空闲超过 ${idleTimeoutMs / 1000}s 未产出新数据")
                    }
                } finally {
                    watchdog.cancel()
                }
            }
        } catch (e: ApiException) {
            val root = runCatching { JSONObject(e.responseBody) }.getOrNull()
            val errObj = root?.optJSONObject("error")
            val bizCode = (errObj?.opt("code") ?: root?.opt("code"))?.toString()
            val msg = errObj?.optString("message")?.takeIf { it.isNotBlank() }
                ?: root?.optString("message")?.ifBlank { root.optString("msg") }
                ?: e.responseBody
            val classified = if (
                bizCode == "402" || Regex("积分不足|余额不足|insufficient[_\\s]+(points|balance|credits)", RegexOption.IGNORE_CASE).containsMatchIn(msg)
            ) 402 else OpenAiSseAccumulator.classifyUpstreamFailure(bizCode, msg, e.statusCode)
            if (classified != e.statusCode) {
                throw ApiException(classified, e.responseBody, msg.take(300).ifBlank { e.message.orEmpty() }, e.retryAfterMs)
            }
            throw e
        }
        val result = accumulator.result(started, account.channel, model.modelId, account.id)
        if (!accumulator.sawAnyFrame) return result.copy(ok = false, error = "Raccoon 上游返回空响应", statusCode = 502)
        return result
    }

    suspend fun checkinStatus(account: Account): CheckinStatus {
        val web = webHeaders(account)
        // Trigger the web activity chain first; the daily claim state is served from setting_info.
        listOf(
            "$HOST$AUTH_PREFIX/user_info",
            "$HOST/api/web/office/v3/online_activities",
            "$HOST/api/web/office/v3/setting_info",
            "$HOST/api/web/office/v3/projects",
        ).forEach { url ->
            runCatching { Http.get(url, web, 60_000) }
        }
        val setting = runCatching { Http.get("$HOST/api/web/office/v3/setting_info", web, 60_000) }.getOrNull()
        val settingData = setting?.let { runCatching { JSONObject(it.body) }.getOrNull() }?.optJSONObject("data")
        val claim = settingData?.optJSONObject("daily_point_claim")
        if (claim != null) {
            val status = claim.optString("status")
            val enabled = claim.optBoolean("enabled", true)
            return CheckinStatus(
                active = enabled,
                todayCheckedIn = status == "claimed",
                dailyCredit = claim.optDouble("points", 300.0),
                claimable = enabled && status == "claimable",
                needsCaptcha = enabled && status == "claimable",
                message = when (status) {
                    "claimed" -> "今日 300 积分已领取"
                    "claimable" -> "今日 300 积分可领取（需要滑块验证）"
                    else -> if (enabled) "今日暂不可领取" else "活动未开启"
                },
            )
        }
        // Fallback: scan today's bills for daily_grant; without a successful bill response the state is unknown.
        val today = ZonedDateTime.now(ZoneId.of("Asia/Shanghai")).toLocalDate()
        var claimed = false
        var points = 0.0
        var billPagesOk = 0
        for (offset in listOf(0, 100, 200, 300)) {
            val res = runCatching {
                Http.get("$HOST$POINTS_PREFIX/bills?paging.limit=100&paging.offset=$offset", authHeaders(account), 60_000)
            }.getOrNull() ?: break
            if (res.code !in 200..299) break
            val root = runCatching { JSONObject(res.body) }.getOrNull() ?: break
            val list = root.optJSONObject("data")?.optJSONArray("items")
                ?: root.optJSONArray("data") ?: break
            billPagesOk++
            var found = false
            for (i in 0 until list.length()) {
                val item = list.optJSONObject(i) ?: continue
                if (item.optString("biz_type") != "daily_grant") continue
                val created = item.optString("created_at")
                val date = runCatching { ZonedDateTime.parse(created).withZoneSameInstant(ZoneId.of("Asia/Shanghai")).toLocalDate() }.getOrNull()
                if (date == today) {
                    claimed = true
                    points = item.optDouble("points", 300.0)
                    found = true
                    break
                }
            }
            if (found) break
        }
        if (!claimed && billPagesOk == 0) {
            throw ApiException(0, "", "Raccoon 签到状态查询失败（设置与账单均不可用）")
        }
        if (!claimed && billPagesOk > 0) {
            // 账单只能证明“已领取”；没有权威的 claimable 状态时不宣称可领取。
            return CheckinStatus(
                active = true,
                todayCheckedIn = false,
                dailyCredit = 300.0,
                claimable = false,
                needsCaptcha = false,
                message = "签到状态未知，请稍后重试",
            )
        }
        return CheckinStatus(
            active = true,
            todayCheckedIn = true,
            dailyCredit = if (points > 0) points else 300.0,
            claimable = false,
            needsCaptcha = false,
            message = "今日 300 积分已领取",
        )
    }

    suspend fun checkin(account: Account, knownStatus: CheckinStatus? = null): CheckinResult {
        // Raccoon 的状态查询要打一串 web 活动接口，代价最高；调用方已经查过就复用。
        val status = knownStatus ?: checkinStatus(account)
        return when {
            status.todayCheckedIn -> CheckinResult(true, alreadyCheckedIn = true, credit = 0.0, message = "今日 300 积分已领取")
            status.needsCaptcha -> CheckinResult(
                false,
                message = status.message.ifBlank { "Raccoon 每日 300 积分需要在网关页完成滑块验证后领取" },
                needsCaptcha = true,
            )
            else -> CheckinResult(false, message = status.message.ifBlank { "今日暂不可领取" })
        }
    }

    suspend fun prepareDailyClaim(account: Account): RaccoonDailyClaim {
        val result = Http.postJson(
            "$HOST/api/web/points/v2/daily-claim/prepare",
            authHeaders(account) + mapOf(
                "X-Client-Platform" to CLIENT_PLATFORM,
                "X-Client-Version" to CLIENT_VERSION,
            ),
            "{}",
            60_000,
        )
        val envelope = parseEnvelope(result)
        if (envelope.code != 0) error(envelope.message.ifBlank { envelope.details }.ifBlank { "准备领取失败" })
        val data = envelope.data ?: error("准备领取响应缺少 data")
        val token = data.optString("claim_token")
        if (token.isBlank()) error("准备领取响应缺少 claim_token")
        return RaccoonDailyClaim(token, data.optDouble("points", 300.0))
    }

    suspend fun claimDaily(account: Account, claimToken: String, captchaParam: String, preparedPoints: Double): CheckinResult {
        val body = JSONObject()
            .put("claim_token", claimToken)
            .put("captcha_param", captchaParam)
        val result = Http.postJson(
            "$HOST/api/web/points/v2/daily-claim",
            authHeaders(account) + mapOf(
                "X-Client-Platform" to CLIENT_PLATFORM,
                "X-Client-Version" to CLIENT_VERSION,
            ),
            body.toString(),
            60_000,
        )
        val envelope = parseEnvelope(result)
        if (envelope.code == 1000204) {
            return CheckinResult(true, alreadyCheckedIn = true, credit = preparedPoints, message = "今日已领取")
        }
        if (envelope.code != 0) {
            return CheckinResult(false, message = envelope.message.ifBlank { envelope.details }.ifBlank { "领取失败 code=${envelope.code}" })
        }
        val data = envelope.data ?: return CheckinResult(false, message = "领取响应缺少 data")
        val claimed = data.optString("status") == "claimed"
        val granted = data.optDouble("granted_points", preparedPoints).takeIf { it > 0 } ?: preparedPoints
        return CheckinResult(
            ok = claimed,
            credit = if (claimed) granted else 0.0,
            message = if (claimed) "已领取 ${granted.toInt()} 积分" else "领取状态未确认",
        )
    }

    suspend fun grantDesktopLogin(account: Account): CheckinResult {
        val result = Http.request(
            "POST",
            "$HOST$DESKTOP_PREFIX/login/points/grant",
            authHeaders(account) + mapOf(
                "X-Client-Platform" to CLIENT_PLATFORM,
                "X-Client-Version" to CLIENT_VERSION,
            ),
            "",
            15_000,
            60_000,
        )
        val envelope = parseEnvelope(result)
        if (envelope.code != 0) {
            return CheckinResult(false, message = envelope.message.ifBlank { "领取一次性奖励失败" })
        }
        val data = envelope.data ?: return CheckinResult(false, message = "响应缺少 data")
        if (!data.has("granted") || data.isNull("granted")) {
            return CheckinResult(false, message = "响应缺少 granted 字段")
        }
        val granted = data.optBoolean("granted", false)
        val points = data.optJSONObject("popup")?.optDouble("points", 3000.0) ?: 3000.0
        return if (granted) CheckinResult(true, credit = points, message = "已领取一次性奖励 ${points.toInt()} 积分")
        else CheckinResult(true, alreadyCheckedIn = true, message = "一次性奖励已领取过")
    }

    private fun buildChatBody(model: ModelInfo, request: ChatRequest): JSONObject {
        val messages = JSONArray()
        request.messages.forEach { msg ->
            val obj = JSONObject()
            obj.put("role", msg.role)
            if (msg.rawContentJson != null) {
                obj.put("content", JSONArray(msg.rawContentJson))
            } else if (msg.role == "assistant" && msg.content.isEmpty() && msg.toolCalls.isNotEmpty()) {
                obj.put("content", JSONObject.NULL)
            } else {
                obj.put("content", msg.content)
            }
            if (msg.reasoningContent.isNotBlank()) obj.put("reasoning_content", msg.reasoningContent)
            if (msg.toolCalls.isNotEmpty()) {
                val calls = JSONArray()
                msg.toolCalls.forEach { call ->
                    calls.put(
                        JSONObject()
                            .put("id", call.id)
                            .put("type", "function")
                            .put("function", JSONObject().put("name", call.name).put("arguments", call.arguments)),
                    )
                }
                obj.put("tool_calls", calls)
            }
            if (msg.toolCallId.isNotBlank()) obj.put("tool_call_id", msg.toolCallId)
            messages.put(obj)
        }
        val body = JSONObject()
        body.put("model", model.modelId)
        body.put("messages", messages)
        body.put("stream", true)
        request.maxTokens?.let { body.put("max_tokens", it) }
        request.temperature?.let { body.put("temperature", it) }
        request.topP?.let { body.put("top_p", it) }
        if (request.stop.isNotEmpty()) body.put("stop", JSONArray(request.stop))
        if (request.toolChoice != "none" && request.tools.isNotEmpty()) {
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
                                .put("parameters", runCatching { JSONObject(tool.parametersJson) }.getOrElse { JSONObject("{\"type\":\"object\",\"properties\":{}}") }),
                        ),
                )
            }
            body.put("tools", tools)
            request.toolChoice?.takeIf { it == "auto" || it == "required" }?.let { body.put("tool_choice", it) }
            request.parallelToolCalls?.let { body.put("parallel_tool_calls", it) }
        }
        val effort = request.reasoningEffort?.takeIf { it.isNotBlank() }
        if (effort != null) {
            val type = if (effort.equals("off", true) || effort.equals("none", true) || effort.equals("disabled", true)) "disabled" else "enabled"
            body.put("extra_body", JSONObject().put("thinking", JSONObject().put("type", type)))
        }
        return body
    }

    /** 账号可用额度：GET /api/web/points/v1/balance -> data.available_points。 */
    suspend fun fetchQuotaSnapshot(account: Account): QuotaSnapshot? {
        val res = runCatching { Http.get("$HOST$POINTS_PREFIX/balance", authHeaders(account), 30_000) }.getOrNull() ?: return null
        if (res.code != 200) return null
        val root = runCatching { JSONObject(res.body) }.getOrNull() ?: return null
        if (root.optInt("code", 0) != 0) return null
        val data = root.optJSONObject("data") ?: return null
        val value = when (val raw = data.opt("available_points")) {
            null -> -1.0
            is Number -> raw.toDouble()
            is String -> raw.toDoubleOrNull() ?: -1.0
            else -> -1.0
        }
        if (!value.isFinite() || value < 0.0) return null
        return QuotaSnapshot(value, "credits", ChannelApi.formatQuota(value, "积分"))
    }

    private fun authHeaders(account: Account): Map<String, String> = mutableMapOf(
        "Accept" to "application/json",
        "Content-Type" to "application/json",
        "Authorization" to "Bearer ${account.accessToken}",
        "X-Raccoon-Language" to "zh",
    ).apply {
        if (account.officeIdentity.isNotBlank()) put("X-Org-Code", account.officeIdentity)
    }

    private fun webHeaders(account: Account): Map<String, String> = mutableMapOf(
        "Accept" to "application/json",
        "Content-Type" to "application/json",
        "Authorization" to "Bearer ${account.accessToken}",
        "X-Raccoon-Language" to "zh",
        "Origin" to HOST,
        "Referer" to "$HOST/work/home",
        "User-Agent" to WEB_UA,
    ).apply {
        if (account.officeIdentity.isNotBlank()) put("X-Org-Code", account.officeIdentity)
    }

    private fun encryptPhone(phone: String): String {
        val key = SecretKeySpec(PHONE_KEY.toByteArray(Charsets.UTF_8), "AES")
        val iv = ByteArray(16)
        SecureRandom().nextBytes(iv)
        val cipher = Cipher.getInstance("AES/CFB/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, IvParameterSpec(iv))
        val ciphertext = cipher.doFinal(phone.toByteArray(Charsets.UTF_8))
        return Base64.encodeToString(iv + ciphertext, Base64.NO_WRAP)
    }

    private data class Envelope(val code: Int, val message: String, val details: String, val data: JSONObject?)

    private fun parseEnvelope(result: HttpResult): Envelope {
        val httpOk = result.code in 200..299
        val root = runCatching { JSONObject(result.body) }.getOrNull()
            ?: return Envelope(if (httpOk) -1 else result.code, "", "", null)
        var code = if (root.has("code")) root.optInt("code", -1) else if (httpOk) 0 else result.code
        if (!httpOk && code == 0) code = result.code
        val data = root.optJSONObject("data")
        return Envelope(code, root.optString("message"), root.optString("details"), data)
    }

    private fun fallbackModels(): List<ModelInfo> = FALLBACK.map { m ->
        ModelInfo(
            channel = Channel.RACCOON.id,
            modelId = m.id,
            displayName = m.name,
            contextWindow = m.context,
            maxOutputTokens = m.maxTokens,
            supportsImages = true,
            multiplier = m.rate,
            originalMultiplier = m.originalRate,
            billingNote = AppRepository.FALLBACK_NOTE,
            fetchedAt = System.currentTimeMillis(),
        )
    }

    private data class FallbackModel(
        val id: String,
        val name: String,
        val context: Int,
        val maxTokens: Int,
        val rate: Double,
        val originalRate: Double? = null,
    )

    private val FALLBACK = listOf(
        FallbackModel("sn-sensenova-6-8-flash", "SenseNova-6.8-Flash · 免费", 256000, 63999, 0.0),
        FallbackModel("sn-sensenova-6-8-flash-lite", "SenseNova-6.8-Flash-Lite · 免费", 256000, 63999, 0.0),
        FallbackModel("sn-glm-5-3", "GLM-5-3 · x0.75", 1000000, 100000, 0.75),
        FallbackModel("sn-kimi-k3", "Kimi-K3 · x1", 1000000, 100000, 1.0),
        FallbackModel("sn-glm-5-3-flash", "GLM-5-3-Flash · x0.2→x0.1", 1000000, 100000, 0.1, 0.2),
        FallbackModel("sn-deepseek-v4-1-flash", "DeepSeek-V4.1-Flash · x0.25", 1000000, 100000, 0.25),
    )
}
