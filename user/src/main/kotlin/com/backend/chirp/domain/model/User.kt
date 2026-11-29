package com.backend.chirp.domain.model

import com.backend.chirp.domain.type.UserId


data class User(
    val id: UserId,
    val username: String,
    val email: String,
    val hasEmailVerified: Boolean
)
