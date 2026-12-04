package com.backend.chirp.domain.exception

class StorageException(
    override val message: String?
): RuntimeException(message ?: "Unable to store file")