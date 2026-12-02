package com.backend.chirp.domain.event

import com.backend.chirp.domain.type.ChatId
import com.backend.chirp.domain.type.ChatMessageId


// Spring application events withIn modules
data class MessageDeleteEvent(
    val chatId: ChatId,
    val messageId: ChatMessageId,

)
