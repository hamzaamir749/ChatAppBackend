package com.backend.chirp.domain.event

import com.backend.chirp.domain.type.ChatId
import com.backend.chirp.domain.type.UserId

data class ChatParticipantsJoinedEvent(
    val chatId: ChatId,
    val userIds: Set<UserId>
)
