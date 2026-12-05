package com.jvmvstv_v.back.matching.service

import com.jvmvstv_v.back.common.AuthException
import com.jvmvstv_v.back.common.CurrentUser
import com.jvmvstv_v.back.matching.model.PenPalConnection
import com.jvmvstv_v.back.matching.model.PenPalRequest
import com.jvmvstv_v.back.matching.model.PenPalRequestSource
import com.jvmvstv_v.back.matching.model.PenPalRequestStatus
import com.jvmvstv_v.back.matching.model.SuggestedProfile
import com.jvmvstv_v.back.matching.model.UserMatch
import com.jvmvstv_v.back.matching.repository.MatchingRepository
import com.jvmvstv_v.back.notification.model.NotificationType
import com.jvmvstv_v.back.notification.service.NotificationService
import com.jvmvstv_v.back.user.model.UserRole
import com.jvmvstv_v.back.user.model.UserStatus
import com.jvmvstv_v.back.user.repository.UserRepository
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.util.UUID

private const val DEFAULT_SUGGESTED_PROFILES_LIMIT = 20

@Service
class MatchingServiceImpl(
    private val matchingRepository: MatchingRepository,
    private val notificationService: NotificationService,
    private val userRepository: UserRepository,
) : MatchingService {
    private val logger = LoggerFactory.getLogger(MatchingServiceImpl::class.java)

    @Transactional(readOnly = true)
    override fun myMatches(limit: Int?): List<UserMatch> =
        matchingRepository.findMatchesForUser(CurrentUser.id, limit)

    @Transactional(readOnly = true)
    override fun penPalRequests(status: PenPalRequestStatus?): List<PenPalRequest> =
        matchingRepository.findRequestsForUser(CurrentUser.id, status)

    @Transactional(readOnly = true)
    override fun myConnections(): List<PenPalConnection> =
        matchingRepository.findConnectionsForUser(CurrentUser.id)

    @Transactional
    override fun sendPenPalRequest(addresseeId: UUID, message: String?): PenPalRequest {
        val requesterId = CurrentUser.id
        if (addresseeId == requesterId) throw AuthException("You can't send a pen pal request to yourself")
        val addressee = userRepository.findById(addresseeId) ?: throw AuthException("User not found")
        if (addressee.status != UserStatus.ACTIVE) throw AuthException("This user can't receive pen pal requests")
        matchingRepository.lockPair(requesterId, addresseeId)
        if (matchingRepository.isConnected(requesterId, addresseeId)) {
            throw AuthException("You're already pen pals with this person")
        }
        val pendingWithThem = matchingRepository.findRequestsForUser(requesterId, PenPalRequestStatus.PENDING)
        if (pendingWithThem.any { it.requester.id == requesterId && it.addressee.id == addresseeId }) {
            throw AuthException("You already have a pending request to this person")
        }
        val incomingFromThem = pendingWithThem.find { it.requester.id == addresseeId && it.addressee.id == requesterId }
        if (incomingFromThem != null) {
            logger.info(
                "User {} reached out to user {} who had already reached out to them (request {}); accepting it",
                requesterId, addresseeId, incomingFromThem.id,
            )
            return respondToPenPalRequest(incomingFromThem.id, true)
        }
        val request = matchingRepository.createRequest(requesterId, addresseeId, message)
        logger.info("Pen pal request {} created: user {} -> user {}", request.id, requesterId, addresseeId)
        notificationService.notify(
            addresseeId,
            NotificationType.PEN_PAL_REQUEST,
            "New pen pal request",
            "${request.requester.nickname} wants to connect",
            subjectId = requesterId,
        )
        return request
    }

    @Transactional
    override fun respondToPenPalRequest(id: UUID, accept: Boolean): PenPalRequest {
        val request = matchingRepository.findRequestById(id) ?: error("Pen pal request $id not found")
        if (request.addressee.id != CurrentUser.id) {
            throw AuthException("Only the addressee can respond to this request")
        }
        matchingRepository.lockPair(request.requester.id, request.addressee.id)
        if (accept && matchingRepository.isConnected(request.requester.id, request.addressee.id)) {
            throw AuthException("You're already pen pals with this person")
        }
        val updated = matchingRepository.respondToRequest(id, accept)
            ?: throw AuthException("This request is no longer pending")
        logger.info(
            "Pen pal request {} {} by user {} (requester {})",
            id, if (accept) "accepted, connection created" else "declined", CurrentUser.id, request.requester.id,
        )
        if (accept) {
            notificationService.notify(
                request.requester.id,
                NotificationType.PEN_PAL_ACCEPTED,
                "New pen pal accepted",
                "${request.addressee.nickname} accepted your pen pal request",
                subjectId = request.addressee.id,
            )
        }
        return updated
    }

    override fun cancelPenPalRequest(id: UUID): PenPalRequest {
        val request = matchingRepository.findRequestById(id) ?: error("Pen pal request $id not found")
        if (request.requester.id != CurrentUser.id) {
            throw AuthException("Only the requester can cancel this request")
        }
        val cancelled = matchingRepository.cancelRequest(id)
            ?: throw AuthException("This request is no longer pending")
        logger.info("Pen pal request {} cancelled by its requester {}", id, CurrentUser.id)
        return cancelled
    }

    override fun endConnection(id: UUID): PenPalConnection {
        val connection = matchingRepository.findConnectionById(id) ?: error("Pen pal connection $id not found")
        if (connection.userA.id != CurrentUser.id && connection.userB.id != CurrentUser.id) {
            throw AuthException("Only a member of this connection can end it")
        }
        val ended = matchingRepository.endConnection(id, CurrentUser.id)
            ?: throw AuthException("This connection has already ended")
        logger.info("Connection {} between users {} and {} ended by user {}", id, connection.userA.id, connection.userB.id, CurrentUser.id)
        return ended
    }

    @Transactional(readOnly = true)
    override fun suggestedProfiles(search: String?, limit: Int?, offset: Int?): List<SuggestedProfile> =
        matchingRepository.findSuggestedProfiles(
            CurrentUser.id,
            search,
            limit ?: DEFAULT_SUGGESTED_PROFILES_LIMIT,
            offset ?: 0,
        )

    @Transactional(readOnly = true)
    override fun hiddenProfiles(limit: Int?, offset: Int?): List<SuggestedProfile> =
        matchingRepository.findHiddenProfiles(
            CurrentUser.id,
            limit ?: DEFAULT_SUGGESTED_PROFILES_LIMIT,
            offset ?: 0,
        )

    override fun hideProfile(userId: UUID) {
        if (userId == CurrentUser.id) throw AuthException("You can't hide your own profile")
        userRepository.findById(userId) ?: throw AuthException("User not found")
        matchingRepository.hideProfile(CurrentUser.id, userId)
        logger.info("User {} hid the profile of user {}", CurrentUser.id, userId)
    }

    @Transactional(readOnly = true)
    override fun pendingIncomingRequestCount(): Int = matchingRepository.countPendingIncomingRequests(CurrentUser.id)

    @Transactional
    override fun requestLetterFromModerators(): Boolean {
        val requesterId = CurrentUser.id
        val requester = userRepository.findById(requesterId) ?: error("User $requesterId not found")
        val moderators = userRepository.findAll()
            .filter { it.role == UserRole.MODERATOR && it.status == UserStatus.ACTIVE && it.id != requesterId }
        if (moderators.isEmpty()) {
            logger.warn("User {} asked for a letter but no active user has the MODERATOR role; nothing was sent", requesterId)
        }
        var reached = 0
        moderators.forEach { moderator ->
            matchingRepository.lockPair(requesterId, moderator.id)
            if (matchingRepository.isConnected(requesterId, moderator.id)) {
                logger.debug("User {} is already connected to moderator {}; skipping", requesterId, moderator.id)
                return@forEach
            }
            // read after taking the lock, so a concurrent call's request is visible
            val existingPending = matchingRepository.findRequestsForUser(requesterId, PenPalRequestStatus.PENDING).find {
                (it.requester.id == requesterId && it.addressee.id == moderator.id) ||
                    (it.requester.id == moderator.id && it.addressee.id == requesterId)
            }
            val request = existingPending
                ?: matchingRepository.createRequest(
                    requesterId,
                    moderator.id,
                    "Send me a letter — I'd love a handwritten letter from a moderator.",
                    PenPalRequestSource.MODERATOR_LETTER_REQUEST,
                )
            matchingRepository.respondToRequest(request.id, true)
                ?: error("Pen pal request ${request.id} stopped being pending while its pair was locked")
            notificationService.notify(
                moderator.id,
                NotificationType.PEN_PAL_REQUEST,
                "Someone wants a letter",
                "${requester.nickname} asked to be sent a letter",
                subjectId = requesterId,
            )
            reached++
        }
        logger.info(
            "User {} asked for a letter: connected with {} of {} moderator(s)",
            requesterId, reached, moderators.size,
        )
        return true
    }
}
