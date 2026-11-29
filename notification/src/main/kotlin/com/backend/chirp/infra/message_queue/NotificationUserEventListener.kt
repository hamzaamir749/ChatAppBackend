package com.backend.chirp.infra.message_queue

import com.backend.chirp.domain.events.user.UserEvent
import org.springframework.amqp.rabbit.annotation.RabbitListener
import org.springframework.stereotype.Component


@Component
class NotificationUserEventListener {

    @RabbitListener(queues = [MessageQueues.NOTIFICATION_USER_EVENTS])
    fun handleUserEvent(event: UserEvent) {
        when (event) {
            is UserEvent.Created -> {
                println("User created: ${event.username}")
            }

            is UserEvent.RequestResendVerification -> {
                println("Request resend verification")
            }

            is UserEvent.RequestResetPassword -> {
                println("Request reset password")
            }

            else -> Unit
        }
    }
}