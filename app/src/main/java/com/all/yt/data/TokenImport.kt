package com.all.yt.data

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.time.Instant
import java.time.OffsetDateTime

/**
 * 粘贴内容的自动识别结果。
 *
 * 支持的输入形态（按优先级）：
 *  1. 上游凭据 JSON：`{"access_token":"...","refresh_token":"...", ...}`（含 camelCase / 嵌套 data、token 等字段）
 *  2. `access_token=...&refresh_token=...` 查询串
 *  3. 逐行 `access_token: ...` / `refresh_token: ...`（或 `=`）
 *  4. 两个 JWT / 两个长 token 以空白或逗号分隔（按 JWT payload 的 typ=Offline 识别 refresh）
 *  5. 单个 JWT（或单个 ≥16 位不透明 token）视为 access_token
 */
data class ParsedToken(
    val accessToken: String = "",
    val refreshToken: String = "",
    val expiresAt: Long = 0L,
    val refreshExpiresAt: Long = 0L,
    val domain: String = "",
    val userId: String = "",
    val nickname: String = "",
    val email: String = "",
    val phone: String = "",
    val enterpriseId: String = "",
    val deviceId: String = "",
    val machineId: String = "",
    val officeIdentity: String = "",
) {
    val importable: Boolean get() = accessToken.isNotBlank()

    val summary: String
        get() = when {
            accessToken.isBlank() && refreshToken.isBlank() -> "未识别到 Token"
            accessToken.isBlank() -> "已识别 refresh_token，缺少 access_token"
            refreshToken.isBlank() -> "已识别 access_token（未含 refresh_token）"
            else -> "已识别 access_token + refresh_token"
        }
}

object TokenImport {
    private val jwtRegex = Regex("[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{10,}\\.[A-Za-z0-9_-]{6,}")

    fun parse(raw: String): ParsedToken? {
        val text = raw.trim().trim('\uFEFF').trim()
        if (text.isEmpty()) return null

        if (text.startsWith("{") || text.startsWith("[")) {
            parseJson(text)?.let { return it }
        }
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start >= 0 && end > start) {
            parseJson(text.substring(start, end + 1))?.let { return it }
        }

