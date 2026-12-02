package com.backend.chirp.domain.event

import com.backend.chirp.domain.type.ChatId
import com.backend.chirp.domain.type.UserId

data class ChatParticipantLeftEvent(
    val chatId: ChatId,
    val userId: UserId
)
