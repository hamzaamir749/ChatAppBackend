package com.backend.chirp.api.controllers

import com.backend.chirp.api.util.requestUserId
import com.backend.chirp.domain.type.ChatMessageId
import com.backend.chirp.service.ChatMessageService
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController


@RestController
@RequestMapping("/api/messages")
class ChatMessageController(private val chatMessageService: ChatMessageService) {

    @DeleteMapping("/{messageId}")
    fun delete(@PathVariable messageId: ChatMessageId) {

        chatMessageService.deleteMessage(
            messageId = messageId,
            requestUserId = requestUserId
        )

    }

}