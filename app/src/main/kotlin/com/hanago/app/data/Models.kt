package com.hanago.app.data

import org.json.JSONObject

/**
 * 会话数据层模型。字段名与 Hana server 1.5.118-beta 的实际响应对齐
 * （2026-12-19 真机实测，样本在仓库外 `_lab/s1_*`）。
 */

/** GET /api/sessions 的一项。只挑客户端用得到的字段，原始 JSON 需要的再说。 */
data class HanaSession(
    val sessionId: String,
    val path: String,
    val title: String?,
    val firstMessage: String,
    val modified: String?,
    val messageCount: Int,
    val cwd: String?,
    val agentId: String?,
    val agentName: String?,
    val isStreaming: Boolean,
    val unreadStreamId: String?,
)

data class ToolCallInfo(
    val id: String,
    val name: String,
    val argsJson: String?,
    val status: String?,
    val success: Boolean?,
    val error: String?,
)

/** 历史消息。content 里可能带 `<mood>…</mood>` 前缀（1.5.118 实测），展示侧负责剥掉。 */
data class SessionMessage(
    val id: String,
    val entryId: String?,
    val role: String, // "user" | "assistant" | "custom"
    val content: String,
    val displayText: String?,
    val thinking: String,
    val timestamp: String?,
    val toolCalls: List<ToolCallInfo>,
)

data class MessagesPage(
    val messages: List<SessionMessage>,
    val revision: String?,
    val hasMore: Boolean,
    val blocks: List<CardBlock> = emptyList(),
)

/**
 * 历史消息里附带的交互卡片（show_card），来自 messages 响应的 `blocks[]`。
 * 1.5.118-beta 实测两种形态：
 * - 代码卡：`code` 字段；PUT /api/cards/:id {code} 后直接用 /api/cards/:id。
 * - 包卡：无 code，带 `packageRef{fileId, sessionId, sessionPath, entryName}`；
 *   PUT /api/cards/:id {fileId, sessionId, sessionPath} 返回带 ticket 的 documentPath。
 * `afterIndex` 是这条卡片跟在 id 等于它的消息之后（原始流里的位置）。
 */
data class CardBlock(
    val cardId: String,
    val title: String,
    val code: String?,
    val fileId: String?,
    val sessionId: String?,
    val sessionPath: String?,
    val afterIndex: Int?,
) {
    val isPackage: Boolean get() = !fileId.isNullOrEmpty()
}

/** PUT /api/cards/:id 的注册结果：可装载的文档地址（已在客户端解成绝对 URL）与 initial state。 */
data class CardDocument(
    val documentPath: String,
    val initialStateJson: String?,
)

/**
 * WS 下行事件。只把消费方会用到的类型建成独立 case，其余落 Other。
 * 信封里常见的 sessionPath / sessionId / streamId 带在需要的类型上。
 * 注意：一轮对话会跨多个 modelStep，每个 step 结束都有自己的 stream_turn_end，
 * 最后一个 step 之后还有一条 status{isStreaming=false}；streamId 也可能逐 step 变。
 */
sealed class HanaEvent {
    data class Status(
        val sessionPath: String?,
        val sessionId: String?,
        val streamId: String?,
        val requestId: String?,
        val modelStep: Int,
        val isStreaming: Boolean,
    ) : HanaEvent()

    data class SessionListStatus(
        val sessionPath: String?,
        val sessionId: String?,
        val revision: Long,
        val isStreaming: Boolean,
        val unreadStreamId: String?,
    ) : HanaEvent()

    data class UserMessage(
        val sessionPath: String?,
        val sessionId: String?,
        val streamId: String?,
        val inputId: String?,
        val clientMessageId: String?,
        val text: String,
        val timestamp: Long,
        /** 消息带的附件名（session_user_message.message.attachments[].name），纯附件发送时靠它显示。 */
        val attachmentNames: List<String> = emptyList(),
    ) : HanaEvent()

    data class ThinkingStart(val sessionPath: String?, val streamId: String?) : HanaEvent()
    data class ThinkingDelta(
        val sessionPath: String?,
        val streamId: String?,
        val requestId: String? = null,
        val delta: String,
    ) : HanaEvent()
    data class ThinkingEnd(val sessionPath: String?, val streamId: String?) : HanaEvent()

    data class TextDelta(
        val sessionPath: String?,
        val streamId: String?,
        val requestId: String? = null,
        val delta: String,
    ) : HanaEvent()

    data class ToolStart(
        val sessionPath: String?,
        val streamId: String?,
        val requestId: String? = null,
        val id: String,
        val name: String,
        val argsJson: String?,
    ) : HanaEvent()

    data class ToolEnd(
        val sessionPath: String?,
        val streamId: String?,
        val requestId: String? = null,
        val id: String,
        val name: String,
        val status: String?,
        val ok: Boolean,
        val error: String?,
    ) : HanaEvent()

    data class TurnEnd(
        val sessionPath: String?,
        val sessionId: String?,
        val streamId: String?,
        val requestId: String?,
        val modelStep: Int,
        val assistantEntryId: String?,
        val userEntryId: String?,
    ) : HanaEvent()

    data class MoodDelta(val sessionPath: String?, val delta: String) : HanaEvent()

    data class ErrorEvent(
        val code: String?,
        val message: String?,
        val clientMessageId: String?,
        val sessionPath: String?,
    ) : HanaEvent()

