
package com.backend.chirp.api.websocket

import com.backend.chirp.api.dto.ws.ChatParticipantsChangedDto
import com.backend.chirp.api.dto.ws.DeleteMessageDto
import com.backend.chirp.api.dto.ws.ErrorDto
import com.backend.chirp.api.dto.ws.IncomingWebSocketMessage
import com.backend.chirp.api.dto.ws.IncomingWebSocketMessageType
import com.backend.chirp.api.dto.ws.OutgoingWebSocketMessage
import com.backend.chirp.api.dto.ws.OutgoingWebSocketMessageType
import com.backend.chirp.api.dto.ws.ProfilePictureUpdateDto
import com.backend.chirp.api.dto.ws.SendMessageDto
import com.backend.chirp.api.mappers.toChatMessageDto
import com.backend.chirp.domain.event.ChatParticipantLeftEvent
import com.backend.chirp.domain.event.ChatParticipantsJoinedEvent
import com.backend.chirp.domain.event.MessageDeleteEvent
import com.backend.chirp.domain.event.ProfilePictureUpdatedEvent
import com.backend.chirp.domain.type.ChatId
import com.backend.chirp.domain.type.UserId
import com.backend.chirp.service.ChatMessageService
import com.backend.chirp.service.ChatService
import com.backend.chirp.service.JwtService
import org.slf4j.LoggerFactory
import org.springframework.http.HttpHeaders
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener
import org.springframework.web.socket.CloseStatus
import org.springframework.web.socket.PingMessage
import org.springframework.web.socket.PongMessage
import org.springframework.web.socket.TextMessage
import org.springframework.web.socket.WebSocketSession
import org.springframework.web.socket.handler.TextWebSocketHandler
import tools.jackson.core.JacksonException
import tools.jackson.databind.ObjectMapper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Handles WebSocket connections and real-time chat communication.
 *
 * Responsibilities:
 * - Authenticate users when establishing WebSocket connections.
 * - Maintain active sessions and their chat subscriptions.
 * - Process incoming messages and broadcast them to chat participants.
 * - Handle real-time chat events such as participant changes and message deletion.
 * - Monitor connection health using the WebSocket Ping/Pong mechanism.
 *
 * Multiple WebSocket connections per user are supported, allowing users
 * to connect from multiple devices or browser sessions simultaneously.
 */
