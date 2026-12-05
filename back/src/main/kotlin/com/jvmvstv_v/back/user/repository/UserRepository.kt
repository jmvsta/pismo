package com.jvmvstv_v.back.user.repository

import com.jvmvstv_v.back.common.AuthenticatedPrincipal
import com.jvmvstv_v.back.user.model.OauthProvider
import com.jvmvstv_v.back.user.model.RegisterInput
import com.jvmvstv_v.back.user.model.UpdateProfileInput
import com.jvmvstv_v.back.user.model.User
import com.jvmvstv_v.back.user.model.UserCredentials
import com.jvmvstv_v.back.user.model.UserRole
import com.jvmvstv_v.back.user.model.UserStatus
import java.time.OffsetDateTime
import java.util.UUID

interface UserRepository {
    fun findById(id: UUID): User?
    fun findAll(): List<User>
    fun update(id: UUID, input: UpdateProfileInput): User
    fun setAvatarImage(userId: UUID, imageId: UUID): User
    fun findAvatarImageIdForUpdate(userId: UUID): UUID?
    fun create(input: RegisterInput, passwordHash: String): User
    fun existsByEmailOrNickname(email: String, nickname: String): Boolean
    fun existsByNickname(nickname: String, excludingUserId: UUID): Boolean
    fun findCredentialsByEmail(email: String): UserCredentials?
    fun findCredentialsByEmailOrNickname(identifier: String): UserCredentials?
    fun addSession(userId: UUID, token: String, expiresAt: OffsetDateTime)
    fun deleteSession(token: String)
    fun findActiveUserByToken(token: String): AuthenticatedPrincipal?
    fun setEmailVerificationCode(userId: UUID, code: String, expiresAt: OffsetDateTime)
    fun findEmailVerificationCode(userId: UUID): Pair<String, OffsetDateTime>?
    fun consumeEmailVerificationAttempt(userId: UUID, maxAttempts: Int): EmailVerificationAttempt?
    fun lockEmail(email: String)
    fun markEmailVerified(userId: UUID)
    fun setStatus(userId: UUID, status: UserStatus): User
    fun setRole(userId: UUID, role: UserRole): User
    fun findUserIdByOauthAccount(provider: OauthProvider, providerUserId: String): UUID?
    fun linkOauthAccount(userId: UUID, provider: OauthProvider, providerUserId: String, email: String?)
    fun createOauthUser(nickname: String, email: String, provider: OauthProvider, providerUserId: String): User
}

data class EmailVerificationAttempt(val code: String, val expiresAt: OffsetDateTime, val attempt: Int)
