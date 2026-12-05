package com.jvmvstv_v.back.notification.service

import com.jvmvstv_v.back.common.CurrentUser
import com.jvmvstv_v.back.notification.model.Notification
import com.jvmvstv_v.back.notification.model.NotificationType
import com.jvmvstv_v.back.notification.repository.NotificationRepository
import com.jvmvstv_v.back.notification.websocket.NotificationSocketRegistry
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import java.util.UUID

@Service
class NotificationServiceImpl(
    private val notificationRepository: NotificationRepository,
    private val notificationSocketRegistry: NotificationSocketRegistry,
) : NotificationService {
    private val logger = LoggerFactory.getLogger(NotificationServiceImpl::class.java)

    // The row is written in the caller's transaction, but the websocket push waits until that
    // transaction commits: pushing earlier would announce a notification that a rollback then
    // erases, or reach a client that refetches before the row is visible.
    override fun notify(userId: UUID, type: NotificationType, title: String, body: String?, subjectId: UUID?) {
        val notification = notificationRepository.insert(userId, type, title, body, subjectId)
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(object : TransactionSynchronization {
                override fun afterCommit() = push(userId, notification)
            })
            logger.info("Notification {} ({}) stored for user {}; push deferred until commit", notification.id, type, userId)
        } else {
            push(userId, notification)
        }
    }

    private fun push(userId: UUID, notification: Notification) {
        // The data is already committed; a failed push must not turn the request into an error.
        try {
            val delivered = notificationSocketRegistry.send(userId, notification)
            logger.info("Notification {} pushed to {} open connection(s) of user {}", notification.id, delivered, userId)
        } catch (ex: Exception) {
            logger.warn("Pushing notification {} to user {} failed: {}", notification.id, userId, ex.message)
        }
    }

    override fun myNotifications(unreadOnly: Boolean): List<Notification> =
        notificationRepository.findForUser(CurrentUser.id, unreadOnly)

    override fun unreadCount(): Int = notificationRepository.countUnread(CurrentUser.id)

    override fun markRead(id: UUID): Notification = notificationRepository.markRead(id, CurrentUser.id)
}
