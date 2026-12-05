package com.jvmvstv_v.back.matching.repository

import com.jvmvstv_v.back.matching.model.PenPalConnection
import com.jvmvstv_v.back.matching.model.PenPalRequest
import com.jvmvstv_v.back.matching.model.PenPalRequestSource
import com.jvmvstv_v.back.matching.model.PenPalRequestStatus
import com.jvmvstv_v.back.matching.model.SuggestedProfile
import com.jvmvstv_v.back.matching.model.UserMatch
import java.util.UUID

interface MatchingRepository {
    fun findMatchesForUser(userId: UUID, limit: Int?): List<UserMatch>
    fun findRequestsForUser(userId: UUID, status: PenPalRequestStatus?): List<PenPalRequest>
    fun findConnectionsForUser(userId: UUID): List<PenPalConnection>
    fun findConnectionById(id: UUID): PenPalConnection?
    fun findRequestById(id: UUID): PenPalRequest?
    fun createRequest(
        requesterId: UUID,
        addresseeId: UUID,
        message: String?,
        source: PenPalRequestSource = PenPalRequestSource.STANDARD,
    ): PenPalRequest
    /**
     * Accepts (creating the connection) or declines the request, only while it is still PENDING:
     * the status check is part of the UPDATE, so of two concurrent responses -- or a response and
     * a cancel -- only one wins. Null when the request was no longer pending.
     */
    fun respondToRequest(id: UUID, accept: Boolean): PenPalRequest?

    /** Cancels the request only while it is still PENDING; null otherwise (see [respondToRequest]). */
    fun cancelRequest(id: UUID): PenPalRequest?

    /** Ends the connection only if it hasn't ended yet; null otherwise. */
    fun endConnection(id: UUID, endedById: UUID): PenPalConnection?

    /**
     * Serialises everything that concerns this pair of users until the current transaction ends
     * (a Postgres transaction-level advisory lock; the order of the two ids doesn't matter).
     * Must be called inside a transaction -- outside one the lock is released immediately.
     */
    fun lockPair(userAId: UUID, userBId: UUID)
    fun findSuggestedProfiles(userId: UUID, search: String?, limit: Int, offset: Int): List<SuggestedProfile>
    fun findHiddenProfiles(userId: UUID, limit: Int, offset: Int): List<SuggestedProfile>
    fun hideProfile(userId: UUID, hiddenUserId: UUID)
    fun isConnected(userAId: UUID, userBId: UUID): Boolean
    fun countPendingIncomingRequests(userId: UUID): Int
}
