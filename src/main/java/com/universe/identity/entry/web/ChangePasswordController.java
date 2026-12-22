package com.universe.identity.entry.web;

import com.universe.identity.application.password.ChangePasswordService;
import com.universe.identity.infrastructure.security.AuthenticationSessionInvalidator;
import com.universe.shared.security.AuthenticatedEmailResolver;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.security.core.Authentication;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
public class ChangePasswordController {

    private final ChangePasswordService
            changePasswordService;

    private final AuthenticatedEmailResolver
            authenticatedEmailResolver;

    private final AuthenticationSessionInvalidator
            sessionInvalidator;

    @Autowired
    public ChangePasswordController(
            ChangePasswordService changePasswordService,
            AuthenticatedEmailResolver authenticatedEmailResolver,
            ObjectProvider<AuthenticationSessionInvalidator> sessionInvalidatorProvider
    ) {
        this(
                changePasswordService,
                authenticatedEmailResolver,
                sessionInvalidatorProvider != null
                        ? sessionInvalidatorProvider.getIfAvailable(AuthenticationSessionInvalidator::new)
                        : new AuthenticationSessionInvalidator()
        );
    }

    public ChangePasswordController(
            ChangePasswordService changePasswordService,
            AuthenticatedEmailResolver authenticatedEmailResolver
    ) {
        this(changePasswordService, authenticatedEmailResolver, new AuthenticationSessionInvalidator());
    }

    ChangePasswordController(
            ChangePasswordService changePasswordService,
            AuthenticatedEmailResolver authenticatedEmailResolver,
            AuthenticationSessionInvalidator sessionInvalidator
    ) {
        this.changePasswordService =
                changePasswordService;

        this.authenticatedEmailResolver =
                authenticatedEmailResolver;

        this.sessionInvalidator =
                sessionInvalidator != null
                        ? sessionInvalidator
                        : new AuthenticationSessionInvalidator();
    }

    @PostMapping("/profile/password")
    public String changePassword(
            @RequestParam("currentPassword")
            String currentPassword,

            @RequestParam("newPassword")
            String newPassword,

            @RequestParam("confirmNewPassword")
            String confirmNewPassword,

            Authentication authentication,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirectAttributes
    ) {
        try {
            String email =
                    authenticatedEmailResolver.require(
                            authentication
                    );

            changePasswordService.changePassword(
                    email,
                    currentPassword,
                    newPassword,
                    confirmNewPassword
            );

            logoutCurrentSession(
                    request,
                    response,
                    authentication
            );

            return "redirect:/login?passwordChanged";

        } catch (IllegalArgumentException
                 | IllegalStateException exception) {

            redirectAttributes.addFlashAttribute(
                    "passwordErrorMessage",
                    exception.getMessage()
            );

            redirectAttributes.addFlashAttribute(
                    "openPasswordModal",
                    true
            );

            return "redirect:/profile";
        }
    }

    private void logoutCurrentSession(
            HttpServletRequest request,
            HttpServletResponse response,
            Authentication authentication
    ) {
        new SecurityContextLogoutHandler()
                .logout(
                        request,
                        response,
                        authentication
                );

        sessionInvalidator.invalidateCurrentSessionAndCookies(
                request,
                response
        );
    }
}