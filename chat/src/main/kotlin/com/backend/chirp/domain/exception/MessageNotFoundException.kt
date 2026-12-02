package com.backend.chirp.domain.exception

import com.backend.chirp.domain.type.ChatMessageId

class MessageNotFoundException(private val id: ChatMessageId) : RuntimeException("Message with ID $id not found")