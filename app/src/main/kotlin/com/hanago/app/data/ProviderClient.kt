package com.hanago.app.data

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * 壳侧直连 provider 的客户端（不经过引擎）：测试连接、拉模型列表。
 *
 * v2 初始化里引擎可能还没下载好，模型页要能自己测 provider，所以按 ProviderPresets 的 api 方言拼请求、解析响应：
 * - openai-completions / openai-responses：`GET {base}/models`，`Authorization: Bearer <key>`
 * - anthropic-messages：`GET {base}/v1/models?limit=1000`，`x-api-key` + `anthropic-version`
 * - google-generative-ai：`GET {base}/models`，`x-goog-api-key`
 */
object ProviderClient {

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    data class Result(val models: List<DiscoveredModel>, val error: String?)

    /** 测连接：通返回 null，不通返回错误文字。能拿到模型列表（HTTP 2xx）就算通。 */
    fun test(baseUrl: String, api: String, apiKey: String): String? {
        val url = modelsUrl(baseUrl, api) ?: return "请先填写接口地址"
        return try {
            http.newCall(request(url, api, apiKey)).execute().use { resp ->
                if (resp.isSuccessful) null else httpError(resp.code, resp.message)
            }
        } catch (e: Throwable) {
            e.message ?: "连接失败"
        }
    }

    /** 拉模型列表；失败时 error 非空。 */
    fun fetchModels(baseUrl: String, api: String, apiKey: String): Result {
        val url = modelsUrl(baseUrl, api) ?: return Result(emptyList(), "请先填写接口地址")
        return try {
            http.newCall(request(url, api, apiKey)).execute().use { resp ->
                if (!resp.isSuccessful) return Result(emptyList(), httpError(resp.code, resp.message))
                val body = resp.body?.string().orEmpty()
                Result(parseModels(body, api), null)
            }
        } catch (e: Throwable) {
            Result(emptyList(), e.message ?: "拉取模型列表失败")
        }
    }

    /** 按方言拼出「列模型」的 URL；base_url 为空返回 null。 */
    internal fun modelsUrl(baseUrl: String, api: String): String? {
        val base = baseUrl.trim().trimEnd('/')
        if (base.isEmpty()) return null
        return when (api) {
            "anthropic-messages" ->
                if (base.endsWith("/v1")) "$base/models?limit=1000" else "$base/v1/models?limit=1000"
            else -> if (base.endsWith("/models")) base else "$base/models"
        }
    }

    private fun request(url: String, api: String, apiKey: String): Request {
        val key = apiKey.trim()
        val b = Request.Builder().url(url).header("Accept", "application/json")
        when (api) {
            "anthropic-messages" -> {
                if (key.isNotEmpty()) b.header("x-api-key", key)
                b.header("anthropic-version", "2023-06-01")
            }
            "google-generative-ai" -> if (key.isNotEmpty()) b.header("x-goog-api-key", key)
            else -> if (key.isNotEmpty()) b.header("Authorization", "Bearer $key")
        }
        return b.build()
    }

    private fun httpError(code: Int, message: String): String =
        if (message.isNotBlank()) "HTTP $code: $message" else "HTTP $code"

    /** 解析各家 /models 的响应（`{data:[…]}` / `{models:[…]}` / 裸数组）。认不出的条目跳过，坏 JSON 返回空表。 */
    internal fun parseModels(body: String, api: String): List<DiscoveredModel> {
        val trimmed = body.trim()
        if (trimmed.isEmpty()) return emptyList()
        val arr: JSONArray = try {
            if (trimmed.startsWith("[")) JSONArray(trimmed)
            else {
                val obj = JSONObject(trimmed)
                obj.optJSONArray("data") ?: obj.optJSONArray("models") ?: return emptyList()
            }
        } catch (_: Throwable) {
            return emptyList()
        }
        val out = ArrayList<DiscoveredModel>(arr.length())
        val seen = HashSet<String>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val rawId = o.strOpt("id")?.takeIf { it.isNotBlank() }
                ?: o.strOpt("name")?.takeIf { it.isNotBlank() }
                ?: continue
            val id = if (api == "google-generative-ai") rawId.removePrefix("models/") else rawId
            if (!seen.add(id)) continue
            val display = o.strOpt("display_name") ?: o.strOpt("displayName") ?: o.strOpt("name")
            val name = display?.takeIf { it.isNotBlank() && it != id && it != rawId }
            val context = o.longOpt("context")
                ?: o.longOpt("contextWindow")
                ?: o.longOpt("context_window")
                ?: o.longOpt("context_length")
                ?: o.longOpt("inputTokenLimit")
            val maxOutput = o.longOpt("maxOutput")
                ?: o.longOpt("maxTokens")
                ?: o.longOpt("max_output_tokens")
                ?: o.longOpt("outputTokenLimit")
            out.add(
                DiscoveredModel(
                    id = id,
                    name = name,
                    context = context,
                    maxOutput = maxOutput,
                    image = o.boolOpt("image") ?: o.boolOpt("vision"),
                    video = o.boolOpt("video"),
                    audio = o.boolOpt("audio"),
                    reasoning = o.boolOpt("reasoning"),
                )
            )
        }
        return out
    }

    private fun JSONObject.strOpt(key: String): String? {
        val v = opt(key)
        return if (v == null || v === JSONObject.NULL) null else v.toString()
    }

    private fun JSONObject.longOpt(key: String): Long? {
        if (!has(key) || isNull(key)) return null
        return when (val v = opt(key)) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull()
            else -> null
        }
    }

    private fun JSONObject.boolOpt(key: String): Boolean? {
        if (!has(key) || isNull(key)) return null
        return when (val v = opt(key)) {
            is Boolean -> v
            else -> null
        }
    }
}
