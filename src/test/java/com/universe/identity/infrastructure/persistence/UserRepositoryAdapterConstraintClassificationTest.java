package com.universe.identity.infrastructure.persistence;

import com.universe.identity.domain.Email;
import com.universe.identity.domain.User;
import com.universe.identity.domain.exceptions.DuplicatePublicHandleException;
import com.universe.identity.domain.exceptions.EmailAlreadyExistsException;
import org.hibernate.exception.ConstraintViolationException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DataIntegrityViolationException;

import java.sql.SQLException;
import java.sql.SQLIntegrityConstraintViolationException;
import java.time.Instant;
import java.util.Optional;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@DisplayName("UserRepositoryAdapter Constraint Classification Regression Tests (PR01B-ACCEPTANCE-FIX01)")
class UserRepositoryAdapterConstraintClassificationTest {

    private SpringDataUserJpaRepository jpaRepository;
    private UserRepositoryAdapter adapter;
    private User sampleUser;

    @BeforeEach
    void setUp() {
        jpaRepository = mock(SpringDataUserJpaRepository.class);
        UserPersistenceMapper mapper = mock(UserPersistenceMapper.class);
        adapter = new UserRepositoryAdapter(jpaRepository, mapper);
        sampleUser = User.createLocal(
                UUID.randomUUID(),
                new Email("reader@example.test"),
                "$2a$10$syntheticHashForUnitTestOnly12345678901234567890",
                "Test Reader",
                "test_reader",
                Instant.parse("2026-12-23T00:00:00Z")
        );
        when(jpaRepository.findById(any())).thenReturn(Optional.empty());
    }

    @Test
    @DisplayName("1. Exact email unique constraint -> EmailAlreadyExistsException")
    void exactEmailConstraintThrowsEmailAlreadyExists() {
        stubSaveFailure(diveWithConstraint("uq_identity_users_email", "Duplicate entry 'reader@example.test' for key 'uq_identity_users_email'"));
        assertThatThrownBy(() -> adapter.save(sampleUser))
                .isInstanceOf(EmailAlreadyExistsException.class);
    }

    @Test
    @DisplayName("2. Table-qualified email constraint -> EmailAlreadyExistsException")
    void tableQualifiedEmailConstraintThrowsEmailAlreadyExists() {
        stubSaveFailure(diveWithConstraint("identity_users.uq_identity_users_email", "Duplicate entry 'reader@example.test' for key 'identity_users.uq_identity_users_email'"));
        assertThatThrownBy(() -> adapter.save(sampleUser))
                .isInstanceOf(EmailAlreadyExistsException.class);
    }

    @Test
    @DisplayName("3. Exact public_handle unique constraint -> DuplicatePublicHandleException")
    void exactPublicHandleConstraintThrowsDuplicateHandle() {
        stubSaveFailure(diveWithConstraint("uq_identity_users_public_handle", "Duplicate entry 'test_reader' for key 'uq_identity_users_public_handle'"));
        assertThatThrownBy(() -> adapter.save(sampleUser))
                .isInstanceOf(DuplicatePublicHandleException.class);
    }

    @Test
    @DisplayName("4. Table-qualified public_handle constraint -> DuplicatePublicHandleException")
    void tableQualifiedPublicHandleConstraintThrowsDuplicateHandle() {
        stubSaveFailure(diveWithConstraint("identity_users.uq_identity_users_public_handle", "Duplicate entry 'test_reader' for key 'identity_users.uq_identity_users_public_handle'"));
        assertThatThrownBy(() -> adapter.save(sampleUser))
                .isInstanceOf(DuplicatePublicHandleException.class);
    }

    @Test
    @DisplayName("5. Email duplicate with SQL text containing public_handle column -> must NOT become DuplicatePublicHandleException")
    void emailDuplicateWithPublicHandleInInsertSqlRemainsEmailConflict() {
        String sql = "insert into identity_users (email, public_handle, display_name) values (?, ?, ?)";
        String msg = "could not execute statement [Duplicate entry 'reader@example.test' for key 'identity_users.uq_identity_users_email'] [" + sql + "]";
        SQLException sqlEx = new SQLIntegrityConstraintViolationException(
                "Duplicate entry 'reader@example.test' for key 'identity_users.uq_identity_users_email'", "23000", 1062);
        ConstraintViolationException cve = new ConstraintViolationException(msg, sqlEx, sql, "identity_users.uq_identity_users_email");
        stubSaveFailure(new DataIntegrityViolationException(msg, cve));

        assertThatThrownBy(() -> adapter.save(sampleUser))
                .isInstanceOf(EmailAlreadyExistsException.class);
    }

    @Test
    @DisplayName("6. Public-handle duplicate with SQL text containing email column -> must NOT become EmailAlreadyExistsException")
    void handleDuplicateWithEmailInInsertSqlRemainsHandleConflict() {
        String sql = "insert into identity_users (email, public_handle, display_name) values (?, ?, ?)";
        String msg = "could not execute statement [Duplicate entry 'test_reader' for key 'identity_users.uq_identity_users_public_handle'] [" + sql + "]";
        SQLException sqlEx = new SQLIntegrityConstraintViolationException(
                "Duplicate entry 'test_reader' for key 'identity_users.uq_identity_users_public_handle'", "23000", 1062);
        ConstraintViolationException cve = new ConstraintViolationException(msg, sqlEx, sql, "identity_users.uq_identity_users_public_handle");
        stubSaveFailure(new DataIntegrityViolationException(msg, cve));

        assertThatThrownBy(() -> adapter.save(sampleUser))
                .isInstanceOf(DuplicatePublicHandleException.class);
    }

