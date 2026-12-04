package com.backend.chirp.api.dto.ws

import com.backend.chirp.domain.type.ChatId
import com.backend.chirp.domain.type.ChatMessageId

data class SendMessageDto(
    val chatId: ChatId,
    val content: String,
    val messageId: ChatMessageId? = null
)
