package com.universe.configuration;

import com.universe.identity.application.ports.CurrentUserQueryPort;
import com.universe.identity.infrastructure.security.AccountStatusFilter;
import com.universe.identity.infrastructure.security.CustomAuthenticationFailureHandler;
import com.universe.identity.infrastructure.security.GoogleOAuthSuccessHandler;
import com.universe.shared.security.AuthenticatedEmailResolver;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.WebMvcTest;
import org.springframework.boot.test.mock.mockito.MockBean;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpMethod;
import org.springframework.security.core.userdetails.UserDetailsService;
import org.springframework.security.oauth2.client.registration.ClientRegistrationRepository;
import org.springframework.security.test.context.support.WithAnonymousUser;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.TestPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.csrf;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.patch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrl;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.redirectedUrlPattern;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest(controllers = PublicFontAccessSecurityIntegrationTest.TestBoundaryController.class)
@Import({SecurityBeanConfig.class, PublicFontAccessSecurityIntegrationTest.TestBoundaryController.class})
@TestPropertySource(properties = {
        "security.remember-me.key=test-remember-me-key-public-fonts-12345",
        "security.remember-me.secure-cookie=false"
})
@DisplayName("UIUX-PUBLIC-FONT-ACCESS01 Public Font Resource Delivery Security Tests")
class PublicFontAccessSecurityIntegrationTest {

    @RestController
    static class TestBoundaryController {
    }

    private static final Path STATIC_ROOT = Path.of("src/main/resources/static");
    private static final byte[] WOFF2_SIGNATURE = new byte[]{'w', 'O', 'F', '2'};

    private static final List<String> BE_VIETNAM_PRO_FONTS = List.of(
            "fonts/be-vietnam-pro/BeVietnamPro-Regular.woff2",
            "fonts/be-vietnam-pro/BeVietnamPro-Medium.woff2",
            "fonts/be-vietnam-pro/BeVietnamPro-SemiBold.woff2",
            "fonts/be-vietnam-pro/BeVietnamPro-Bold.woff2"
    );

    private static final List<String> SOURCE_SERIF_4_FONTS = List.of(
            "fonts/source-serif-4/SourceSerif4-Regular.ttf.woff2",
            "fonts/source-serif-4/SourceSerif4-It.ttf.woff2",
            "fonts/source-serif-4/SourceSerif4-Semibold.ttf.woff2",
            "fonts/source-serif-4/SourceSerif4-Bold.ttf.woff2"
    );

    private static final List<String> SCREEN_SUBTITLE_FONTS = List.of(
            "css/screen/fonts/charm-400-normal-vietnamese.woff2",
            "css/screen/fonts/cormorant-garamond-400-700-normal-vietnamese.woff2",
            "css/screen/fonts/mali-400-normal-vietnamese.woff2",
            "css/screen/fonts/philosopher-400-normal-vietnamese.woff2"
    );

    @Autowired
    private MockMvc mockMvc;

    @MockBean
    private UserDetailsService userDetailsService;

    @MockBean
    private GoogleOAuthSuccessHandler googleOAuthSuccessHandler;

    @MockBean
    private AccountStatusFilter accountStatusFilter;

    @MockBean
    private CustomAuthenticationFailureHandler authenticationFailureHandler;

    @MockBean
    private ClientRegistrationRepository clientRegistrationRepository;

    @MockBean
    private CurrentUserQueryPort currentUserQueryPort;

    @MockBean
    private AuthenticatedEmailResolver authenticatedEmailResolver;

