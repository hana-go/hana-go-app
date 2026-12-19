package com.hanago.app.data

/**
 * 服务商预设，与桌面端 desktop/src/react/utils/provider-presets.ts 同一份（2026-12-19）。
 * value 就是写进 agent config 的 provider 名；api 是协议类型。
 */
data class ProviderPreset(
    val value: String,
    val label: String,
    val labelZh: String? = null,
    val url: String = "",
    val api: String = "openai-completions",
    val local: Boolean = false,
    val custom: Boolean = false,
) {
    val displayLabel: String get() = labelZh ?: label
}

val PROVIDER_PRESETS: List<ProviderPreset> = listOf(
    ProviderPreset("ollama", "Ollama (Local)", "Ollama (本地)", "http://localhost:11434/v1", local = true),
    ProviderPreset("dashscope", "DashScope (Qwen)", url = "https://dashscope.aliyuncs.com/compatible-mode/v1"),
    ProviderPreset("openai", "OpenAI", url = "https://api.openai.com/v1"),
    ProviderPreset("xai", "xAI (Grok)", url = "https://api.x.ai/v1"),
    ProviderPreset("gemini", "Google Gemini", url = "https://generativelanguage.googleapis.com/v1beta", api = "google-generative-ai"),
    ProviderPreset("deepseek", "DeepSeek", url = "https://api.deepseek.com"),
    ProviderPreset("deepseek-responses", "DeepSeek (Responses)", url = "https://api.deepseek.com", api = "openai-responses"),
    ProviderPreset("volcengine", "Volcengine (Doubao)", "Volcengine (豆包)", "https://ark.cn-beijing.volces.com/api/v3"),
    ProviderPreset("moonshot", "Moonshot (Kimi)", url = "https://api.moonshot.cn/v1"),
    ProviderPreset("kimi-coding", "Kimi Coding Plan", url = "https://api.kimi.com/coding/", api = "anthropic-messages"),
    ProviderPreset("zhipu", "Zhipu (GLM)", url = "https://open.bigmodel.cn/api/paas/v4"),
    ProviderPreset("siliconflow", "SiliconFlow", url = "https://api.siliconflow.cn/v1"),
    ProviderPreset("groq", "Groq", url = "https://api.groq.com/openai/v1"),
    ProviderPreset("mistral", "Mistral", url = "https://api.mistral.ai/v1"),
    ProviderPreset("minimax", "MiniMax", url = "https://api.minimaxi.com/anthropic", api = "anthropic-messages"),
    ProviderPreset("minimax-token-plan", "MiniMax Token Plan", url = "https://api.minimaxi.com/anthropic", api = "anthropic-messages"),
    ProviderPreset("openrouter", "OpenRouter", url = "https://openrouter.ai/api/v1"),
    ProviderPreset("mimo", "Xiaomi (MiMo)", url = "https://api.xiaomimimo.com/v1"),
    ProviderPreset("mimo-token-plan", "Xiaomi MiMo Token Plan", url = "https://token-plan-cn.xiaomimimo.com/v1"),
    ProviderPreset("_custom", "自定义", url = "", api = "openai-completions", custom = true),
)
