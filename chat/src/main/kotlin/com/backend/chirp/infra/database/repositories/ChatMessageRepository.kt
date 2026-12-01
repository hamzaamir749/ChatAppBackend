package com.backend.chirp.infra.database.repositories

import com.backend.chirp.domain.type.ChatId
import com.backend.chirp.domain.type.ChatMessageId
import com.backend.chirp.infra.database.entities.ChatMessageEntity
import org.springframework.data.domain.Pageable
import org.springframework.data.domain.Slice
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query
import java.time.Instant

interface ChatMessageRepository: JpaRepository<ChatMessageEntity, ChatMessageId>{

    /**
     * Retrieves messages from a specific chat created before the given timestamp.
     *
     * Results are ordered by creation time in descending order (newest first)
     * and returned in a Slice to support efficient cursor-based pagination
     * without executing an additional count query.
     *
     * @param chatId ID of the chat whose messages should be retrieved.
     * @param before Timestamp used as the pagination boundary.
     * @param pageable Pagination and sorting configuration.
     * @return A slice of chat messages.
     */
    @Query("""
        SELECT m
        FROM ChatMessageEntity m
        WHERE m.chatId = :chatId
        AND m.createdAt < :before
        ORDER BY m.createdAt DESC
    """)
    fun findByChatIdBefore(
        chatId: ChatId,
        before: Instant,
        pageable: Pageable
    ): Slice<ChatMessageEntity>


    /**
     * Retrieves the latest message for each chat in the provided chat IDs.
     *
     * Uses the message creation timestamp and ID to identify the latest message
     * for each chat, and fetches the associated sender to avoid additional
     * database queries when accessing sender information.
     *
     * @param chatIds Set of chat IDs for which the latest messages are requested.
     * @return A list containing the latest message for each matching chat.
     */

    @Query("""
        SELECT m
        FROM ChatMessageEntity m
        LEFT JOIN FETCH m.sender
        WHERE m.chatId IN :chatIds
        AND (m.createdAt, m.id) = (
            SELECT m2.createdAt, m2.id
            FROM ChatMessageEntity m2
            WHERE m2.chatId = m.chatId
            ORDER BY m2.createdAt DESC 
            LIMIT 1
        )
    """)
    fun findLatestMessagesByChatIds(
        chatIds: Set<ChatId>
    ): List<ChatMessageEntity>
}