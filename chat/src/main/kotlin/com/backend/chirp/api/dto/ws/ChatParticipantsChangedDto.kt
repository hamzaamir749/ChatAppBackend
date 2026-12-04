package com.backend.chirp.api.dto.ws

import com.backend.chirp.domain.type.ChatId

data class ChatParticipantsChangedDto(
    val chatId: ChatId
)