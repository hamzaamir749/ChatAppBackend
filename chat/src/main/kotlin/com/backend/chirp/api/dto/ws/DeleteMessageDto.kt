package com.backend.chirp.api.dto.ws

import com.backend.chirp.domain.type.ChatId
import com.backend.chirp.domain.type.ChatMessageId

data class DeleteMessageDto(
    val chatId: ChatId,
    val messageId: ChatMessageId
)