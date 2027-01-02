package com.universe.admin.entry;

import com.universe.admin.application.AdminDashboardService;
import com.universe.identity.application.security.AuthenticatedRequestIdentity;
import com.universe.identity.contracts.admin.dto.AdminUserView;
import com.universe.identity.contracts.admin.dto.IdentityDashboardSnapshot;
import com.universe.identity.contracts.dto.UserDTO;
import com.universe.identity.contracts.interfaces.IdentityDashboardContract;
import com.universe.identity.contracts.interfaces.UserIdentityContract;
import com.universe.identity.domain.UserRole;
import com.universe.identity.domain.UserStatus;
import com.universe.identity.infrastructure.security.AuthenticatedRequestIdentityTestSupport;
import com.universe.shared.time.ClockPort;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.ui.ConcurrentModel;

import java.time.Instant;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * Regression tests for DEF-P2-04: ensures /admin/dashboard executes exactly ONE
 * {@link IdentityDashboardContract#getSnapshot(Instant)} call and reuses the request
 * {@link AuthenticatedRequestIdentity} snapshot without a redundant {@code findByEmail} query.
 */
@DisplayName("DEF-P2-04: AdminDashboardController Query Deduplication")
class AdminDashboardControllerTest {

    @Test
    @DisplayName("Dashboard loads snapshot once and reuses AuthenticatedRequestIdentity with 0 findByEmail calls")
    void dashboardLoadsSnapshotOnceAndReusesRequestIdentity() {
        IdentityDashboardContract dashboardContract = mock(IdentityDashboardContract.class);
        UserIdentityContract userIdentityContract = mock(UserIdentityContract.class);
        ClockPort clockPort = () -> Instant.parse("2026-12-29T10:00:00Z");

        IdentityDashboardSnapshot snapshot = new IdentityDashboardSnapshot(
                100L, 95L, 2L, 3L, 2L, 60L, 40L, 8L, List.<AdminUserView>of()
        );
        when(dashboardContract.getSnapshot(any(Instant.class))).thenReturn(snapshot);

        AdminDashboardService service = new AdminDashboardService(dashboardContract, clockPort);
        AdminDashboardController controller = new AdminDashboardController(service, userIdentityContract);

        MockHttpServletRequest request = new MockHttpServletRequest();
        AuthenticatedRequestIdentity identity = new AuthenticatedRequestIdentity(
                UUID.randomUUID(),
                "admin@kiemlai.local",
                "Quản trị viên Kiếm Lai",
                null,
                "admin_kl",
                UserStatus.ACTIVE,
                UserRole.ADMIN
        );
        AuthenticatedRequestIdentityTestSupport.attach(request, identity);

        var auth = new UsernamePasswordAuthenticationToken("admin@kiemlai.local", "n/a", List.of());
        ConcurrentModel model = new ConcurrentModel();

        String view = controller.dashboard(auth, request, model);

        assertThat(view).isEqualTo("admin/dashboard");
        assertThat(model.getAttribute("currentAdminDisplayName")).isEqualTo("Quản trị viên Kiếm Lai");
        assertThat(model.getAttribute("stats")).isNotNull();
        assertThat(model.getAttribute("recentUsers")).isNotNull();

        verify(dashboardContract, times(1)).getSnapshot(any(Instant.class));
        verifyNoInteractions(userIdentityContract);
    }

    @Test
    @DisplayName("Dashboard falls back to UserIdentityContract.findByEmail only when request identity snapshot is absent")
    void dashboardFallsBackToFindByEmailWhenSnapshotMissing() {
        IdentityDashboardContract dashboardContract = mock(IdentityDashboardContract.class);
        UserIdentityContract userIdentityContract = mock(UserIdentityContract.class);
        ClockPort clockPort = () -> Instant.parse("2026-12-29T10:00:00Z");

        when(dashboardContract.getSnapshot(any(Instant.class))).thenReturn(
                new IdentityDashboardSnapshot(10L, 10L, 0L, 0L, 1L, 10L, 0L, 1L, List.of())
        );
        when(userIdentityContract.findByEmail("admin@kiemlai.local")).thenReturn(Optional.of(
                new UserDTO(UUID.randomUUID(), "admin@kiemlai.local", "Fallback Admin", null, "fallback_admin",
                        "ACTIVE", "ADMIN", Instant.now())
        ));

        AdminDashboardService service = new AdminDashboardService(dashboardContract, clockPort);
        AdminDashboardController controller = new AdminDashboardController(service, userIdentityContract);

        var auth = new UsernamePasswordAuthenticationToken("admin@kiemlai.local", "n/a", List.of());
        ConcurrentModel model = new ConcurrentModel();

        controller.dashboard(auth, new MockHttpServletRequest(), model);

        assertThat(model.getAttribute("currentAdminDisplayName")).isEqualTo("Fallback Admin");
        verify(dashboardContract, times(1)).getSnapshot(any(Instant.class));
        verify(userIdentityContract, times(1)).findByEmail("admin@kiemlai.local");
    }
}
