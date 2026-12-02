package com.backend.chirp.api.controllers

import com.backend.chirp.api.dto.AddParticipantToChatDto
import com.backend.chirp.api.dto.ChatDto
import com.backend.chirp.api.dto.ChatMessageDto
import com.backend.chirp.api.dto.CreateChatRequest
import com.backend.chirp.api.mappers.toChatDto
import com.backend.chirp.api.util.requestUserId
import com.backend.chirp.domain.type.ChatId
import com.backend.chirp.service.ChatMessageService
import com.backend.chirp.service.ChatService
import jakarta.validation.Valid
import org.springframework.http.HttpStatus
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.server.ResponseStatusException
import java.time.Instant


@RestController
@RequestMapping("/api/chat")
class ChatController(private val chatService: ChatService) {

    companion object {
        private const val DEFAULT_PAGE_SIZE = 20
    }

    @GetMapping("/{chatId}/messages")
    fun getMessagesForChat(
        @PathVariable chatId: ChatId,
        @RequestParam("before", required = false) before: Instant? = null,
        @RequestParam(value = "pageSize", required = false) pageSize: Int = DEFAULT_PAGE_SIZE,
    ): List<ChatMessageDto> {
        return chatService.getChatMessages(
            chatId = chatId,
            before = before,
            pageSize = pageSize
        )
    }


    @GetMapping("/{chatId}")
    fun getChat(
        @PathVariable chatId: ChatId,
    ): ChatDto {
        return chatService
            .getChatById(chatId = chatId, requestUserId = requestUserId)
            ?.toChatDto() ?: throw ResponseStatusException(HttpStatus.NOT_FOUND)
    }

    @GetMapping
    fun getChatForUser(): List<ChatDto> {
        return chatService
            .findChatByUser(userId = requestUserId)
            .map { it.toChatDto() }
    }

    @PostMapping
    fun createChat(
        @Valid @RequestBody body: CreateChatRequest
    ): ChatDto {

        return chatService.createChat(
            creatorId = requestUserId,
            otherUserIds = body.otherUserIds.toSet()
        ).toChatDto()
    }


    @PostMapping("/{chatId}/add")
    fun addChatParticipants(
        @PathVariable chatId: ChatId,
        @Valid @RequestBody body: AddParticipantToChatDto
    ): ChatDto {
        return chatService.addParticipantsToChat(
            requestUserId = requestUserId,
            chatId = chatId,
            userIds = body.userIds.toSet()
        ).toChatDto()
    }

    @DeleteMapping("/{chatId}/leave")
    fun leaveChat(
        @PathVariable chatId: ChatId
    ) {
        chatService.removeParticipantFromChat(
            userId = requestUserId,
            chatId = chatId
        )
    }
}