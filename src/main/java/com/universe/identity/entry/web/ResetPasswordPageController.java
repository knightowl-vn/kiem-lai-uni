package com.universe.identity.entry.web;

import com.universe.identity.application.password.ResetPasswordService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.servlet.http.HttpSession;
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

    public ResetPasswordPageController(
            ResetPasswordService resetPasswordService
    ) {
        this.resetPasswordService = resetPasswordService;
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
            return;
        }

        new SecurityContextLogoutHandler().logout(request, response, effectiveAuth);

        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }

        SecurityContextHolder.clearContext();
    }
}