package com.universe.identity.entry.web;

import com.universe.identity.application.password.ResetPasswordService;
import com.universe.identity.infrastructure.security.AuthenticationSessionInvalidator;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.orm.ObjectOptimisticLockingFailureException;
import org.springframework.security.authentication.AnonymousAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.security.web.authentication.logout.SecurityContextLogoutHandler;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

@Controller
public class ResetPasswordPageController {

    private static final String DEFAULT_BACK_URL = "/home";
    private static final String INVALID_LINK_MESSAGE =
            "Liên kết đặt lại mật khẩu không hợp lệ hoặc đã hết hạn.";

    private final ResetPasswordService resetPasswordService;
    private final AuthenticationSessionInvalidator sessionInvalidator;

    @Autowired
    public ResetPasswordPageController(
            ResetPasswordService resetPasswordService,
            ObjectProvider<AuthenticationSessionInvalidator> sessionInvalidatorProvider
    ) {
        this(
                resetPasswordService,
                sessionInvalidatorProvider != null
                        ? sessionInvalidatorProvider.getIfAvailable(AuthenticationSessionInvalidator::new)
                        : new AuthenticationSessionInvalidator()
        );
    }

    public ResetPasswordPageController(
            ResetPasswordService resetPasswordService
    ) {
        this(resetPasswordService, new AuthenticationSessionInvalidator());
    }

    ResetPasswordPageController(
            ResetPasswordService resetPasswordService,
            AuthenticationSessionInvalidator sessionInvalidator
    ) {
        this.resetPasswordService = resetPasswordService;
        this.sessionInvalidator = sessionInvalidator != null
                ? sessionInvalidator
                : new AuthenticationSessionInvalidator();
    }

    @GetMapping("/reset-password")
    public String showResetPasswordPage(
            @RequestParam(name = "token", required = false) String token,
            HttpServletRequest request,
            Model model
    ) {
        IdentityPageController.materializeCsrfToken(request);
        model.addAttribute("backUrl", DEFAULT_BACK_URL);

        boolean valid = token != null
                && !token.isBlank()
                && resetPasswordService.isTokenValid(token);

        if (!valid) {
            model.addAttribute("authMode", "reset-invalid");
            if (!model.containsAttribute("errorMessage")) {
                model.addAttribute("errorMessage", INVALID_LINK_MESSAGE);
            }
            return "identity/reset-password-invalid";
        }

        model.addAttribute("authMode", "reset-valid");
        model.addAttribute("token", token);
        return "identity/reset-password";
    }

    @PostMapping("/reset-password")
    public String handleResetPassword(
            @RequestParam(name = "token", required = false) String token,
            @RequestParam(name = "newPassword", required = false) String newPassword,
            @RequestParam(name = "confirmPassword", required = false) String confirmPassword,
            Authentication authentication,
            HttpServletRequest request,
            HttpServletResponse response,
            RedirectAttributes redirectAttributes
    ) {
        String error;
        try {
            error = resetPasswordService.resetPassword(
                    token,
                    newPassword,
                    confirmPassword
            );
        } catch (ObjectOptimisticLockingFailureException exception) {
            error = INVALID_LINK_MESSAGE;
        }

        if (error != null) {
            redirectAttributes.addFlashAttribute("errorMessage", error);
            if (token != null && !token.isBlank()) {
                redirectAttributes.addAttribute("token", token);
            }
            return "redirect:/reset-password";
        }

        logoutCurrentAuthenticatedSessionIfPresent(request, response, authentication);
        return "redirect:/login?resetSuccess";
    }

    private void logoutCurrentAuthenticatedSessionIfPresent(
            HttpServletRequest request,
            HttpServletResponse response,
            Authentication authentication
    ) {
        Authentication effectiveAuth = authentication != null
                ? authentication
                : SecurityContextHolder.getContext().getAuthentication();

        if (effectiveAuth == null
                || !effectiveAuth.isAuthenticated()
                || effectiveAuth instanceof AnonymousAuthenticationToken) {
            sessionInvalidator.expireRememberMeCookieIfPresent(request, response);
            return;
        }

        new SecurityContextLogoutHandler().logout(request, response, effectiveAuth);
        sessionInvalidator.invalidateCurrentSessionAndCookies(request, response);
    }
}