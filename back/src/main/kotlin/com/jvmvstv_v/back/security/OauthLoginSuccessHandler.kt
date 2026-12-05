package com.jvmvstv_v.back.security

import com.jvmvstv_v.back.user.model.OauthProvider
import com.jvmvstv_v.back.user.service.UserService
import jakarta.servlet.http.HttpServletRequest
import jakarta.servlet.http.HttpServletResponse
import org.springframework.security.core.Authentication
import org.springframework.security.oauth2.core.oidc.user.OidcUser
import org.springframework.security.web.authentication.AuthenticationSuccessHandler
import org.springframework.stereotype.Component

@Component
class OauthLoginSuccessHandler(
    private val userService: UserService,
) : AuthenticationSuccessHandler {
    override fun onAuthenticationSuccess(
        request: HttpServletRequest,
        response: HttpServletResponse,
        authentication: Authentication,
    ) {
        val oidcUser = authentication.principal as OidcUser
        val email = oidcUser.email ?: error("Google account has no email")
        val subject = oidcUser.subject ?: error("Google account has no subject")
        val user = userService.loginWithOauth(
            provider = OauthProvider.GOOGLE,
            providerUserId = subject,
            email = email,
            suggestedNickname = oidcUser.givenName ?: oidcUser.fullName,
        )
        response.sendRedirect("/oauth-callback?token=${user.authToken}")
    }
}
