package com.backend.chirp.api.dto.ws

import com.backend.chirp.domain.type.UserId

data class ProfilePictureUpdateDto(
    val userId: UserId,
    val newUrl: String?
)