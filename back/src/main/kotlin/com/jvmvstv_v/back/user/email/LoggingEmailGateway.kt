package com.jvmvstv_v.back.user.email

import org.slf4j.LoggerFactory
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression
import org.springframework.stereotype.Component

@Component
@ConditionalOnExpression("'\${app.email.resend.api-key:}'.isBlank()")
class LoggingEmailGateway : EmailGateway {
    private val logger = LoggerFactory.getLogger(LoggingEmailGateway::class.java)

    override fun sendVerificationCode(email: String, code: String) {
        logger.info("Verification code for {}: {}", email, code)
    }
}
