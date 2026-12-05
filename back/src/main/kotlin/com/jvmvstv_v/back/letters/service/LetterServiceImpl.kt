package com.jvmvstv_v.back.letters.service

import com.jvmvstv_v.back.badges.service.LetterRankBadgeService
import com.jvmvstv_v.back.common.AuthException
import com.jvmvstv_v.back.common.CurrentUser
import com.jvmvstv_v.back.letters.model.CreateLetterInput
import com.jvmvstv_v.back.letters.model.Letter
import com.jvmvstv_v.back.letters.model.LetterFeedback
import com.jvmvstv_v.back.letters.model.LetterStatus
import com.jvmvstv_v.back.letters.model.SubmitLetterFeedbackInput
import com.jvmvstv_v.back.letters.repository.LetterRepository
import com.jvmvstv_v.back.matching.repository.MatchingRepository
import com.jvmvstv_v.back.notification.model.NotificationType
import com.jvmvstv_v.back.notification.service.NotificationService
import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

private val IN_PROGRESS_STATUSES = setOf(LetterStatus.DRAFT, LetterStatus.SENT, LetterStatus.IN_TRANSIT)
private val AWAITING_DELIVERY = setOf(LetterStatus.SENT, LetterStatus.IN_TRANSIT)

// What the sender may do through updateLetterStatus: target status -> statuses it may come from.
// SENT only happens in createLetter, DELIVERED only through the recipient's confirmDelivery, and
// nothing goes back to DRAFT or leaves DELIVERED/LOST. IN_TRANSIT -> IN_TRANSIT adds a tracking
// event (e.g. a new location) without changing the status.
private val SENDER_TRANSITIONS: Map<LetterStatus, Set<LetterStatus>> = mapOf(
    LetterStatus.IN_TRANSIT to setOf(LetterStatus.SENT, LetterStatus.IN_TRANSIT),
    LetterStatus.LOST to setOf(LetterStatus.SENT, LetterStatus.IN_TRANSIT),
)

