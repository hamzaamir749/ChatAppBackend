package com.backend.chirp.domain.event

import com.backend.chirp.domain.type.UserId


data class ProfilePictureUpdatedEvent(
    val userId: UserId,
    val newUrl: String?
)