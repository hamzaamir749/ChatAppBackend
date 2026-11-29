package com.backend.chirp.api.exception_handling

import com.backend.chirp.domain.exception.EmailNotVerifiedException
import com.backend.chirp.domain.exception.InvalidCredentialsException
import com.backend.chirp.domain.exception.InvalidTokenException
import com.backend.chirp.domain.exception.PasswordHashingException
import com.backend.chirp.domain.exception.RateLimitException
import com.backend.chirp.domain.exception.SamePasswordException
import com.backend.chirp.domain.exception.UnauthorizedException
import com.backend.chirp.domain.exception.UserAlreadyExistsException
import com.backend.chirp.domain.exception.UserNotFoundException
import org.springframework.data.crossstore.ChangeSetPersister
import org.springframework.http.HttpStatus
import org.springframework.http.ResponseEntity
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.ResponseStatus
import org.springframework.web.bind.annotation.RestControllerAdvice


@RestControllerAdvice
class AuthExceptionHandler {
    @ExceptionHandler(UserAlreadyExistsException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun onUserAlreadyExists(
        e: UserAlreadyExistsException
    ) = mapOf("code" to "USER_EXISTS", "message" to e.message)


    @ExceptionHandler(UserNotFoundException::class)
    @ResponseStatus(HttpStatus.NOT_FOUND)
    fun onUserNotFound(
        e: UserNotFoundException
    ) = mapOf("code" to "USER_NOT_FOUND", "message" to e.message)

    @ExceptionHandler(UnauthorizedException::class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    fun onUnauthorized(
        e: UnauthorizedException
    ) = mapOf("code" to "UNAUTHORIZED", "message" to e.message)

    @ExceptionHandler(RateLimitException::class)
    @ResponseStatus(HttpStatus.TOO_MANY_REQUESTS)
    fun onRateLimitExceeded(
        e: RateLimitException
    ) = mapOf("code" to "RATE_LIMIT_EXCEEDED", "message" to e.message)

    @ExceptionHandler(SamePasswordException::class)
    @ResponseStatus(HttpStatus.CONFLICT)
    fun onSamePassword(
        e: SamePasswordException
    ) = mapOf("code" to "SAME_PASSWORD", "message" to e.message)

    @ExceptionHandler(InvalidCredentialsException::class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    fun onInvalidCredentials(
        e: InvalidCredentialsException
    ) = mapOf("code" to "INVALID_CREDENTIALS", "message" to e.message)


    @ExceptionHandler(InvalidTokenException::class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    fun onEmailNotVerified(
        e: InvalidTokenException
    ) = mapOf("code" to "EMAIL_NOT_VERIFIED", "message" to e.message)

    @ExceptionHandler(PasswordHashingException::class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    fun onPasswordHashingException(
        e: PasswordHashingException
    ) = mapOf("code" to "PASSWORD_HASHING_ISSUE", "message" to e.message)

    @ExceptionHandler(EmailNotVerifiedException::class)
    @ResponseStatus(HttpStatus.UNAUTHORIZED)
    fun onInvalidToken(
        e: EmailNotVerifiedException
    ) = mapOf("code" to "INVALID_TOKEN", "message" to e.message)

    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun onValidationException(e: MethodArgumentNotValidException): ResponseEntity<Map<String, Any>> {
        val errors = e.bindingResult.allErrors.map {
            it.defaultMessage ?: "Invalid Value"
        }
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
            .body(mapOf("code" to "VALIDATION_ERROR", "error" to errors))
    }
}