@Service
class LetterServiceImpl(
    private val letterRepository: LetterRepository,
    private val matchingRepository: MatchingRepository,
    private val letterRankBadgeService: LetterRankBadgeService,
    private val notificationService: NotificationService,
) : LetterService {
    private val logger = LoggerFactory.getLogger(LetterServiceImpl::class.java)

    /** Only the sender and the recipient can see a letter; for anyone else it doesn't exist. */
    @Transactional(readOnly = true)
    override fun findById(id: UUID): Letter? {
        val me = CurrentUser.id
        return letterRepository.findById(id)?.takeIf { it.sender.id == me || it.recipient.id == me }
    }

    @Transactional(readOnly = true)
    override fun forConnection(connectionId: UUID): List<Letter> {
        val connection = matchingRepository.findConnectionById(connectionId) ?: return emptyList()
        val me = CurrentUser.id
        if (connection.userA.id != me && connection.userB.id != me) {
            throw AuthException("You can only see letters of your own pen pal connections")
        }
        return letterRepository.findForConnection(connectionId)
    }

    @Transactional(readOnly = true)
    override fun sentLetters(): List<Letter> = letterRepository.findSentByUser(CurrentUser.id)

    @Transactional(readOnly = true)
    override fun receivedLetters(): List<Letter> = letterRepository.findReceivedByUser(CurrentUser.id)

    @Transactional(readOnly = true)
    override fun pendingIncomingLetterCount(): Int = letterRepository.countPendingIncoming(CurrentUser.id)

    // Draft insert, the SENT transition, its event, badges and the notification row commit
    // together; a failure anywhere leaves no half-sent draft behind.
    @Transactional
    override fun createLetter(input: CreateLetterInput): Letter {
        val senderId = CurrentUser.id
        val connection = matchingRepository.findConnectionById(input.connectionId)
            ?: error("Connection ${input.connectionId} not found")
        if (connection.endedAt != null) throw AuthException("This connection has ended")
        if (connection.userA.id != senderId && connection.userB.id != senderId) {
            throw AuthException("You can only send letters within your own pen pal connections")
        }
        val otherId = if (connection.userA.id == senderId) connection.userB.id else connection.userA.id
        if (input.recipientId != otherId) throw AuthException("Recipient must be the other person in this connection")
        val draft = letterRepository.create(senderId, input)
        val letter = changeStatus(draft.id, setOf(LetterStatus.DRAFT), LetterStatus.SENT, null, null)
            ?: error("Letter ${draft.id} left DRAFT before it was sent")
        logger.info("Letter {} sent by user {} to user {} in connection {}", letter.id, senderId, otherId, connection.id)
        return letter
    }

    @Transactional
    override fun updateStatus(id: UUID, status: LetterStatus, location: String?, note: String?): Letter {
        val letter = letterRepository.findById(id) ?: throw AuthException("Letter not found")
        if (letter.sender.id != CurrentUser.id) throw AuthException("Only the sender can update a letter's status")
        val allowedFrom = SENDER_TRANSITIONS[status]
            ?: throw AuthException("A letter can't be moved to $status this way")
        if (letter.status !in allowedFrom) throw AuthException("A letter can't go from ${letter.status} to $status")
        return changeStatus(id, allowedFrom, status, location, note)
            ?: throw AuthException("This letter was just changed by someone else; reload and try again")
    }

    @Transactional
    override fun confirmDelivery(id: UUID): Letter {
        val letter = letterRepository.findById(id) ?: error("Letter $id not found")
        if (letter.recipient.id != CurrentUser.id) throw AuthException("Only the recipient can mark a letter as received")
        if (letter.status !in AWAITING_DELIVERY) {
            throw AuthException("This letter isn't awaiting delivery confirmation")
        }
        val delivered = changeStatus(id, AWAITING_DELIVERY, LetterStatus.DELIVERED, null, null)
            // a concurrent confirm or cancel got there first
            ?: throw AuthException("This letter isn't awaiting delivery confirmation")
        logger.info("User {} marked letter {} as received", CurrentUser.id, id)
        return delivered
    }

    // One conditional DELETE: no transaction needed, the status check can't be overtaken.
    override fun cancelLetter(id: UUID): Boolean {
        val letter = letterRepository.findById(id) ?: error("Letter $id not found")
        if (letter.sender.id != CurrentUser.id) throw AuthException("Only the sender can cancel a letter")
        if (letter.status !in IN_PROGRESS_STATUSES) throw AuthException("This letter has already been delivered")
        if (!letterRepository.delete(id, IN_PROGRESS_STATUSES)) {
            // confirmed as delivered (or lost) between the check above and the delete
            throw AuthException("This letter has already been delivered")
        }
        logger.info("User {} cancelled letter {} (was {})", CurrentUser.id, id, letter.status)
        return true
    }

    // One INSERT: no transaction needed; letter_feedback.letter_id is UNIQUE, so a double submit
    // can't create two rows -- the second one gets a clear error instead of a 500.
    override fun submitFeedback(input: SubmitLetterFeedbackInput): LetterFeedback {
        val letter = letterRepository.findById(input.letterId) ?: throw AuthException("Letter not found")
        if (letter.recipient.id != CurrentUser.id) throw AuthException("Only the recipient can leave feedback on a letter")
        // DELIVERED is final, so this check can't be overtaken by a concurrent status change.
        if (letter.status != LetterStatus.DELIVERED) {
            throw AuthException("You can leave feedback once the letter has arrived")
        }
        val feedback = try {
            letterRepository.submitFeedback(CurrentUser.id, input)
        } catch (ex: DuplicateKeyException) {
            throw AuthException("You've already left feedback on this letter")
        }
        logger.info("User {} submitted feedback on letter {}", CurrentUser.id, input.letterId)
        return feedback
    }

    /** Status change plus its side effects; null when the letter wasn't in one of [from]. */
    private fun changeStatus(id: UUID, from: Set<LetterStatus>, status: LetterStatus, location: String?, note: String?): Letter? {
        val updated = letterRepository.updateStatus(id, from, status, location, note) ?: return null
        logger.info("Letter {} moved to {} (acting user {})", id, status, CurrentUser.idOrNull)
        letterRankBadgeService.awardForLetterCount(updated.sender.id, letterRepository.countSentByUser(updated.sender.id))
        notifyStatusChange(updated, status)
        return updated
    }

    private fun notifyStatusChange(letter: Letter, status: LetterStatus) {
        when (status) {
            LetterStatus.SENT -> notificationService.notify(
                letter.recipient.id,
                NotificationType.LETTER_SENT,
                "A letter is on its way",
                "${letter.sender.nickname} sent you a letter",
            )
            LetterStatus.DELIVERED -> notificationService.notify(
                letter.sender.id,
                NotificationType.LETTER_DELIVERED,
                "Your letter was delivered",
                "${letter.recipient.nickname} received your letter",
            )
            else -> Unit
        }
    }
}