@Component
class ChatWebSocketHandler(
    private val chatMessageService: ChatMessageService,
    private val objectMapper: ObjectMapper,
    private val chatService: ChatService,
    private val jwtService: JwtService
) : TextWebSocketHandler() {

    companion object {
        // Send a heartbeat ping to connected clients every 30 seconds.
        private const val PING_INTERVAL_MS = 30_000L

        // Close connections that have not responded with a Pong within 60 seconds.
        private const val PONG_TIMEOUT_MS = 60_000L
    }

    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * Protects operations that modify or access related session mappings.
     *
     * A write lock ensures that connection state changes are performed
     * atomically, while a read lock allows concurrent read operations.
     */
    private val connectionLock = ReentrantReadWriteLock()

    // All currently active WebSocket sessions, indexed by session ID.
    private val sessions = ConcurrentHashMap<String, UserSession>()

    // Maps each user to all their active WebSocket session IDs.
    // Supports multiple simultaneous connections for the same user.
    private val userToSessions = ConcurrentHashMap<UserId, MutableSet<String>>()

    // Maps each user to the chats they currently participate in.
    // Used to determine which chats should receive their messages.
    private val userChatIds = ConcurrentHashMap<UserId, MutableSet<ChatId>>()

    // Maps each chat to the active WebSocket sessions subscribed to it.
    // Used to efficiently broadcast events to chat participants.
    private val chatToSessions = ConcurrentHashMap<ChatId, MutableSet<String>>()


    /**
     * Called when a new WebSocket connection has been successfully established.
     *
     * Extracts and validates the user's authentication token, registers the
     * session, and subscribes it to all chats in which the user participates.
     */
    override fun afterConnectionEstablished(session: WebSocketSession) {

        // Retrieve the JWT from the WebSocket handshake Authorization header.
        val authHeader = session.handshakeHeaders.getFirst(HttpHeaders.AUTHORIZATION) ?: run {
            logger.warn("Session ${session.id} was closed due to missing Authorization header")
            session.close(CloseStatus.SERVER_ERROR.withReason("Authentication failed"))
            return
        }

        // Resolve the authenticated user from the JWT.
        val userId = jwtService.getUserIdFromToken(authHeader)

        val userSession = UserSession(userId = userId, session = session)

        connectionLock.write {
            // Register the newly established session.
            sessions[session.id] = userSession

            // Add this connection to the user's active sessions.
            userToSessions.compute(userId) { _, existingSessions ->
                (existingSessions ?: mutableSetOf<String>().apply {
                    add(session.id)
                })
            }

            // Load the user's chat memberships only when they are not cached.
            // Subsequent connections reuse the existing chat ID collection.
            val chatIds = userChatIds.computeIfAbsent(userId) {
                val chatIds = chatService.findChatByUser(userId = userId).map { it.id }
                ConcurrentHashMap.newKeySet<ChatId>().apply { addAll(chatIds) }
            }

            // Subscribe this session to every chat belonging to the user.
            chatIds.forEach { chatId ->
                chatToSessions.compute(chatId) { _, sessions ->
                    (sessions ?: mutableSetOf()).apply {
                        add(session.id)
                    }
                }
            }
        }

        logger.info("WebSocket connection established for user $userId")
    }


    /**
     * Called when a WebSocket connection is closed.
     *
     * Removes the disconnected session from all relevant mappings to prevent
     * stale sessions from receiving future broadcasts.
     */
    override fun afterConnectionClosed(session: WebSocketSession, status: CloseStatus) {
        connectionLock.write {
            sessions.remove(session.id)?.let { userSession ->
                val userId = userSession.userId

                // Remove the session from the user's active connections.
                // Remove the user entry entirely when no sessions remain.
                userToSessions.compute(userId) { _, sessions ->
                    sessions
                        ?.apply { remove(session.id) }
                        ?.takeIf { it.isNotEmpty() }
                }

                // Unsubscribe the disconnected session from all of the user's chats.
                userChatIds[userId]?.forEach { chatId ->
                    chatToSessions.compute(chatId) { _, sessions ->
                        sessions
                            ?.apply { remove(session.id) }
                            ?.takeIf { it.isNotEmpty() }
                    }
                }

                // The user may still be connected through another device.
                logger.info("WebSocket connection closed for user $userId")
            }
        }
    }


    /**
     * Handles WebSocket transport-level errors.
     *
     * Logs the exception and closes the affected connection to avoid
     * keeping an unhealthy session active.
     */
    override fun handleTransportError(session: WebSocketSession, exception: Throwable) {
        logger.error("Transport error for session ${session.id}", exception)
        session.close(CloseStatus.SERVER_ERROR.withReason("Transport error"))
    }


    /**
     * Periodically checks the health of active WebSocket connections.
     *
     * Sends Ping frames to connected clients and closes connections that
     * have not responded within the configured Pong timeout.
     *
     * A snapshot is used to avoid holding the connection lock while performing
     * potentially blocking network operations.
     */
    @Scheduled(fixedDelay = PING_INTERVAL_MS)
    fun pingClients() {
        val currentTime = System.currentTimeMillis()
        val sessionsToClose = mutableListOf<String>()

        // Create a snapshot of active sessions before performing network operations.
        val sessionsSnapshot = connectionLock.read {
            sessions.toMap()
        }

        sessionsSnapshot.forEach { (sessionId, userSession) ->
            try {
                if (userSession.session.isOpen) {

                    // Determine whether the client has exceeded the allowed Pong timeout.
                    val lastPong = userSession.lastPongTimestamp
                    if (currentTime - lastPong > PONG_TIMEOUT_MS) {
                        logger.warn("Session $sessionId has timeout, closing connection.")
                        sessionsToClose.add(sessionId)
                        return@forEach
                    }

                    // Send a WebSocket control frame to check client connectivity.
                    userSession.session.sendMessage(PingMessage())
                    logger.debug("Sent ping to {} ", userSession.userId)
                }
            } catch (e: Exception) {
                // A failed Ping may indicate a broken or unreachable connection.
                logger.error("Could not ping session $sessionId", e)
                sessionsToClose.add(sessionId)
            }
        }

        // Close unhealthy connections after completing the heartbeat iteration.
        sessionsToClose.forEach { sessionId ->
            connectionLock.read {
                sessions[sessionId]?.session?.let { session ->
                    try {
                        session.close(CloseStatus.GOING_AWAY.withReason("Ping timeout"))
                    } catch (e: Exception) {
                        logger.error("Could not close sessions for session ${session.id}")
                    }
                }
            }
        }
    }


    /**
     * Called when a Pong control frame is received from a client.
     *
     * Updates the session's last Pong timestamp, indicating that the
     * client is still responsive.
     */
    override fun handlePongMessage(session: WebSocketSession, message: PongMessage) {
        connectionLock.write {
            sessions.compute(session.id) { _, userSession ->
                userSession?.copy(lastPongTimestamp = System.currentTimeMillis())
            }
        }

        logger.debug("Received pong from  ${session.id}")
    }


    /**
     * Processes incoming WebSocket text messages.
     *
     * Deserializes the incoming message envelope and dispatches the request
     * based on its message type.
     *
     * Currently supported:
     * - NEW_MESSAGE: Sends a new chat message.
     *
     * Malformed JSON payloads are handled by returning an appropriate error.
     */
    override fun handleTextMessage(session: WebSocketSession, message: TextMessage) {
        logger.debug("Received message ${message.payload}")

        // Resolve the authenticated session associated with this connection.
        val userSession = connectionLock.read {
            sessions[session.id] ?: return
        }

        try {
            // Deserialize the common incoming WebSocket message envelope.
            val webSocketMessage = objectMapper.readValue(
                message.payload,
                IncomingWebSocketMessage::class.java
            )

            // Dispatch the request according to its declared message type.
            when (webSocketMessage.type) {
                IncomingWebSocketMessageType.NEW_MESSAGE -> {

                    // Deserialize the type-specific payload.
                    val dto = objectMapper.readValue(
                        webSocketMessage.payload,
                        SendMessageDto::class.java
                    )

                    // Use the authenticated session user instead of trusting
                    // a sender ID supplied by the client.
                    handleSendMessage(
                        dto = dto,
                        senderId = userSession.userId
                    )
                }
            }
        } catch (e: JacksonException) {
            logger.warn("Could not parse message ${message.payload}", e)

            // Inform the client that its message payload could not be parsed.
            sendError(
                session = userSession.session,
                error = ErrorDto(
                    code = "INVALID_JSON",
                    message = "Incoming JSON or UUID is invalid"
                )
            )
        }
    }


    /**
     * Handles chat participant additions after the surrounding transaction commits.
     *
     * Updates the in-memory user-to-chat and chat-to-session mappings,
     * then notifies connected participants that the chat membership changed.
     *
     * AFTER_COMMIT ensures that WebSocket notifications are sent only after
     * the corresponding database transaction has successfully committed.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onJoinChat(event: ChatParticipantsJoinedEvent) {
        connectionLock.write {
            event.userIds.forEach { userId ->

                // Add the chat to the user's cached chat memberships.
                userChatIds.compute(userId) { _, chatIds ->
                    (chatIds ?: mutableSetOf()).apply {
                        add(event.chatId)
                    }
                }

                // Subscribe all currently connected sessions of this user to the chat.
                userToSessions[userId]?.forEach { sessionId ->
                    chatToSessions.compute(event.chatId) { _, sessions ->
                        (sessions ?: mutableSetOf()).apply { add(sessionId) }
                    }
                }
            }
        }

        // Notify existing chat subscribers that the participant list has changed.
        broadcastToChat(
            chatId = event.chatId,
            message = OutgoingWebSocketMessage(
                type = OutgoingWebSocketMessageType.CHAT_PARTICIPANTS_CHANGED,
                payload = objectMapper.writeValueAsString(
                    ChatParticipantsChangedDto(chatId = event.chatId)
                )
            )
        )
    }


    /**
     * Handles a participant leaving a chat after the database transaction commits.
     *
     * Removes the chat from the user's cached memberships and unsubscribes
     * all of that user's active sessions from the chat.
     *
     * Other chat participants are notified about the membership change.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onLeftChat(event: ChatParticipantLeftEvent) {
        connectionLock.write {

            // Remove the chat from the user's cached chat memberships.
            userChatIds.compute(event.userId) { _, chatIds ->
                chatIds?.apply { remove(event.chatId) }?.takeIf { it.isNotEmpty() }
            }

            // Remove every active session belonging to this user from the chat.
            userToSessions[event.userId]?.forEach { sessionId ->
                chatToSessions.compute(event.chatId) { _, sessions ->
                    sessions?.apply { remove(sessionId) }?.takeIf { it.isNotEmpty() }
                }
            }
        }

        // Notify the remaining chat participants about the membership change.
        broadcastToChat(
            chatId = event.chatId,
            message = OutgoingWebSocketMessage(
                type = OutgoingWebSocketMessageType.CHAT_PARTICIPANTS_CHANGED,
                payload = objectMapper.writeValueAsString(
                    ChatParticipantsChangedDto(chatId = event.chatId)
                )
            )
        )
    }


    /**
     * Broadcasts a message deletion event to all active participants of a chat.
     *
     * This listener executes only after the database transaction commits,
     * ensuring clients are notified about a successfully persisted deletion.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onDeleteMessage(event: MessageDeleteEvent) {
        broadcastToChat(
            chatId = event.chatId,
            message = OutgoingWebSocketMessage(
                type = OutgoingWebSocketMessageType.MESSAGE_DELETED,
                payload = objectMapper.writeValueAsString(
                    DeleteMessageDto(
                        chatId = event.chatId,
                        messageId = event.messageId
                    )
                )
            )
        )
    }


    /**
     * Sends an error response to a specific WebSocket connection.
     *
     * The error DTO is serialized as the payload of the standard outgoing
     * WebSocket message envelope.
     */
    private fun sendError(
        session: WebSocketSession,
        error: ErrorDto
    ) {
        val webSocketMessage = objectMapper.writeValueAsString(
            OutgoingWebSocketMessage(
                type = OutgoingWebSocketMessageType.ERROR,
                payload = objectMapper.writeValueAsString(error)
            )
        )

        try {
            session.sendMessage(TextMessage(webSocketMessage))
        } catch (e: Exception) {
            logger.warn("Couldn't send error message", e)
        }
    }


    /**
     * Broadcasts profile picture changes to users who share at least one chat
     * with the user whose profile picture was updated.
     *
     * Collects the affected sessions across all of the user's chats and
     * uses a Set to avoid sending duplicate notifications to users who
     * share multiple chats.
     */
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onProfilePictureUpdated(event: ProfilePictureUpdatedEvent) {

        // Retrieve all chats associated with the updated user.
        val userChats = connectionLock.read {
            userChatIds[event.userId]?.toList() ?: emptyList()
        }

        val dto = ProfilePictureUpdateDto(
            userId = event.userId,
            newUrl = event.newUrl,
        )

        // Collect sessions from every shared chat.
        // A Set guarantees that each session receives the notification only once.
        val sessionIds = mutableSetOf<String>()

        userChats.forEach { chatId ->
            connectionLock.read {
                chatToSessions[chatId]?.let { sessions ->
                    sessionIds.addAll(sessions)
                }
            }
        }

        // Wrap the profile update DTO in the standard outgoing message envelope.
        val webSocketMessage = OutgoingWebSocketMessage(
            type = OutgoingWebSocketMessageType.PROFILE_PICTURE_UPDATED,
            payload = objectMapper.writeValueAsString(dto)
        )

        val messageJson = objectMapper.writeValueAsString(webSocketMessage)

        // Deliver the notification to all collected active sessions.
        sessionIds.forEach { sessionId ->
            val userSession = connectionLock.read {
                sessions[sessionId]
            } ?: return@forEach

            try {
                if (userSession.session.isOpen) {
                    userSession.session.sendMessage(TextMessage(messageJson))
                }
            } catch (e: Exception) {
                logger.error("Could not send profile picture update to session $sessionId", e)
            }
        }
    }


    /**
     * Broadcasts an outgoing WebSocket message to all sessions subscribed
     * to the specified chat.
     *
     * Resolves the users associated with the target sessions and delegates
     * delivery to sendToUser().
     */
    private fun broadcastToChat(chatId: ChatId, message: OutgoingWebSocketMessage) {

        // Take a snapshot of the sessions currently subscribed to this chat.
        val chatSessions = connectionLock.read {
            chatToSessions[chatId]?.toList() ?: emptyList()
        }

        chatSessions.forEach { sessionId ->
            val userSession = connectionLock.read {
                sessions[sessionId]
            } ?: return@forEach

            // Deliver the message to all active sessions of the session's user.
            sendToUser(
                userId = userSession.userId,
                message = message
            )
        }
    }


    /**
     * Processes and broadcasts a new chat message.
     *
     * Verifies that the authenticated sender belongs to the requested chat,
     * persists the message through ChatMessageService, and broadcasts the
     * saved message to all chat participants.
     *
     * The authenticated sender ID is supplied by the server, not the client.
     */
    private fun handleSendMessage(
        dto: SendMessageDto,
        senderId: UserId
    ) {

        // Retrieve the sender's cached chat memberships.
        val userChatIds = connectionLock.read {
            this@ChatWebSocketHandler.userChatIds[senderId]
        } ?: return

        // Prevent users from sending messages to chats they do not belong to.
        if (dto.chatId !in userChatIds) {
            return
        }

        // Persist the message before notifying other participants.
        val savedMessage = chatMessageService.sendMessage(
            chatId = dto.chatId,
            senderId = senderId,
            content = dto.content,
            messageId = dto.messageId
        )

        // Broadcast the persisted message, including server-generated data,
        // rather than broadcasting the original client request.
        broadcastToChat(
            dto.chatId,
            message = OutgoingWebSocketMessage(
                type = OutgoingWebSocketMessageType.NEW_MESSAGE,
                payload = objectMapper.writeValueAsString(savedMessage.toChatMessageDto())
            )
        )
    }


    /**
     * Sends an outgoing WebSocket message to every active connection
     * belonging to the specified user.
     *
     * Supports multiple simultaneous sessions, ensuring that messages
     * are delivered to all devices connected to the same account.
     */
    private fun sendToUser(userId: UserId, message: OutgoingWebSocketMessage) {

        // Retrieve the user's currently registered WebSocket sessions.
        val userSessions = connectionLock.read {
            userToSessions[userId] ?: emptySet()
        }

        userSessions.forEach { sessionId ->
            val userSession = connectionLock.read {
                sessions[sessionId] ?: return@forEach
            }

            if (userSession.session.isOpen) {
                try {
                    // Serialize the outgoing message envelope before sending it.
                    val messageJson = objectMapper.writeValueAsString(message)

                    userSession.session.sendMessage(TextMessage(messageJson))

                    logger.debug("Send message to user {}: {}", userId, messageJson)
                } catch (e: Exception) {
                    logger.error("Error while sending message to $userId", e)
                }
            }
        }
    }


    /**
     * Represents an authenticated WebSocket connection.
     *
     * Stores the associated user, the underlying WebSocket session,
     * and the timestamp of the most recently received Pong frame.
     *
     * An immutable data class allows connection health information
     * to be updated safely by replacing the existing instance.
     */
    private data class UserSession(
        val userId: UserId,
        val session: WebSocketSession,
        val lastPongTimestamp: Long = System.currentTimeMillis()
    )
}
