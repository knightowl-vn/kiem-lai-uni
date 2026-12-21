package com.universe.identity.entry.web;

import com.universe.homepage.contracts.interfaces.PublicHomepageReadContract;
import com.universe.identity.infrastructure.security.SafeReturnToValidator;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.security.web.csrf.CsrfToken;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestParam;

import java.util.Objects;

@Controller
public class IdentityPageController {

    private static final String DEFAULT_BACK_URL = "/home";

    private final PublicHomepageReadContract publicHomepageReadContract;
    private final SafeReturnToValidator safeReturnToValidator;

    public IdentityPageController(
            PublicHomepageReadContract publicHomepageReadContract,
            SafeReturnToValidator safeReturnToValidator
    ) {
        this.publicHomepageReadContract = Objects.requireNonNull(
                publicHomepageReadContract,
                "publicHomepageReadContract must not be null"
        );
        this.safeReturnToValidator = Objects.requireNonNull(
                safeReturnToValidator,
                "safeReturnToValidator must not be null"
        );
    }

    @GetMapping({"/", "/home"})
    public String homePage(Model model) {
        model.addAttribute("homepage", publicHomepageReadContract.getActivePublishedSnapshot());
        model.addAttribute("isAdminPreview", false);
        return "home";
    }

    @GetMapping("/register")
    public String registerPage(
            @RequestParam(name = "returnTo", required = false) String returnTo,
            HttpServletRequest request,
            Model model
    ) {
        populateAuthModel(request, model, "register", returnTo);
        return "identity/register";
    }

    @GetMapping("/login")
    public String loginPage(
            @RequestParam(name = "returnTo", required = false) String returnTo,
            HttpServletRequest request,
            Model model
    ) {
        populateAuthModel(request, model, "login", returnTo);
        return "identity/login";
    }

    private void populateAuthModel(
            HttpServletRequest request,
            Model model,
            String authMode,
            String returnTo
    ) {
        materializeCsrfToken(request);
        String validReturnTo = (returnTo != null && safeReturnToValidator.isValid(returnTo))
                ? returnTo
                : null;
        String backUrl = validReturnTo != null ? validReturnTo : DEFAULT_BACK_URL;
        model.addAttribute("authMode", authMode);
        model.addAttribute("backUrl", backUrl);
        if (validReturnTo != null) {
            model.addAttribute("safeReturnTo", validReturnTo);
        }
    }

    static void materializeCsrfToken(HttpServletRequest request) {
        if (request == null) {
            return;
        }
        Object attr = request.getAttribute(CsrfToken.class.getName());
        if (attr instanceof CsrfToken token) {
            token.getToken();
            return;
        }
        Object fallback = request.getAttribute("_csrf");
        if (fallback instanceof CsrfToken token) {
            token.getToken();
        }
    }
}