package com.backend.chirp.api.dto

import com.backend.chirp.domain.type.ChatId
import com.backend.chirp.domain.type.ChatMessageId
import com.backend.chirp.domain.type.UserId
import java.time.Instant

data class ChatMessageDto(
    val id: ChatMessageId,
    val chatId: ChatId,
    val content: String,
    val createdAt: Instant,
    val senderId: UserId
)