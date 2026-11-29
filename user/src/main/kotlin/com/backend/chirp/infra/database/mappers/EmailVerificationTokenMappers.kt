package com.backend.chirp.infra.database.mappers

import com.backend.chirp.domain.model.EmailVerificationToken
import com.backend.chirp.infra.database.entities.EmailVerificationTokenEntity


fun EmailVerificationTokenEntity.toEmailVerificationToken(): EmailVerificationToken {
    return EmailVerificationToken(
        id = id,
        token = token,
        user = user.toUser()
    )
}