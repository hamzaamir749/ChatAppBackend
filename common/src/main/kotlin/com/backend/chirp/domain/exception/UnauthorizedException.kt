package com.backend.chirp.domain.exception

class UnauthorizedException(

) : RuntimeException("Missing auth details")