    @Test
    @DisplayName("7. Missing Hibernate constraint name -> strict MySQL duplicate-key message fallback")
    void missingConstraintNameFallsBackToStrictMySqlForKeyMatch() {
        String emailMsg = "Duplicate entry 'reader@example.test' for key 'identity_users.uq_identity_users_email' [insert into identity_users (email, public_handle) values (?, ?)]";
        stubSaveFailure(new DataIntegrityViolationException(emailMsg, new SQLIntegrityConstraintViolationException(emailMsg)));
        assertThatThrownBy(() -> adapter.save(sampleUser))
                .isInstanceOf(EmailAlreadyExistsException.class);

        String handleMsg = "Duplicate entry 'test_reader' for key 'identity_users.uq_identity_users_public_handle' [insert into identity_users (email, public_handle) values (?, ?)]";
        stubSaveFailure(new DataIntegrityViolationException(handleMsg, new SQLIntegrityConstraintViolationException(handleMsg)));
        assertThatThrownBy(() -> adapter.save(sampleUser))
                .isInstanceOf(DuplicatePublicHandleException.class);
    }

    @Test
    @DisplayName("8. Unknown named constraint -> preserves original DataIntegrityViolationException")
    void unknownNamedConstraintPreservesOriginalException() {
        DataIntegrityViolationException original = diveWithConstraint("uq_identity_users_provider_subject", "Duplicate entry 'sub-1' for key 'uq_identity_users_provider_subject'");
        stubSaveFailure(original);
        assertThatThrownBy(() -> adapter.save(sampleUser))
                .isSameAs(original);
    }

    @Test
    @DisplayName("9. Unrelated integrity violation (FK/CHECK) -> preserves original DataIntegrityViolationException")
    void unrelatedIntegrityViolationPreservesOriginalException() {
        DataIntegrityViolationException original = diveWithConstraint("chk_identity_users_status", "Check constraint 'chk_identity_users_status' is violated.");
        stubSaveFailure(original);
        assertThatThrownBy(() -> adapter.save(sampleUser))
                .isSameAs(original);
    }

    @Test
    @DisplayName("10. Nested exception cause chain -> preserves exact classification")
    void nestedCauseChainPreservesClassification() {
        ConstraintViolationException cve = new ConstraintViolationException(
                "nested constraint",
                new SQLIntegrityConstraintViolationException("Duplicate entry 'test_reader' for key 'identity_users.uq_identity_users_public_handle'"),
                "insert into identity_users (email, public_handle) values (?, ?)",
                "identity_users.uq_identity_users_public_handle"
        );
        RuntimeException wrapper = new RuntimeException("outer wrapper", cve);
        stubSaveFailure(new DataIntegrityViolationException("top", wrapper));

        assertThatThrownBy(() -> adapter.save(sampleUser))
                .isInstanceOf(DuplicatePublicHandleException.class);
    }

    @Test
    @DisplayName("11. Similar but nonmatching constraint names -> must NOT match by loose substring")
    void similarNonMatchingConstraintNamesAreNotMisclassified() {
        DataIntegrityViolationException emailV2 = diveWithConstraint("uq_identity_users_email_v2", "Duplicate entry 'x' for key 'uq_identity_users_email_v2'");
        stubSaveFailure(emailV2);
        assertThatThrownBy(() -> adapter.save(sampleUser))
                .isSameAs(emailV2);

        DataIntegrityViolationException prefixedHandle = diveWithConstraint("legacy_uq_identity_users_public_handle", "Duplicate entry 'x' for key 'legacy_uq_identity_users_public_handle'");
        stubSaveFailure(prefixedHandle);
        assertThatThrownBy(() -> adapter.save(sampleUser))
                .isSameAs(prefixedHandle);
    }

    @Test
    @DisplayName("12. Authoritative nonmatching Hibernate constraint name -> message fallback must NOT override it")
    void authoritativeNonMatchingConstraintNameSuppressesMessageFallback() {
        DataIntegrityViolationException original = diveWithConstraint(
                "uq_other_constraint",
                "Duplicate entry 'reader@example.test' for key 'identity_users.uq_identity_users_email'"
        );
        stubSaveFailure(original);
        assertThatThrownBy(() -> adapter.save(sampleUser))
                .isSameAs(original);
    }

    private void stubSaveFailure(DataIntegrityViolationException ex) {
        doThrow(ex).when(jpaRepository).saveAndFlush(any());
    }

    private DataIntegrityViolationException diveWithConstraint(String constraintName, String sqlMessage) {
        SQLException sqlEx = new SQLIntegrityConstraintViolationException(sqlMessage, "23000", 1062);
        ConstraintViolationException cve = new ConstraintViolationException(sqlMessage, sqlEx, "insert into identity_users (email, public_handle) values (?, ?)", constraintName);
        return new DataIntegrityViolationException(sqlMessage, cve);
    }
}
