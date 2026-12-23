package com.universe.identity.infrastructure.persistence;

import com.universe.identity.application.ports.UserRepositoryPort;
import com.universe.identity.domain.AuthProvider;
import com.universe.identity.domain.Email;
import com.universe.identity.domain.User;
import org.springframework.stereotype.Component;

import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@Component
public class UserRepositoryAdapter implements UserRepositoryPort {

	private final SpringDataUserJpaRepository jpaRepository;

	private final UserPersistenceMapper mapper;

	public UserRepositoryAdapter(SpringDataUserJpaRepository jpaRepository, UserPersistenceMapper mapper) {
		this.jpaRepository = Objects.requireNonNull(jpaRepository, "Jpa repository không được để trống.");

		this.mapper = Objects.requireNonNull(mapper, "User persistence mapper không được để trống.");
	}

	@Override
	public Optional<User> findByEmail(Email email) {
		if (email == null) {
			return Optional.empty();
		}

		return jpaRepository.findByEmail(email.value()).map(mapper::toDomain);
	}

	@Override
	public Optional<User> findById(UUID userId) {
		if (userId == null) {
			return Optional.empty();
		}

		return jpaRepository.findById(userId.toString()).map(mapper::toDomain);
	}

	@Override
	public Optional<User> findByProviderSubject(AuthProvider authProvider, String providerSubject) {
		if (authProvider == null || providerSubject == null || providerSubject.isBlank()) {

			return Optional.empty();
		}

		return jpaRepository.findByAuthProviderAndProviderSubject(authProvider.name(), providerSubject.trim())
				.map(mapper::toDomain);
	}

	@Override
	public Optional<User> findByPublicHandle(String publicHandle) {
		if (publicHandle == null || publicHandle.isBlank()) {
			return Optional.empty();
		}

		return jpaRepository.findByPublicHandle(publicHandle.trim().toLowerCase(java.util.Locale.ROOT))
				.map(mapper::toDomain);
	}

	@Override
	public boolean existsByEmail(Email email) {
		if (email == null) {
			return false;
		}

		return jpaRepository.existsByEmail(email.value());
	}

	@Override
	public boolean existsByPublicHandle(String publicHandle) {
		if (publicHandle == null || publicHandle.isBlank()) {
			return false;
		}

		return jpaRepository.existsByPublicHandle(publicHandle.trim().toLowerCase(java.util.Locale.ROOT));
	}

	@Override
	public void save(User user) {
		if (user == null) {
			throw new IllegalArgumentException("User không được để trống.");
		}

		/*
		 * Nếu user đã tồn tại:
		 * - lấy entity hiện tại;
		 * - giữ nguyên persistenceVersion do Hibernate quản lý;
		 * - đồng bộ các field từ domain User.
		 *
		 * Nếu user chưa tồn tại:
		 * - tạo entity mới;
		 * - mapper thiết lập dữ liệu cần thiết.
		 */
		UserJpaEntity entity = jpaRepository.findById(user.getId().toString()).orElseGet(UserJpaEntity::new);

		mapper.updateJpaEntity(user, entity);

		try {
			jpaRepository.saveAndFlush(entity);
		} catch (org.springframework.dao.DataIntegrityViolationException ex) {
			if (isHandleConstraintViolation(ex)) {
				throw new com.universe.identity.domain.exceptions.DuplicatePublicHandleException(user.getPublicHandle(), ex);
			}
			if (isEmailConstraintViolation(ex)) {
				throw new com.universe.identity.domain.exceptions.EmailAlreadyExistsException("Email đã được sử dụng.");
			}
			throw ex;
		}
	}

	private static final String EMAIL_UNIQUE_CONSTRAINT = "uq_identity_users_email";
	private static final String HANDLE_UNIQUE_CONSTRAINT = "uq_identity_users_public_handle";
	private static final Pattern MYSQL_FOR_KEY_PATTERN =
			Pattern.compile("for key ['`\"]?(?:[a-z0-9_]+\\.)?([a-z0-9_]+)['`\"]?", Pattern.CASE_INSENSITIVE);

	private boolean isHandleConstraintViolation(org.springframework.dao.DataIntegrityViolationException ex) {
		Boolean byConstraintName = matchesConstraintName(ex, HANDLE_UNIQUE_CONSTRAINT);
		if (byConstraintName != null) {
			return byConstraintName;
		}
		return matchesDuplicateKeyMessage(ex, HANDLE_UNIQUE_CONSTRAINT);
	}

	private boolean isEmailConstraintViolation(org.springframework.dao.DataIntegrityViolationException ex) {
		Boolean byConstraintName = matchesConstraintName(ex, EMAIL_UNIQUE_CONSTRAINT);
		if (byConstraintName != null) {
			return byConstraintName;
		}
		return matchesDuplicateKeyMessage(ex, EMAIL_UNIQUE_CONSTRAINT);
	}

	private Boolean matchesConstraintName(Throwable root, String expectedConstraint) {
		Throwable current = root;
		boolean sawConstraintName = false;
		while (current != null) {
			if (current instanceof org.hibernate.exception.ConstraintViolationException cve
					&& cve.getConstraintName() != null
					&& !cve.getConstraintName().isBlank()) {
				sawConstraintName = true;
				String normalized = normalizeConstraintIdentifier(cve.getConstraintName());
				if (normalized.equals(expectedConstraint) || normalized.endsWith("." + expectedConstraint)) {
					return true;
				}
			}
			current = current.getCause();
		}
		return sawConstraintName ? false : null;
	}

	private String normalizeConstraintIdentifier(String rawName) {
		String trimmed = rawName.trim().toLowerCase(java.util.Locale.ROOT);
		while (!trimmed.isEmpty() && (trimmed.charAt(0) == '`' || trimmed.charAt(0) == '"' || trimmed.charAt(0) == '\'')) {
			trimmed = trimmed.substring(1);
		}
		while (!trimmed.isEmpty()) {
			char last = trimmed.charAt(trimmed.length() - 1);
			if (last == '`' || last == '"' || last == '\'') {
				trimmed = trimmed.substring(0, trimmed.length() - 1);
			} else {
				break;
			}
		}
		return trimmed.trim();
	}

	private boolean matchesDuplicateKeyMessage(Throwable root, String expectedConstraint) {
		Throwable current = root;
		while (current != null) {
			if (current.getMessage() != null) {
				String msg = current.getMessage().toLowerCase(java.util.Locale.ROOT);
				if (msg.contains("duplicate entry")) {
					Matcher matcher = MYSQL_FOR_KEY_PATTERN.matcher(msg);
					while (matcher.find()) {
						String keyName = matcher.group(1).toLowerCase(java.util.Locale.ROOT);
						if (expectedConstraint.equals(keyName)) {
							return true;
						}
					}
				}
			}
			current = current.getCause();
		}
		return false;
	}
}