    /**
     * 审批请求（1.5.118 实测，WS `content_block` 里 `block.type = session_confirmation`）。
     * 会话处于「先问」权限模式时，write / exec_command 这类会改状态的工具先发这个，
     * 等客户端调 `POST /api/confirm/:confirmId` 给 confirmed / rejected。
     */
    data class SessionConfirmation(
        val sessionPath: String?,
        val confirmId: String,
        val kind: String,
        val title: String,
        val body: String,
        val subjectLabel: String,
        val subjectDetail: String,
        val severity: String,
        val confirmLabel: String,
        val rejectLabel: String,
    ) : HanaEvent()

    /** 审批被解决（同意 / 拒绝 / 中止 / 超时）：把审批条撤掉。 */
    data class ConfirmationResolved(
        val sessionPath: String?,
        val confirmId: String,
        val action: String,
    ) : HanaEvent()

    data class Other(val type: String, val raw: String) : HanaEvent()

    /**
     * resume_stream 的回答（1.5.118-beta 实测）：补发 sinceSeq 之后缓冲区里的事件，
     * 之后同一个连接继续接stream。reset=true 表示 streamId 变了，服务端从头重发。
     */
    data class StreamResume(
        val sessionPath: String?,
        val sessionId: String?,
        val streamId: String?,
        val sinceSeq: Long,
        val nextSeq: Long,
        val reset: Boolean,
        val truncated: Boolean,
        val isStreaming: Boolean,
        val runtimeIsStreaming: Boolean?,
        val events: List<ResumedEvent>,
    ) : HanaEvent()
}

/** stream_resume 里补发的一条事件：事件本体 + 它在流里的序号。 */
data class ResumedEvent(
    val seq: Long,
    val event: HanaEvent,
    val ts: Double?,
)

/** 一帧 WS 下行：解析好的事件 + 外层信封里的 seq / streamId / sessionPath（没有就是 null）。 */
data class WsFrame(
    val event: HanaEvent,
    val seq: Long?,
    val streamId: String?,
    val sessionPath: String?,
)

/** POST /api/upload-blob 的结果（取 uploads 的第一条）：附件上传完得到的文件引用。 */
data class UploadedFile(
    val fileId: String,
    val label: String,
    val sessionId: String?,
    val sessionPath: String?,
)

/** GET /api/agents?fresh=1 的一项（只挑初始化用得到的字段）。 */
data class AgentInfo(
    val id: String,
    val name: String,
    val isPrimary: Boolean,
    val isCurrent: Boolean,
    val chatModelId: String?,
    /** GET /api/agents 的 memoryMasterEnabled（没带就是 null，按开处理）。 */
    val memoryMasterEnabled: Boolean? = null,
)

/**
 * GET /api/settings/snapshot 的 contributedSettingsTabs 一项（Hana v2 Apps 的设置贡献）。
 * kind：`schema`（字段表 + 当前值，壳可以画通用表单）/ `app-ui`（应用自带的页面）/ 其它（桌面专用）。
 */
data class SettingsContribution(
    val id: String,
    val title: String,
    val kind: String,
    val schema: JSONObject?,
    val values: JSONObject?,
)

/** POST /api/providers/fetch-models 返回的一项。 */
data class DiscoveredModel(
    val id: String,
    val name: String?,
    val context: Long?,
    val maxOutput: Long?,
    val image: Boolean?,
    val video: Boolean?,
    val audio: Boolean?,
    val reasoning: Boolean?,
)

// ---- 设置：「我」「助手」（桌面「我与助手」组）----

/** 「我」页：GET /api/config 的 user.name / day_boundary_hour / thinking_level + GET /api/user-profile。 */
data class MeSettings(
    val name: String,
    /** 「关于你」的正文；GET /api/user-profile 读失败时是 null（区分「没写过」与「读不到」）。 */
    val about: String?,
    /** 一天从几点开始算下一日（0–8，默认 4）。 */
    val dayBoundaryHour: Int,
    /** 思考强度：off / low / medium / high / max（全局偏好）。 */
    val thinkingLevel: String,
)

/** GET /api/usage/llm/summary 的四个数（「我」页 Token 用量）。 */
data class UsageSummary(
    val totalTokens: Long,
    val inputTokens: Long,
    val outputTokens: Long,
    val requests: Long,
)

/** GET /api/usage/llm/daily 按天汇总的一项（多 provider/model 行已按日期合并）。 */
data class UsageDay(
    val date: String,
    val totalTokens: Long,
)

/** GET /api/agents?projection=mobile-settings 的一项。 */
data class AgentBrief(
    val id: String,
    val name: String,
    val yuan: String,
    val hasAvatar: Boolean,
)

/** 「助手」页：一个 agent 的可编辑设置（GET /api/agents/:id/config）。 */
data class AgentProfile(
    val id: String,
    val name: String,
    val modelProvider: String,
    val modelId: String,
    /** minimal / light / standard / full；服务端没给时按 standard。 */
    val toolCallMode: String,
    val memoryEnabled: Boolean,
    val experienceEnabled: Boolean,
)

/** 可选模型（GET /api/models?projection=mobile-settings 的 models 项）。 */
data class ModelOption(
    val id: String,
    val name: String,
    val provider: String,
)
