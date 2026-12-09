package com.jvmvstv_v.back.user.service

import com.jvmvstv_v.back.common.AuthException
import com.jvmvstv_v.back.common.CurrentUser
import com.jvmvstv_v.back.common.SecureTokenGenerator
import com.jvmvstv_v.back.common.runAfterCommit
import com.jvmvstv_v.back.image.model.ImageOwnerType
import com.jvmvstv_v.back.image.service.ImageService
import com.jvmvstv_v.back.user.email.EmailGateway
import com.jvmvstv_v.back.user.model.LoginInput
import com.jvmvstv_v.back.user.model.OauthProvider
import com.jvmvstv_v.back.user.model.RegisterInput
import com.jvmvstv_v.back.user.model.UpdateProfileInput
import com.jvmvstv_v.back.user.model.User
import com.jvmvstv_v.back.user.model.UserRole
import com.jvmvstv_v.back.user.model.UserStatus
import com.jvmvstv_v.back.user.repository.UserRepository
import org.slf4j.LoggerFactory
import org.springframework.dao.DuplicateKeyException
import org.springframework.security.crypto.password.PasswordEncoder
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Duration
import java.time.OffsetDateTime
import java.util.UUID
import kotlin.random.Random

private val TOKEN_LIFETIME: Duration = Duration.ofHours(1)
private val VERIFICATION_CODE_LIFETIME: Duration = Duration.ofHours(24)
private const val MAX_VERIFICATION_ATTEMPTS = 5

