package com.backend.chirp.service

import com.backend.chirp.domain.exception.ChatNotFoundException
import com.backend.chirp.domain.exception.ChatParticipantNotFoundException
import com.backend.chirp.domain.exception.ForbiddenException
import com.backend.chirp.domain.exception.InvalidChatSizeException
import com.backend.chirp.domain.type.UserId
import com.backend.chirp.infra.database.repositories.ChatParticipantRepository
import com.backend.chirp.domain.models.Chat
import com.backend.chirp.domain.models.ChatMessage
import com.backend.chirp.domain.type.ChatId
import com.backend.chirp.infra.database.entities.ChatEntity
import com.backend.chirp.infra.database.mappers.toChat
import com.backend.chirp.infra.database.mappers.toChatMessage
import com.backend.chirp.infra.database.repositories.ChatMessageRepository
import com.backend.chirp.infra.database.repositories.ChatRepository
import jakarta.transaction.Transactional
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import kotlin.collections.plus


@Service
class ChatService(
    private val chatParticipantRepository: ChatParticipantRepository,
    private val chatRepository: ChatRepository,
    private val chatMessageRepository: ChatMessageRepository
) {

    @Transactional
    fun createChat(
        creatorId: UserId,
        otherUserIds: Set<UserId>
    ): Chat {
        val otherParticipants = chatParticipantRepository
            .findByUserIdIn(userIds = otherUserIds)

        val allParticipants = (otherParticipants + creatorId)
        if (allParticipants.size < 2) {
            throw InvalidChatSizeException()
        }

        val creator =
            chatParticipantRepository.findByIdOrNull(creatorId)
                ?: throw ChatParticipantNotFoundException(creatorId)

        return chatRepository.save(
            ChatEntity(
                creator = creator,
                participants = buildSet {
                    add(creator)
                    addAll(otherParticipants)
                },

            )
        ).toChat(lastMessage = null)
    }

    @Transactional
    fun addParticipantsToChat(
        requestUserId: UserId,
        chatId: ChatId,
        userIds: Set<UserId>
    ): Chat {
        val chat = chatRepository.findByIdOrNull(chatId)
            ?: throw ChatNotFoundException()

        val isRequestingUserInChat = chat.participants.any {
            it.userId == requestUserId
        }
        if (!isRequestingUserInChat) {
            throw ForbiddenException()
        }
        val users = userIds.map { userId ->
            chatParticipantRepository.findByIdOrNull(userId)
                ?: throw ChatParticipantNotFoundException(userId)
        }
        val lastMessage = lastMessageForChat(chatId)
        val updatedChat = chatRepository.save(
            chat.apply { this.participants = chat.participants + users }
        ).toChat(lastMessage = lastMessage)
        return updatedChat
    }


    @Transactional
    fun removeParticipantFromChat(
        chatId: ChatId,
        userId: UserId
    ) {
        val chat = chatRepository.findByIdOrNull(chatId)
            ?: throw ChatNotFoundException()
        val participant = chat.participants.find { it.userId == userId }
            ?: throw ChatParticipantNotFoundException(userId)

        val newParticipantsSize = chat.participants.size - 1

        if (newParticipantsSize == 0) {
            chatRepository.deleteById(chatId)
            return
        }

        chatRepository.save(
            chat.apply {
                this.participants = chat.participants - participant
            }
        )
    }

    private fun lastMessageForChat(chatId: ChatId): ChatMessage? {
        return chatMessageRepository
            .findLatestMessagesByChatIds(setOf(chatId))
            .firstOrNull()
            ?.toChatMessage()
    }
}