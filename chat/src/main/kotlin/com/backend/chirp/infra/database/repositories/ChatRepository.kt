package com.backend.chirp.infra.database.repositories

import com.backend.chirp.domain.type.ChatId
import com.backend.chirp.domain.type.UserId
import com.backend.chirp.infra.database.entities.ChatEntity
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Query

interface ChatRepository : JpaRepository<ChatEntity, ChatId> {


    /**
     * Retrieves a chat by its ID only if the requesting user is a participant.
     *
     * Fetches participants and creator eagerly to avoid additional database queries.
     * Returns null if the chat does not exist or the user is not a participant.
     */
    @Query("""
        SELECT c
        FROM ChatEntity c
        LEFT JOIN FETCH c.participants
        LEFT JOIN FETCH c.creator
        WHERE c.id = :id
        AND EXISTS (
            SELECT 1
            FROM c.participants p
            WHERE p.userId = :userId
        )
    """)
    fun findChatById(id: ChatId, userId: UserId): ChatEntity?


    /**
     * Retrieves all chats in which the specified user is a participant.
     *
     * Fetches participants and creator eagerly to avoid additional database queries.
     */
    @Query("""
        SELECT c
        FROM ChatEntity c
        LEFT JOIN FETCH c.participants
        LEFT JOIN FETCH c.creator
        WHERE EXISTS (
            SELECT 1
            FROM c.participants p
            WHERE p.userId = :userId
        )
    """)
    fun findAllByUserId(userId: UserId): List<ChatEntity>
}