@Service
class UserServiceImpl(
    private val userRepository: UserRepository,
    private val passwordEncoder: PasswordEncoder,
    private val imageService: ImageService,
    private val emailGateway: EmailGateway,
) : UserService {
    private val logger = LoggerFactory.getLogger(UserServiceImpl::class.java)

    override fun currentUser(): User? = CurrentUser.idOrNull?.let { userRepository.findById(it) }

    override fun findById(id: UUID): User? = userRepository.findById(id)

    override fun updateProfile(input: UpdateProfileInput): User {
        input.nickname?.let { validateNickname(it, CurrentUser.id) }
        return try {
            userRepository.update(CurrentUser.id, input)
        } catch (ex: DuplicateKeyException) {
            throw AuthException("This nickname is already taken")
        }
    }

    private fun validateNickname(nickname: String, userId: UUID) {
        if (nickname.trim().length < 3) throw AuthException("Nickname must be at least 3 characters")
        if (nickname.length > 50) throw AuthException("Nickname must be at most 50 characters")
        if (userRepository.existsByNickname(nickname, userId)) {
            throw AuthException("This nickname is already taken")
        }
    }

    @Transactional
    override fun replaceAvatar(mimeType: String, imageBase64: String): User {
        val userId = CurrentUser.id
        val previousAvatarImageId = userRepository.findAvatarImageIdForUpdate(userId)
        val image = imageService.store(ImageOwnerType.USER_AVATAR, userId, mimeType, imageBase64)
        val updated = userRepository.setAvatarImage(userId, image.id)
        previousAvatarImageId?.let { imageService.delete(it) }
        return updated
    }

    @Transactional
    override fun register(input: RegisterInput): User {
        userRepository.lockEmail(input.email)
        validateRegistration(input)
        val passwordHash = passwordEncoder.encode(input.password) ?: error("Password hashing failed")
        val user = try {
            userRepository.create(input, passwordHash)
        } catch (ex: DuplicateKeyException) {
            throw AuthException("Email or nickname is already taken")
        }
        issueVerificationCode(user.id, user.email)
        logger.info("Registered user {}", user.id)
        return user.copy(authToken = issueToken(user.id))
    }

    override fun login(input: LoginInput): User {
        val credentials = userRepository.findCredentialsByEmailOrNickname(input.email)
        if (credentials == null) {
            logger.info("Login rejected: no account matches the given email/username")
            throw AuthException("Invalid email/username or password")
        }
        val passwordHash = credentials.passwordHash
        if (passwordHash == null || !passwordEncoder.matches(input.password, passwordHash)) {
            logger.info("Login rejected for user {}: {}", credentials.id, if (passwordHash == null) "account has no password" else "wrong password")
            throw AuthException("Invalid email/username or password")
        }
        val user = userRepository.findById(credentials.id) ?: error("User ${credentials.id} not found")
        requireActiveStatus(user)
        logger.info("User {} logged in", user.id)
        return user.copy(authToken = issueToken(user.id))
    }

    @Transactional
    override fun loginWithOauth(
        provider: OauthProvider,
        providerUserId: String,
        email: String,
        suggestedNickname: String?,
    ): User {
        userRepository.lockEmail(email)
        val linkedUserId = userRepository.findUserIdByOauthAccount(provider, providerUserId)
        val userId = when {
            linkedUserId != null -> linkedUserId
            else -> {
                val existingId = userRepository.findCredentialsByEmail(email)?.id
                if (existingId != null) {
                    userRepository.linkOauthAccount(existingId, provider, providerUserId, email)
                    logger.info("Linked {} sign-in to existing user {}", provider, existingId)
                    existingId
                } else {
                    val created = userRepository.createOauthUser(
                        nickname = uniqueNickname(email, suggestedNickname),
                        email = email,
                        provider = provider,
                        providerUserId = providerUserId,
                    )
                    logger.info("Created user {} from {} sign-in", created.id, provider)
                    return created.copy(authToken = issueToken(created.id))
                }
            }
        }
        val user = userRepository.findById(userId) ?: error("User $userId not found")
        requireActiveStatus(user)
        logger.info("User {} signed in with {}", user.id, provider)
        return user.copy(authToken = issueToken(user.id))
    }

    override fun logout() {
        val userId = CurrentUser.id
        CurrentUser.token?.let { userRepository.deleteSession(it) }
        logger.info("User {} logged out of one session", userId)
    }

    private fun requireActiveStatus(user: User) {
        when (user.status) {
            UserStatus.DELETED -> {
                logger.info("Sign-in rejected for user {}: account is deleted", user.id)
                throw AuthException("This account has been deleted")
            }
            UserStatus.SUSPENDED -> {
                logger.info("Sign-in rejected for user {}: account is suspended", user.id)
                throw AuthException("This account has been suspended")
            }
            UserStatus.ACTIVE -> Unit
        }
    }

    override fun confirmEmail(code: String): User {
        val userId = CurrentUser.id
        val attempt = userRepository.consumeEmailVerificationAttempt(userId, MAX_VERIFICATION_ATTEMPTS)
            ?: if (userRepository.findEmailVerificationCode(userId) != null) {
                throw AuthException("Too many incorrect attempts -- request a new code")
            } else {
                throw AuthException("No verification code is pending")
            }
        if (OffsetDateTime.now().isAfter(attempt.expiresAt)) {
            throw AuthException("This code has expired -- request a new one")
        }
        if (attempt.code != code) {
            val left = MAX_VERIFICATION_ATTEMPTS - attempt.attempt
            if (left == 0) throw AuthException("Incorrect code. No attempts left -- request a new code")
            throw AuthException("Incorrect code. $left attempt(s) left")
        }
        userRepository.markEmailVerified(userId)
        logger.info("User {} verified their email", userId)
        return userRepository.findById(userId) ?: error("User $userId not found")
    }

    override fun resendVerificationCode() {
        val userId = CurrentUser.id
        val user = userRepository.findById(userId) ?: error("User $userId not found")
        if (user.emailVerifiedAt != null) throw AuthException("Your email is already verified")
        issueVerificationCode(userId, user.email)
        logger.info("Verification code re-issued for user {}", userId)
    }

    override fun listUsers(): List<User> {
        CurrentUser.requireModerator()
        return userRepository.findAll()
    }

    override fun setUserStatus(userId: UUID, status: UserStatus): User {
        CurrentUser.requireModerator()
        if (CurrentUser.role != UserRole.ADMIN) requireRegularUser(userId)
        val updated = userRepository.setStatus(userId, status)
        logger.info("User {} set status of user {} to {}", CurrentUser.id, userId, status)
        return updated
    }

    override fun setUserRole(userId: UUID, role: UserRole): User {
        CurrentUser.requireAdmin()
        val updated = userRepository.setRole(userId, role)
        logger.info("Admin {} set role of user {} to {}", CurrentUser.id, userId, role)
        return updated
    }

    private fun requireRegularUser(userId: UUID) {
        val user = userRepository.findById(userId) ?: throw AuthException("User not found")
        if (user.role != UserRole.USER) throw AuthException("Moderators can only manage regular users")
    }

    private fun issueVerificationCode(userId: UUID, email: String) {
        val code = Random.nextInt(0, 1_000_000).toString().padStart(6, '0')
        userRepository.setEmailVerificationCode(userId, code, OffsetDateTime.now().plus(VERIFICATION_CODE_LIFETIME))
        runAfterCommit("Sending the verification code to user $userId") { emailGateway.sendVerificationCode(email, code) }
        logger.debug("Verification code issued for user {}", userId)
    }

    private fun issueToken(userId: UUID): String {
        val token = SecureTokenGenerator.generate()
        userRepository.addSession(userId, token, OffsetDateTime.now().plus(TOKEN_LIFETIME))
        return token
    }

    private fun uniqueNickname(email: String, suggested: String?): String {
        val base = (suggested?.takeIf { it.isNotBlank() } ?: email.substringBefore('@'))
            .lowercase()
            .replace(Regex("[^a-z0-9._-]"), "")
            .let { if (it.length < 3) it.padEnd(3, '0') else it }
            .take(40)
        var candidate = base
        var attempt = 0
        while (userRepository.existsByEmailOrNickname(email, candidate)) {
            attempt++
            if (attempt > 10) error("Could not generate a unique nickname for $email")
            candidate = "$base${Random.nextInt(1000, 9999)}".take(50)
        }
        return candidate
    }

    private fun validateRegistration(input: RegisterInput) {
        if (!input.acceptedRules) throw AuthException("You must accept the community rules")
        if (input.password.length < 8) throw AuthException("Password must be at least 8 characters")
        if (userRepository.existsByEmailOrNickname(input.email, input.nickname)) {
            throw AuthException("Email or nickname is already taken")
        }
    }
}
