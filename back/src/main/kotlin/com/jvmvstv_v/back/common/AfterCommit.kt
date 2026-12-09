package com.jvmvstv_v.back.common

import org.slf4j.LoggerFactory
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager

private val logger = LoggerFactory.getLogger("com.jvmvstv_v.back.common.AfterCommit")

fun runAfterCommit(description: String, action: () -> Unit) {
    if (!TransactionSynchronizationManager.isSynchronizationActive()) {
        action()
        return
    }
    TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
        override fun afterCommit() {
            try {
                action()
            } catch (ex: Exception) {
                logger.warn("{} failed after commit: {}", description, ex.message)
            }
        }
    })
}
