package com.backend.chirp.infra.message_queue

import com.backend.chirp.domain.events.ChirpEvent
import org.springframework.amqp.core.MessageProperties
import org.springframework.amqp.support.converter.DefaultJacksonJavaTypeMapper
import org.springframework.amqp.support.converter.JacksonJavaTypeMapper
import tools.jackson.databind.JavaType

class ChirpEventTypeMapper : DefaultJacksonJavaTypeMapper() {

    init {
        setTrustedPackages("*") // the package check is replaced by the type check below
        typePrecedence = JacksonJavaTypeMapper.TypePrecedence.TYPE_ID
    }

    override fun toJavaType(properties: MessageProperties): JavaType {
        val type = super.toJavaType(properties)
        require(ChirpEvent::class.java.isAssignableFrom(type.rawClass)) {
            "Refusing to deserialize non-ChirpEvent type: ${type.rawClass.name}"
        }
        return type
    }
}