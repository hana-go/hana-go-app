package com.hanago.app

import com.hanago.app.data.HanaClient
import org.json.JSONArray
import org.json.JSONObject

/**
 * 把壳里攒的初始化配置写进引擎（v2：边配置边下载，引擎就绪后统一写）。
 *
 * [InitPrefs.pendingSetup] 的形状：
 * ```
 * {
 *   "identity": { "userName": "…", "agentName": "Hanako", "memory": true, "locale": "zh-CN" },
 *   "model":    { "provider": "deepseek", "base_url": "…", "api": "openai-completions", "api_key": "…",
 *                 "id": "deepseek-chat", "entry": { …写进 providers.<name>.models 的模型条目… } }
 * }
 * ```
 * 写入的内容与 v1 身份 / 模型两页直写引擎时一致（对齐桌面 NameStep / Provider+Model 页）。
 */
object SetupWriter {

    /** 返回 null 表示写完；否则是错误文字（调用方重试）。 */
    fun write(client: HanaClient, agentId: String, pendingJson: String): String? {
        val root = try {
            JSONObject(pendingJson)
        } catch (_: Throwable) {
            return null
        }
        try {
            root.optJSONObject("identity")?.let { id ->
                val name = id.optString("userName").trim()
                if (name.isNotEmpty()) {
                    val patch = JSONObject()
                        .put("user", JSONObject().put("name", name))
                        .put("memory", JSONObject().put("enabled", id.optBoolean("memory", true)))
                        .put("locale", id.optString("locale").ifBlank { "zh-CN" })
                    id.optString("agentName").trim().takeIf { it.isNotEmpty() }?.let {
                        patch.put("agent", JSONObject().put("name", it))
                    }
                    client.updateAgentConfig(agentId, patch)
                }
            }
            root.optJSONObject("model")?.let { m ->
                val provider = m.optString("provider").trim()
                val modelId = m.optString("id").trim()
                if (provider.isNotEmpty() && modelId.isNotEmpty()) {
                    val api = m.optString("api").ifBlank { "openai-completions" }
                    client.updateAgentConfig(
                        agentId,
                        JSONObject()
                            .put("api", JSONObject().put("provider", provider))
                            .put(
                                "providers",
                                JSONObject().put(
                                    provider,
                                    JSONObject()
                                        .put("base_url", m.optString("base_url"))
                                        .put("api_key", m.optString("api_key"))
                                        .put("api", api)
                                )
                            )
                    )
                    client.updateAgentConfig(
                        agentId,
                        JSONObject().put(
                            "models",
                            JSONObject().put("chat", JSONObject().put("id", modelId).put("provider", provider))
                        )
                    )
                    val entry = m.optJSONObject("entry") ?: JSONObject().put("id", modelId)
                    client.updateAgentConfig(
                        agentId,
                        JSONObject().put(
                            "providers",
                            JSONObject().put(provider, JSONObject().put("models", JSONArray().put(entry)))
                        )
                    )
                    client.saveUtilityModels(provider, modelId)
                }
            }
            return null
        } catch (t: Throwable) {
            return t.message ?: "写入配置失败"
        }
    }
}