    @BeforeEach
    void setUp() throws Exception {
        doAnswer(invocation -> {
            ServletRequest request = invocation.getArgument(0);
            ServletResponse response = invocation.getArgument(1);
            FilterChain chain = invocation.getArgument(2);
            chain.doFilter(request, response);
            return null;
        }).when(accountStatusFilter).doFilter(any(), any(), any());
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Anonymous GET serves all 4 Be Vietnam Pro WOFF2 files with 200 OK, font/woff2, valid wOF2 signature, and exact classpath bytes")
    void anonymousGetServesAllBeVietnamProWoff2Assets() throws Exception {
        for (String relativePath : BE_VIETNAM_PRO_FONTS) {
            assertAnonymousWoff2Delivered(relativePath);
        }
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Anonymous GET serves all 4 Source Serif 4 WOFF2 files with 200 OK, font/woff2, valid wOF2 signature, and exact classpath bytes")
    void anonymousGetServesAllSourceSerif4Woff2Assets() throws Exception {
        for (String relativePath : SOURCE_SERIF_4_FONTS) {
            assertAnonymousWoff2Delivered(relativePath);
        }
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Anonymous GET continues serving existing public Screen subtitle WOFF2 fonts under /css/screen/fonts/**")
    void anonymousGetServesExistingScreenSubtitleWoff2Assets() throws Exception {
        for (String relativePath : SCREEN_SUBTITLE_FONTS) {
            assertAnonymousWoff2Delivered(relativePath);
        }
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Anonymous HEAD on public Be Vietnam Pro and Source Serif 4 WOFF2 fonts returns 200 OK without redirect or HTML body")
    void anonymousHeadServesPublicWoff2Assets() throws Exception {
        for (String relativePath : List.of(
                "fonts/be-vietnam-pro/BeVietnamPro-Regular.woff2",
                "fonts/source-serif-4/SourceSerif4-Regular.ttf.woff2"
        )) {
            byte[] expectedBytes = Files.readAllBytes(STATIC_ROOT.resolve(relativePath));

            MvcResult result = mockMvc.perform(request(HttpMethod.HEAD, "/" + relativePath))
                    .andExpect(status().isOk())
                    .andExpect(header().doesNotExist("Location"))
                    .andReturn();

            String contentType = result.getResponse().getContentType();
            assertThat(contentType)
                    .as("HEAD Content-Type for /%s must be a font MIME type and not HTML", relativePath)
                    .isNotNull()
                    .containsIgnoringCase("font")
                    .doesNotContainIgnoringCase("html");
            assertThat(result.getResponse().getContentLengthLong())
                    .as("HEAD Content-Length for /%s must match expected asset length", relativePath)
                    .isEqualTo(expectedBytes.length);
            assertThat(result.getResponse().getContentAsByteArray())
                    .as("HEAD response body for /%s must be empty", relativePath)
                    .isEmpty();
        }
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Unsupported write methods (POST, PUT, PATCH, DELETE) on public font paths remain blocked for anonymous requests")
    void writeMethodsOnPublicFontPathsRemainProtected() throws Exception {
        String fontPath = "/fonts/source-serif-4/SourceSerif4-Regular.ttf.woff2";

        mockMvc.perform(post(fontPath).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));

        mockMvc.perform(put(fontPath).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));

        mockMvc.perform(patch(fontPath).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));

        mockMvc.perform(delete(fontPath).with(csrf()))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrlPattern("**/login"));
    }

    @Test
    @WithAnonymousUser
    @DisplayName("Unlisted /fonts/** paths, protected user routes, private Media endpoints, and Admin routes remain protected for anonymous users")
    void protectedRoutesAndUnlistedFontPathsRemainProtectedForAnonymous() throws Exception {
        for (String protectedPath : List.of(
                "/fonts/unlisted/private.woff2",
                "/profile",
                "/novel/bookmarks",
                "/api/notifications",
                "/admin/dashboard",
                "/admin/media",
                "/api/media/upload-sessions"
        )) {
            mockMvc.perform(get(protectedPath))
                    .andExpect(status().is3xxRedirection())
                    .andExpect(redirectedUrlPattern("**/login"));
        }
    }

    @Test
    @WithMockUser(roles = "USER")
    @DisplayName("Authenticated non-admin user remains denied access to Admin routes (/admin/dashboard -> /access-denied)")
    void regularUserRemainsDeniedFromAdminRoutes() throws Exception {
        mockMvc.perform(get("/admin/dashboard"))
                .andExpect(status().is3xxRedirection())
                .andExpect(redirectedUrl("/access-denied"));
    }

    private void assertAnonymousWoff2Delivered(String relativePath) throws Exception {
        byte[] expectedBytes = Files.readAllBytes(STATIC_ROOT.resolve(relativePath));

        MvcResult result = mockMvc.perform(get("/" + relativePath))
                .andExpect(status().isOk())
                .andExpect(header().doesNotExist("Location"))
                .andReturn();

        String contentType = result.getResponse().getContentType();
        assertThat(contentType)
                .as("GET Content-Type for /%s must be a font MIME type and never HTML", relativePath)
                .isNotNull()
                .containsIgnoringCase("font")
                .doesNotContainIgnoringCase("html");

        byte[] actualBytes = result.getResponse().getContentAsByteArray();
        assertThat(actualBytes)
                .as("GET /%s must begin with valid WOFF2 signature 'wOF2'", relativePath)
                .startsWith(WOFF2_SIGNATURE);
        assertThat(actualBytes)
                .as("GET /%s must match exact classpath WOFF2 bytes", relativePath)
                .isEqualTo(expectedBytes);
    }
}
