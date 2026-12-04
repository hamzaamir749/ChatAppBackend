
package com.backend.chirp.service

import com.backend.chirp.domain.exception.InvalidDeviceTokenException
import com.backend.chirp.domain.model.DeviceToken
import com.backend.chirp.domain.model.PushNotification
import com.backend.chirp.domain.type.ChatId
import com.backend.chirp.domain.type.UserId
import com.backend.chirp.infra.database.DeviceTokenEntity
import com.backend.chirp.infra.database.DeviceTokenRepository
import com.backend.chirp.infra.mappers.toDeviceToken
import com.backend.chirp.infra.mappers.toPlatformEntity
import com.backend.chirp.infra.push_notification.FirebasePushNotificationService
import jakarta.transaction.Transactional
import org.slf4j.LoggerFactory
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Service
import java.time.Duration
import java.time.Instant
import java.util.concurrent.ConcurrentSkipListMap

@Service
class PushNotificationService(
    private val deviceTokenRepository: DeviceTokenRepository,
    private val firebasePushNotificationService: FirebasePushNotificationService
) {

    companion object {
        // Defines the delay between retry attempts using an exponential-like backoff strategy.
        // Delays are increased progressively to avoid repeatedly hitting Firebase during temporary failures.
        private val RETRY_DELAYS_SECONDS = listOf(
            30L,
            60L,
            120L,
            300L,
            600L
        )

        // Maximum age of a notification retry before it is considered too old to deliver.
        const val MAX_RETRY_AGE_MINUTES = 30L
    }

    // Stores pending notification retries, indexed by their scheduled execution time in milliseconds.
    // ConcurrentSkipListMap keeps entries sorted by execution time and supports concurrent access.
    private val retryQueue = ConcurrentSkipListMap<Long, MutableList<RetryData>>()

    private val logger = LoggerFactory.getLogger(javaClass)

    /**
     * Registers a device token for a user.
     *
     * If the token already exists, its ownership is updated to the supplied user.
     * Otherwise, Firebase is used to validate the token before saving it.
     *
     * @throws InvalidDeviceTokenException if a new token is invalid.
     */
    @Transactional
    fun registerDevice(
        userId: UserId,
        token: String,
        platform: DeviceToken.Platform
    ): DeviceToken {
        // Check whether this device token has already been registered.
        val existing = deviceTokenRepository.findByToken(token)

        val trimmedToken = token.trim()

        // Validate only new tokens to avoid unnecessary Firebase validation
        // for tokens that are already registered.
        if (existing == null && !firebasePushNotificationService.isValidToken(trimmedToken)) {
            throw InvalidDeviceTokenException()
        }

        // Update the existing token's owner or create a new device token entity.
        val entity = if (existing != null) {
            deviceTokenRepository.save(
                existing.apply {
                    // Associate the existing device token with the current user.
                    this.userId = userId
                }
            )
        } else {
            deviceTokenRepository.save(
                DeviceTokenEntity(
                    userId = userId,
                    token = trimmedToken,
                    platform = platform.toPlatformEntity()
                )
            )
        }

        // Convert the database entity into a domain model before returning it.
        return entity.toDeviceToken()
    }

    /**
     * Unregisters a device by deleting its Firebase token from the database.
     *
     * Typically called when a user logs out or removes a device.
     */
    @Transactional
    fun unregisterDevice(token: String) {
        deviceTokenRepository.deleteByToken(token.trim())
    }

    /**
     * Sends push notifications to users when a new chat message is created.
     *
     * Retrieves all registered device tokens belonging to the recipients,
     * excludes the sender's devices, and creates a notification payload.
     */
    fun sendNewMessageNotifications(
        recipientUserIds: List<UserId>,
        senderUserId: UserId,
        senderUsername: String,
        message: String,
        chatId: ChatId
    ) {
        // Retrieve all registered device tokens belonging to the chat recipients.
        val deviceTokens = deviceTokenRepository.findByUserIdIn(recipientUserIds)

        // No notification is required when none of the recipients have registered devices.
        if (deviceTokens.isEmpty()) {
            logger.info("No device tokens found for $recipientUserIds")
            return
        }

        // Exclude the sender's devices so they do not receive their own message notification.
        val recipients = deviceTokens
            .filter { it.userId != senderUserId }
            .map { it.toDeviceToken() }

        // Construct the notification with the message details and additional data
        // that the client application can use to navigate to the relevant chat.
        val notification = PushNotification(
            title = "New message from $senderUsername",
            recipients = recipients,
            message = message,
            chatId = chatId,
            data = mapOf(
                "chatId" to chatId.toString(),
                "type" to "new_message"
            )
        )

        // Attempt immediate delivery and schedule retries for temporary failures.
        sendWithRetry(notification = notification)
    }

    /**
     * Sends a push notification through Firebase.
     *
     * Handles permanent and temporary delivery failures separately:
     * - Permanent failures: Remove invalid device tokens from the database.
     * - Temporary failures: Schedule another delivery attempt.
     * - Successful deliveries: Log the number of devices notified.
     *
     * @param notification The notification to send.
     * @param attempt Current retry attempt, starting at zero.
     */
    fun sendWithRetry(
        notification: PushNotification,
        attempt: Int = 0
    ) {
        // Send the notification to Firebase and receive delivery results.
        val result = firebasePushNotificationService.sendNotification(notification)

        // Permanently invalid tokens should be removed to prevent future delivery attempts.
        result.permanentFailures.forEach {
            deviceTokenRepository.deleteByToken(it.token)
        }

        // Retry only the devices that experienced temporary failures.
        // This avoids resending notifications to devices that already received them.
        if (result.temporaryFailures.isNotEmpty() && attempt < RETRY_DELAYS_SECONDS.size) {
            val retryNotification = notification.copy(
                recipients = result.temporaryFailures
            )

            // Schedule another attempt using the next configured retry delay.
            scheduleRetry(retryNotification, attempt + 1)
        }

        // Log successful deliveries for monitoring and debugging.
        if (result.succeeded.isNotEmpty()) {
            logger.info("Successfully sent notification to ${result.succeeded.size} devices")
        }
    }

    /**
     * Adds a failed notification to the retry queue.
     *
     * Each retry is scheduled using the configured delay for its attempt number.
     * Multiple retries scheduled for the same execution time are grouped together.
     *
     * @param notification Notification containing only the devices that failed temporarily.
     * @param attempt The next retry attempt number.
     */
    private fun scheduleRetry(
        notification: PushNotification,
        attempt: Int
    ) {
        // Get the delay for this retry attempt.
        // Use the last configured delay if the requested index exceeds the list.
        val delay = RETRY_DELAYS_SECONDS.getOrElse(attempt - 1) {
            RETRY_DELAYS_SECONDS.last()
        }

        // Calculate when this retry should be executed.
        val executeAt = Instant.now().plusSeconds(delay)
        val executeAtMillis = executeAt.toEpochMilli()

        // Preserve the original creation time so the total retry age can be checked.
        val retryData = RetryData(
            notification = notification,
            attempt = attempt,
            createdAt = Instant.now()
        )

        // Add the retry to the queue.
        // compute() makes the update atomic for the specified execution time.
        retryQueue.compute(executeAtMillis) { _, retries ->
            (retries ?: mutableListOf()).apply {
                add(retryData)
            }
        }

        logger.info("Scheduled retry $attempt for ${notification.id} in $delay seconds")
    }

    /**
     * Periodically processes notifications whose scheduled retry time has arrived.
     *
     * Runs every 15 seconds and:
     * - Retrieves retries that are due for execution.
     * - Removes them from the pending queue.
     * - Drops retries that exceed the maximum permitted age.
     * - Attempts to deliver the remaining notifications again.
     *
     * Individual retry failures are caught so that one failed notification
     * does not prevent other pending retries from being processed.
     */
    @Scheduled(fixedDelay = 15_000L)
    fun processRetries() {
        val now = Instant.now()
        val nowMillis = now.toEpochMilli()

        // Retrieve all retry entries scheduled for execution at or before the current time.
        val toProcess = retryQueue.headMap(nowMillis, true)

        // Exit early when there are no pending retries.
        if (toProcess.isEmpty()) {
            return
        }

        // Create a snapshot of the due entries before processing them.
        val entries = toProcess.entries.toList()

        entries.forEach { (timeMillis, retries) ->

            // Remove the current batch from the queue before processing it.
            retryQueue.remove(timeMillis)

            retries.forEach { retry ->
                try {
                    // Calculate how long this notification has been waiting for delivery.
                    val age = Duration.between(retry.createdAt, now)

                    // Discard notifications that have exceeded the maximum retry age.
                    if (age.toMinutes() > MAX_RETRY_AGE_MINUTES) {
                        logger.warn("Dropping old retry (${age.toMinutes()} old)")
                        return@forEach
                    }

                    // Attempt delivery again.
                    // If temporary failures remain, sendWithRetry schedules the next attempt.
                    sendWithRetry(
                        notification = retry.notification,
                        attempt = retry.attempt
                    )
                } catch (e: Exception) {
                    // Log unexpected errors without interrupting processing of other retries.
                    logger.warn("Error processing retry ${retry.notification.id}", e)
                }
            }
        }
    }

    /**
     * Represents a pending notification retry.
     *
     * @property notification Notification payload to retry.
     * @property attempt Current retry attempt number.
     * @property createdAt Time when this retry was initially scheduled.
     */
    private data class RetryData(
        val notification: PushNotification,
        val attempt: Int,
        val createdAt: Instant
    )
}