        val multiLine = text.contains('\n') || text.contains('\r')
        if (multiLine) parseKeyValues(text)?.let { return it }
        parseQueryString(text)?.let { return it }
        if (!multiLine) parseKeyValues(text)?.let { return it }
        return parseRawTokens(text)
    }

    // ---- JSON ----

    private fun parseJson(text: String): ParsedToken? {
        val direct = runCatching { JSONObject(text) }.getOrNull()
        if (direct != null) return fromJsonObject(direct, 0)
        val arr = runCatching { JSONArray(text) }.getOrNull() ?: return null
        var fallback: ParsedToken? = null
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val parsed = fromJsonObject(obj, 0) ?: continue
            if (parsed.accessToken.isNotBlank()) return parsed
            if (fallback == null) fallback = parsed
        }
        return fallback
    }

    private fun fromJsonObject(obj: JSONObject, depth: Int): ParsedToken? {
        if (depth > 4) return null
        val map = HashMap<String, Any?>()
        val keys = obj.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            if (obj.isNull(key)) continue
            map[normalize(key)] = obj.opt(key)
        }
        var merged = fromNormalizedMap(map)
        val visited = HashSet<String>()
        for (key in NESTED_KEYS) {
            val nested = obj.optJSONObject(key) ?: continue
            visited.add(key)
            merged = mergeTokens(merged, fromJsonObject(nested, depth + 1))
        }
        val iterator = obj.keys()
        while (iterator.hasNext()) {
            val key = iterator.next()
            if (!visited.add(key)) continue
            val nested = obj.optJSONObject(key) ?: continue
            merged = mergeTokens(merged, fromJsonObject(nested, depth + 1))
        }
        return merged
    }

    private fun mergeTokens(primary: ParsedToken?, fallback: ParsedToken?): ParsedToken? {
        if (primary == null) return fallback
        if (fallback == null) return primary
        return primary.copy(
            accessToken = primary.accessToken.ifBlank { fallback.accessToken },
            refreshToken = primary.refreshToken.ifBlank { fallback.refreshToken },
            expiresAt = primary.expiresAt.takeIf { it > 0L } ?: fallback.expiresAt,
            refreshExpiresAt = primary.refreshExpiresAt.takeIf { it > 0L } ?: fallback.refreshExpiresAt,
            domain = primary.domain.ifBlank { fallback.domain },
            userId = primary.userId.ifBlank { fallback.userId },
            nickname = primary.nickname.ifBlank { fallback.nickname },
            email = primary.email.ifBlank { fallback.email },
            phone = primary.phone.ifBlank { fallback.phone },
            enterpriseId = primary.enterpriseId.ifBlank { fallback.enterpriseId },
            deviceId = primary.deviceId.ifBlank { fallback.deviceId },
            machineId = primary.machineId.ifBlank { fallback.machineId },
            officeIdentity = primary.officeIdentity.ifBlank { fallback.officeIdentity },
        )
    }

    // ---- key: value 行 ----

    private fun parseKeyValues(text: String): ParsedToken? {
        val map = HashMap<String, Any?>()
        for (line in text.lines()) {
            val trimmed = line.trim().trimEnd(',').trim()
            if (trimmed.isEmpty()) continue
            val idx = trimmed.indexOfFirst { it == ':' || it == '=' }
            if (idx <= 0) continue
            val key = trimmed.substring(0, idx).trim().trim('"', '\'')
            val value = trimmed.substring(idx + 1).trim().trimEnd(',').trim().trim('"', '\'')
            if (key.isNotBlank() && value.isNotBlank()) map[normalize(key)] = value
        }
        if (map.isEmpty()) return null
        return fromNormalizedMap(map)
    }

    // ---- 查询串 ----

    private fun parseQueryString(text: String): ParsedToken? {
        if ('=' !in text) return null
        val query = text.substringAfter('?', text).trim().trimStart('?').substringBefore('#')
        val map = HashMap<String, Any?>()
        for (part in query.split('&')) {
            val idx = part.indexOf('=')
            if (idx <= 0) continue
            val key = normalize(part.substring(0, idx))
            val value = runCatching { URLDecoder.decode(part.substring(idx + 1), "UTF-8") }.getOrDefault(part.substring(idx + 1))
            map[key] = value
        }
        if (map.keys.none { it in ACCESS_KEYS || it in REFRESH_KEYS }) return null
        return fromNormalizedMap(map)
    }

    // ---- 裸 token 串 ----

    private fun parseRawTokens(text: String): ParsedToken? {
        val jwts = jwtRegex.findAll(text).map { it.value }.toList()
        if (jwts.isNotEmpty()) {
            val refreshJwt = jwts.firstOrNull { isRefreshJwt(it) }
            val accessJwt = jwts.firstOrNull { !isRefreshJwt(it) }
            val refresh = refreshJwt ?: if (accessJwt != null && jwts.size >= 2) jwts.firstOrNull { it != accessJwt }.orEmpty() else ""
            val access = accessJwt ?: ""
            val payload = if (access.isNotBlank()) parseJwtPayload(access) else null
            return ParsedToken(
                accessToken = access,
                refreshToken = refresh,
                expiresAt = if (access.isNotBlank()) jwtExpMs(access) else 0L,
                refreshExpiresAt = if (refresh.isNotBlank()) jwtExpMs(refresh) else 0L,
                userId = if (access.isNotBlank()) jwtSub(access) else "",
                nickname = payload?.optString("name").orEmpty()
                    .ifBlank { payload?.optString("preferred_username").orEmpty() },
                email = payload?.optString("email").orEmpty(),
                phone = payload?.optString("phone_number").orEmpty(),
            )
        }
        val parts = text.split(Regex("[\\s,;]+")).map { it.trim() }.filter { it.length >= 16 && !it.contains(' ') }
        if (parts.isEmpty()) return null
        val access = parts[0]
        val refresh = if (parts.size >= 2) parts[1] else ""
        return ParsedToken(
            accessToken = access,
            refreshToken = refresh,
            expiresAt = if (looksLikeJwt(access)) jwtExpMs(access) else 0L,
            refreshExpiresAt = if (refresh.isNotBlank() && looksLikeJwt(refresh)) jwtExpMs(refresh) else 0L,
            userId = if (looksLikeJwt(access)) jwtSub(access) else "",
        )
    }

    private fun isRefreshJwt(jwt: String): Boolean {
        val payload = parseJwtPayload(jwt) ?: return false
        val typ = payload.optString("typ").lowercase()
        if (typ == "offline" || typ == "refresh") return true
        if (typ == "bearer") return false
        return payload.optString("scope").split(' ').any { it == "offline_access" }
    }

    // ---- 公共字段映射 ----

    private fun fromNormalizedMap(map: Map<String, Any?>): ParsedToken? {
        val access = pickString(map, ACCESS_KEYS)
        val refresh = pickString(map, REFRESH_KEYS)
        if (access.isBlank() && refresh.isBlank()) return null
        val expires = parseTimeValue(pickValue(map, EXPIRES_KEYS))
        val refreshExpires = parseTimeValue(pickValue(map, REFRESH_EXPIRES_KEYS))
        val jwtClaims = if (looksLikeJwt(access)) parseJwtPayload(access) else null
        val claimName = jwtClaims?.optString("name").orEmpty().ifBlank {
            val given = jwtClaims?.optString("given_name").orEmpty()
            val family = jwtClaims?.optString("family_name").orEmpty()
            listOf(given, family).filter { it.isNotBlank() }.joinToString(" ")
        }.ifBlank { jwtClaims?.optString("preferred_username").orEmpty() }
        return ParsedToken(
            accessToken = access,
            refreshToken = refresh,
            expiresAt = expires.takeIf { it > 0 } ?: if (looksLikeJwt(access)) jwtExpMs(access) else 0L,
            refreshExpiresAt = refreshExpires.takeIf { it > 0 } ?: if (looksLikeJwt(refresh)) jwtExpMs(refresh) else 0L,
            domain = pickString(map, DOMAIN_KEYS),
            userId = pickString(map, USER_ID_KEYS).ifBlank { if (looksLikeJwt(access)) jwtSub(access) else "" },
            nickname = pickString(map, NICKNAME_KEYS).ifBlank { claimName },
            email = pickString(map, EMAIL_KEYS).ifBlank { jwtClaims?.optString("email").orEmpty() },
            phone = pickString(map, PHONE_KEYS).ifBlank { jwtClaims?.optString("phone_number").orEmpty() },
            enterpriseId = pickString(map, ENTERPRISE_KEYS),
            deviceId = pickString(map, DEVICE_ID_KEYS),
            machineId = pickString(map, MACHINE_ID_KEYS),
            officeIdentity = pickString(map, OFFICE_IDENTITY_KEYS),
        )
    }

    private fun pickValue(map: Map<String, Any?>, keys: List<String>): Any? {
        for (key in keys) {
            val value = map[key] ?: continue
            if (value == JSONObject.NULL) continue
            return value
        }
        return null
    }

    private fun pickString(map: Map<String, Any?>, keys: List<String>): String {
        for (key in keys) {
            val value = map[key] ?: continue
            if (value == JSONObject.NULL) continue
            val text = when (value) {
                is String -> value
                is Number, is Boolean -> value.toString()
                else -> continue
            }.trim()
            if (text.isNotEmpty() && text != "null") return text
        }
        return ""
    }

    private fun parseTimeValue(value: Any?): Long {
        return when (value) {
            is Number -> {
                val l = value.toLong()
                if (l <= 0L) 0L else if (l > 100_000_000_000L) l else l * 1000L
            }
            is String -> {
                val t = value.trim()
                if (t.isEmpty()) return 0L
                t.toLongOrNull()?.let { l ->
                    return if (l <= 0L) 0L else if (l > 100_000_000_000L) l else l * 1000L
                }
                runCatching { Instant.parse(t).toEpochMilli() }.getOrNull()
                    ?: runCatching { OffsetDateTime.parse(t).toInstant().toEpochMilli() }.getOrNull()
                    ?: 0L
            }
            else -> 0L
        }
    }

    private fun normalize(key: String): String = key.trim().lowercase().replace("_", "").replace("-", "")

    private val NESTED_KEYS = listOf("data", "token", "tokens", "credential", "credentials", "account", "auth", "session", "result", "payload", "value")

    private val ACCESS_KEYS = listOf("accesstoken", "access", "token", "jwt", "idtoken", "bearertoken")
    private val REFRESH_KEYS = listOf("refreshtoken", "refresh")
    private val EXPIRES_KEYS = listOf("expiresat", "expireat", "expiry", "exp", "expires")
    private val REFRESH_EXPIRES_KEYS = listOf("refreshexpiresat", "refreshexpireat", "refreshexpiry", "refreshexpires")
    private val DOMAIN_KEYS = listOf("domain", "apidomain", "host")
    private val USER_ID_KEYS = listOf("userid", "uid", "sub", "accountid")
    private val NICKNAME_KEYS = listOf("nickname", "name", "screenname", "username", "displayname")
    private val EMAIL_KEYS = listOf("email", "mail")
    private val PHONE_KEYS = listOf("phone", "mobile", "phonenumber")
    private val ENTERPRISE_KEYS = listOf("enterpriseid", "tenantid", "enterprise", "tenant")
    private val DEVICE_ID_KEYS = listOf("deviceid")
    private val MACHINE_ID_KEYS = listOf("machineid")
    private val OFFICE_IDENTITY_KEYS = listOf("officeidentity")
}
