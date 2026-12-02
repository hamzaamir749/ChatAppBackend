package com.backend.chirp.api.util


import com.backend.chirp.domain.exception.UnauthorizedException
import com.backend.chirp.domain.type.UserId
import org.springframework.security.core.context.SecurityContextHolder


val requestUserId: UserId
    get() = SecurityContextHolder.getContext().authentication?.principal as? UserId ?: throw UnauthorizedException()