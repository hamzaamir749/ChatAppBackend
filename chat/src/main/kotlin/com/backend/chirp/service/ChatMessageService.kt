package com.backend.chirp.service

import com.backend.chirp.domain.event.MessageDeleteEvent
import com.backend.chirp.domain.events.chat.ChatEvent
import com.backend.chirp.domain.exception.ChatNotFoundException
import com.backend.chirp.domain.exception.ChatParticipantNotFoundException
import com.backend.chirp.domain.exception.ForbiddenException
import com.backend.chirp.domain.exception.MessageNotFoundException
import com.backend.chirp.domain.models.ChatMessage
import com.backend.chirp.domain.type.ChatId
import com.backend.chirp.domain.type.ChatMessageId
import com.backend.chirp.domain.type.UserId
import com.backend.chirp.infra.database.entities.ChatMessageEntity
import com.backend.chirp.infra.database.mappers.toChatMessage
import com.backend.chirp.infra.database.repositories.ChatMessageRepository
import com.backend.chirp.infra.database.repositories.ChatParticipantRepository
import com.backend.chirp.infra.database.repositories.ChatRepository
import com.backend.chirp.infra.message_queue.EventPublisher
import jakarta.transaction.Transactional
import org.springframework.cache.annotation.CacheEvict
import org.springframework.context.ApplicationEventPublisher
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import java.util.UUID


@Service
class ChatMessageService(
    private val chatRepository: ChatRepository,
    private val chatMessageRepository: ChatMessageRepository,
    private val chatParticipantRepository: ChatParticipantRepository,
    private val applicationEventPublisher: ApplicationEventPublisher,
    private val eventPublisher: EventPublisher,
) {


    @Transactional
    @CacheEvict(
        value = ["messages"],
        key = "#chatId",
    )
    fun sendMessage(
        chatId: ChatId,
        senderId: UserId,
        content: String,
        messageId: ChatMessageId? = null
    ): ChatMessage {
        val chat = chatRepository.findChatById(chatId, senderId)
            ?: throw ChatNotFoundException()

        val sender = chatParticipantRepository.findByIdOrNull(senderId)
            ?: throw ChatParticipantNotFoundException(senderId)

        val savedMessage = chatMessageRepository.saveAndFlush(
            ChatMessageEntity(
                id = messageId ?: UUID.randomUUID(),
                content = content.trim(),
                chatId = chatId,
                chat = chat,
                sender = sender
            )
        )
        eventPublisher.publish(
            event = ChatEvent.NewMessage(
                senderId = sender.userId,
                senderUsername = sender.username,
                recipientIds = chat.participants.map { it.userId }.toSet(),
                chatId = chatId,
                message = savedMessage.content
            )
        )
        return savedMessage.toChatMessage()

    }

    @Transactional
    @CacheEvict(
        value = ["messages"],
        key = "#chatId",
    )
    fun deleteMessage(messageId: ChatMessageId, requestUserId: UserId) {
        val message = chatMessageRepository.findByIdOrNull(messageId)
            ?: throw MessageNotFoundException(messageId)

        if (message.sender.userId != requestUserId) {
            throw ForbiddenException()
        }

        chatMessageRepository.delete(message)

        applicationEventPublisher.publishEvent(
            MessageDeleteEvent(
                chatId = message.chatId,
                messageId = messageId
            )
        )

        evictMessageCache(message.chatId)
    }

    @CacheEvict(
        value = ["messages"],
        key = "#chatId",
    )
    fun evictMessageCache(chatId: ChatId) {
        // NO-OP: Let Spring handle the cache evict
    }
}