package com.jvmvstv_v.back.letters.repository

import com.jvmvstv_v.back.letters.model.CreateLetterInput
import com.jvmvstv_v.back.letters.model.Letter
import com.jvmvstv_v.back.letters.model.LetterFeedback
import com.jvmvstv_v.back.letters.model.LetterStatus
import com.jvmvstv_v.back.letters.model.SubmitLetterFeedbackInput
import java.util.UUID

interface LetterRepository {
    fun findById(id: UUID): Letter?
    fun findForConnection(connectionId: UUID): List<Letter>
    fun findSentByUser(userId: UUID): List<Letter>
    fun findReceivedByUser(userId: UUID): List<Letter>
    fun countPendingIncoming(recipientId: UUID): Int
    fun countSentByUser(userId: UUID): Int
    fun create(senderId: UUID, input: CreateLetterInput): Letter

    /**
     * Deletes the letter only while it is still in one of [onlyIfStatusIn]. The status check is
     * part of the DELETE itself, so a concurrent status change (e.g. the recipient confirming
     * delivery) can't slip in between check and delete. False when nothing was deleted.
     */
    fun delete(id: UUID, onlyIfStatusIn: Set<LetterStatus>): Boolean

    /**
     * Moves the letter to [status] and records a status event, but only if it is currently in
     * one of [from] -- checked by the UPDATE itself, so of two concurrent identical transitions
     * only one wins. Null when the letter wasn't in an allowed state (or doesn't exist).
     */
    fun updateStatus(id: UUID, from: Set<LetterStatus>, status: LetterStatus, location: String?, note: String?): Letter?
    fun submitFeedback(raterId: UUID, input: SubmitLetterFeedbackInput): LetterFeedback
}
