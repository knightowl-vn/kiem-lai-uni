package com.universe.identity.entry.web;

import com.universe.identity.application.password.ForgotPasswordService;
import com.universe.identity.domain.exceptions.InvalidEmailException;
import com.universe.identity.infrastructure.security.SafeReturnToValidator;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.servlet.mvc.support.RedirectAttributes;

import java.util.Locale;
import java.util.Objects;

@Controller
public class ForgotPasswordPageController {

    private static final String DEFAULT_BACK_URL = "/home";

    private final ForgotPasswordService forgotPasswordService;
    private final SafeReturnToValidator safeReturnToValidator;

    public ForgotPasswordPageController(
            ForgotPasswordService forgotPasswordService,
            SafeReturnToValidator safeReturnToValidator
    ) {
        this.forgotPasswordService = Objects.requireNonNull(
                forgotPasswordService,
                "forgotPasswordService must not be null"
        );
        this.safeReturnToValidator = Objects.requireNonNull(
                safeReturnToValidator,
                "safeReturnToValidator must not be null"
        );
    }

    @GetMapping("/forgot-password")
    public String showForgotPasswordPage(
            @RequestParam(name = "returnTo", required = false) String returnTo,
            HttpServletRequest request,
            Model model
    ) {
        IdentityPageController.materializeCsrfToken(request);
        String validReturnTo = (returnTo != null && safeReturnToValidator.isValid(returnTo))
                ? returnTo
                : null;
        String backUrl = validReturnTo != null ? validReturnTo : DEFAULT_BACK_URL;
        model.addAttribute("authMode", "forgot");
        model.addAttribute("backUrl", backUrl);
        if (validReturnTo != null) {
            model.addAttribute("safeReturnTo", validReturnTo);
        }
        return "identity/forgot-password";
    }

    @PostMapping("/forgot-password")
    public String handleForgotPassword(
            @RequestParam(name = "email", required = false) String email,
            HttpServletRequest request,
            RedirectAttributes redirectAttributes
    ) {
        String normalizedEmail = email == null
                ? ""
                : email.trim().toLowerCase(Locale.ROOT);

        if (normalizedEmail.isBlank()) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    "Vui lòng nhập địa chỉ email."
            );

            return "redirect:/forgot-password";
        }

        try {
            forgotPasswordService.requestPasswordReset(
                    normalizedEmail,
                    request.getRemoteAddr(),
                    request.getHeader("User-Agent")
            );

        } catch (InvalidEmailException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );

            return "redirect:/forgot-password";
        }

        redirectAttributes.addFlashAttribute(
                "successMessage",
                "Nếu email tồn tại trong hệ thống, "
                + "liên kết đặt lại mật khẩu sẽ được gửi."
        );
        redirectAttributes.addFlashAttribute("forgotSubmitted", true);

        return "redirect:/forgot-password";
    }
}