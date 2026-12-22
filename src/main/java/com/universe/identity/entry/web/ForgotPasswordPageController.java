package com.universe.identity.entry.web;

import com.universe.identity.application.password.ForgotPasswordService;
import com.universe.identity.application.password.PasswordResetDeliveryUnavailableException;
import com.universe.identity.application.password.PasswordResetRateLimitedException;
import com.universe.identity.domain.exceptions.InvalidEmailException;
import com.universe.identity.infrastructure.security.SafeReturnToValidator;
import com.universe.identity.infrastructure.security.TrustedClientIpResolver;
import jakarta.servlet.http.HttpServletRequest;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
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

    private static final Logger log = LoggerFactory.getLogger(ForgotPasswordPageController.class);

    private static final String DEFAULT_BACK_URL = "/home";

    static final String MESSAGE_REQUEST_ACCEPTED =
            "Đã tiếp nhận yêu cầu. Nếu email được đăng ký, vui lòng kiểm tra hộp thư trong ít phút tới.";
    static final String MESSAGE_DELIVERY_UNAVAILABLE =
            "Hệ thống gửi email khôi phục mật khẩu hiện tạm thời gián đoạn. Vui lòng thử lại sau ít phút.";
    static final String MESSAGE_RATE_LIMITED =
            "Bạn đã gửi quá nhiều yêu cầu trong thời gian ngắn. Vui lòng thử lại sau ít phút.";
    static final String MESSAGE_UNEXPECTED_ERROR =
            "Không thể xử lý yêu cầu đặt lại mật khẩu lúc này. Vui lòng thử lại sau ít phút.";

    private final ForgotPasswordService forgotPasswordService;
    private final SafeReturnToValidator safeReturnToValidator;
    private final TrustedClientIpResolver clientIpResolver;

    @Autowired
    public ForgotPasswordPageController(
            ForgotPasswordService forgotPasswordService,
            SafeReturnToValidator safeReturnToValidator,
            TrustedClientIpResolver clientIpResolver
    ) {
        this.forgotPasswordService = Objects.requireNonNull(
                forgotPasswordService,
                "forgotPasswordService must not be null"
        );
        this.safeReturnToValidator = Objects.requireNonNull(
                safeReturnToValidator,
                "safeReturnToValidator must not be null"
        );
        this.clientIpResolver = Objects.requireNonNull(
                clientIpResolver,
                "clientIpResolver must not be null"
        );
    }

    public ForgotPasswordPageController(
            ForgotPasswordService forgotPasswordService,
            SafeReturnToValidator safeReturnToValidator
    ) {
        this(forgotPasswordService, safeReturnToValidator, TrustedClientIpResolver.directOnly());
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

        // Resolve client IP strictly through TrustedClientIpResolver (fail-closed to request.getRemoteAddr()
        // unless proxy forwarding is explicitly enabled AND peer matches configured trusted proxy CIDRs).
        String trustedClientIp = clientIpResolver.resolveClientIp(request);

        try {
            forgotPasswordService.requestPasswordReset(
                    normalizedEmail,
                    trustedClientIp,
                    request.getHeader("User-Agent")
            );

        } catch (InvalidEmailException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    exception.getMessage()
            );

            return "redirect:/forgot-password";
        } catch (PasswordResetDeliveryUnavailableException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    MESSAGE_DELIVERY_UNAVAILABLE
            );

            return "redirect:/forgot-password";
        } catch (PasswordResetRateLimitedException exception) {
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    MESSAGE_RATE_LIMITED
            );

            return "redirect:/forgot-password";
        } catch (RuntimeException exception) {
            Throwable rootCause = exception;
            while (rootCause.getCause() != null && rootCause.getCause() != rootCause) {
                rootCause = rootCause.getCause();
            }
            log.error(
                    "Unexpected failure processing password reset request: exceptionType={} rootCauseType={}",
                    exception.getClass().getSimpleName(),
                    rootCause.getClass().getSimpleName()
            );
            redirectAttributes.addFlashAttribute(
                    "errorMessage",
                    MESSAGE_UNEXPECTED_ERROR
            );

            return "redirect:/forgot-password";
        }

        redirectAttributes.addFlashAttribute(
                "successMessage",
                MESSAGE_REQUEST_ACCEPTED
        );
        redirectAttributes.addFlashAttribute("forgotSubmitted", true);

        return "redirect:/forgot-password";
    }
}