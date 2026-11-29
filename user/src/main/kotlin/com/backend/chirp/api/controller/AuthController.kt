package com.backend.chirp.api.controller

import com.backend.chirp.api.config.IpRateLimit
import com.backend.chirp.api.dto.AuthenticatedUserDto
import com.backend.chirp.api.dto.ChangePasswordRequest
import com.backend.chirp.api.dto.EmailRequest
import com.backend.chirp.api.dto.LoginRequest
import com.backend.chirp.api.dto.RefreshRequest
import com.backend.chirp.api.dto.RegisterRequest
import com.backend.chirp.api.dto.ResetPasswordRequest
import com.backend.chirp.api.dto.UserDto
import com.backend.chirp.api.mappers.toAuthenticatedUserDto
import com.backend.chirp.api.mappers.toUserDto
import com.backend.chirp.api.util.requestUserId
import com.backend.chirp.infra.rate_limiting.EmailRateLimiter
import com.backend.chirp.service.AuthService
import com.backend.chirp.service.EmailVerificationService
import com.backend.chirp.service.PasswordResetService
import jakarta.validation.Valid
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RequestParam
import org.springframework.web.bind.annotation.RestController
import java.util.concurrent.TimeUnit


@RestController
@RequestMapping("/api/auth")
class AuthController(
    private val authService: AuthService,
    private val emailVerificationService: EmailVerificationService,
    private val passwordResetService: PasswordResetService,
    private val emailRateLimiter: EmailRateLimiter
) {

    @PostMapping("/register")
    @IpRateLimit(
        requests = 10,
        duration = 1L,
        unit = TimeUnit.HOURS
    )
    fun register(@Valid @RequestBody body: RegisterRequest): UserDto {
        return authService.register(
            email = body.email,
            username = body.username,
            password = body.password,
        ).toUserDto()
    }

    @PostMapping("/login")
    @IpRateLimit(
        requests = 10,
        duration = 1L,
        unit = TimeUnit.HOURS
    )
    fun login(@Valid @RequestBody body: LoginRequest): AuthenticatedUserDto {
        return authService.login(
            email = body.email,
            password = body.password
        ).toAuthenticatedUserDto()
    }

    @PostMapping("/refresh")
    @IpRateLimit(
        requests = 10,
        duration = 1L,
        unit = TimeUnit.HOURS
    )
    fun refreshToken(@RequestBody body: RefreshRequest): AuthenticatedUserDto {
        return authService.refresh(refreshToken = body.refreshToken).toAuthenticatedUserDto()
    }

    @PostMapping("/logout")
    fun logout(@RequestBody body: RefreshRequest) {
        return authService.logout(
            refreshToken = body.refreshToken
        )
    }

    @PostMapping("/resend-verification")
    @IpRateLimit(
        requests = 10,
        duration = 1L,
        unit = TimeUnit.HOURS
    )
    fun resendVerification(
        @Valid @RequestBody body: EmailRequest
    ) {
        //Email resend limit to three attempts 1,5 minutes and 24 hours
        emailRateLimiter.withRateLimit(email = body.email) {
            emailVerificationService.resendVerificationEmail(body.email)
        }

    }

    @GetMapping("/verify")
    fun verifyEmail(
        @RequestParam token: String
    ) {
        emailVerificationService
            .verifyEmail(token = token)

    }


    @PostMapping("/forgot-password")
    @IpRateLimit(
        requests = 10,
        duration = 1L,
        unit = TimeUnit.HOURS
    )
    fun forgotPassword(@Valid @RequestBody body: EmailRequest) {

        passwordResetService.requestPasswordReset(
            email = body.email
        )

    }

    @PostMapping("/reset-password")
    fun resetPassword(@Valid @RequestBody body: ResetPasswordRequest) {

        passwordResetService.resetPassword(
            token = body.token,
            newPassword = body.newPassword
        )

    }

    @PostMapping("/change-password")
    fun changePassword(@Valid @RequestBody body: ChangePasswordRequest) {

       passwordResetService.changePassword(
           userId = requestUserId,
           oldPassword = body.oldPassword,
           newPassword = body.newPassword
       )

    }


}