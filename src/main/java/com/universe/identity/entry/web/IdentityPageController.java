package com.universe.identity.entry.web;

import com.universe.homepage.contracts.interfaces.PublicHomepageReadContract;
import org.springframework.stereotype.Controller;
import org.springframework.ui.Model;
import org.springframework.web.bind.annotation.GetMapping;

import java.util.Objects;

@Controller
public class IdentityPageController {

    private final PublicHomepageReadContract publicHomepageReadContract;

    public IdentityPageController(PublicHomepageReadContract publicHomepageReadContract) {
        this.publicHomepageReadContract = Objects.requireNonNull(
                publicHomepageReadContract,
                "publicHomepageReadContract must not be null"
        );
    }

    @GetMapping({"/", "/home"})
    public String homePage(Model model) {
        model.addAttribute("homepage", publicHomepageReadContract.getActivePublishedSnapshot());
        model.addAttribute("isAdminPreview", false);
        return "home";
    }

    @GetMapping("/register")
    public String registerPage() {
        return "identity/register";
    }

    @GetMapping("/login")
    public String loginPage() {
        return "identity/login";
    }
}