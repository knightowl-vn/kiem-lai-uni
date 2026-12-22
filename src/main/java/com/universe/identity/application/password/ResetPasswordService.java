package com.universe.identity.application.password;

import com.universe.identity.application.ports.PasswordHasherPort;
import com.universe.identity.application.ports.PasswordResetTokenRepositoryPort;
import com.universe.identity.application.ports.UserRepositoryPort;
import com.universe.identity.domain.PasswordResetToken;
import com.universe.identity.domain.User;
import com.universe.shared.time.ClockPort;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.Instant;
import java.util.Objects;

@Service
public class ResetPasswordService {

	private static final String INVALID_OR_EXPIRED_LINK_MESSAGE =
			"Liên kết đặt lại mật khẩu không hợp lệ hoặc đã hết hạn.";

	private final PasswordResetTokenRepositoryPort tokenRepository;
	private final UserRepositoryPort userRepository;
	private final PasswordHasherPort passwordHasher;
	private final PasswordPolicy passwordPolicy;
	private final PasswordUpdater passwordUpdater;
	private final PasswordResetTokenHasher tokenHasher;
	private final ClockPort clockPort;

	@Autowired
	public ResetPasswordService(
			PasswordResetTokenRepositoryPort tokenRepository,
			UserRepositoryPort userRepository,
			PasswordHasherPort passwordHasher,
			PasswordPolicy passwordPolicy,
			PasswordUpdater passwordUpdater,
			PasswordResetTokenHasher tokenHasher,
			ClockPort clockPort
	) {
		this.tokenRepository = Objects.requireNonNull(tokenRepository, "tokenRepository must not be null");
		this.userRepository = Objects.requireNonNull(userRepository, "userRepository must not be null");
		this.passwordHasher = Objects.requireNonNull(passwordHasher, "passwordHasher must not be null");
		this.passwordPolicy = Objects.requireNonNull(passwordPolicy, "passwordPolicy must not be null");
		this.passwordUpdater = Objects.requireNonNull(passwordUpdater, "passwordUpdater must not be null");
		this.tokenHasher = Objects.requireNonNull(tokenHasher, "tokenHasher must not be null");
		this.clockPort = Objects.requireNonNull(clockPort, "clockPort must not be null");
	}

	public ResetPasswordService(PasswordResetTokenRepositoryPort tokenRepository, UserRepositoryPort userRepository,
			PasswordHasherPort passwordHasher, PasswordPolicy passwordPolicy, PasswordUpdater passwordUpdater,
			PasswordResetTokenHasher tokenHasher) {
		this(tokenRepository, userRepository, passwordHasher, passwordPolicy, passwordUpdater, tokenHasher, Instant::now);
	}

	/**
	 * Kiểm tra token đặt lại mật khẩu còn hợp lệ hay không.
	 */
	@Transactional(readOnly = true)
	public boolean isTokenValid(String rawToken) {
		if (rawToken == null || rawToken.isBlank()) {

			return false;
		}

		String tokenHash = tokenHasher.hash(rawToken);

		Instant now = clockPort.now();

		return tokenRepository.findActiveByTokenHash(tokenHash).filter(token -> token.isUsable(now)).isPresent();
	}

	/**
	 * Đặt lại mật khẩu.
	 *
	 * Trả về: - null khi thành công; - thông báo lỗi khi thất bại.
	 */
	@Transactional
	public String resetPassword(String rawToken, String newPassword, String confirmPassword) {
		if (rawToken == null || rawToken.isBlank()) {

			return "Liên kết đặt lại mật khẩu không hợp lệ.";
		}

		/*
		 * Giữ nguyên hành vi cũ: lỗi validation được trả về dưới dạng String.
		 */
		try {
			passwordPolicy.validateConfirmation(newPassword, confirmPassword);

		} catch (IllegalArgumentException exception) {
			return exception.getMessage();
		}

		String tokenHash = tokenHasher.hash(rawToken);

		Instant now = clockPort.now();

		PasswordResetToken resetToken = tokenRepository.findActiveByTokenHash(tokenHash).orElse(null);

		if (resetToken == null || !resetToken.isUsable(now)) {

			return INVALID_OR_EXPIRED_LINK_MESSAGE;
		}

		User user = userRepository.findById(resetToken.getUserId()).orElse(null);

		if (user == null) {
			return "Không tìm thấy tài khoản.";
		}

		String currentHash = user.getPasswordHash();

		/*
		 * Tài khoản Google thuần có thể chưa có passwordHash.
		 *
		 * Nếu tài khoản đã có mật khẩu thì mật khẩu mới phải khác mật khẩu hiện tại.
		 */
		if (currentHash != null && !currentHash.isBlank() && passwordHasher.verify(newPassword, currentHash)) {

			return "Mật khẩu mới phải khác mật khẩu hiện tại.";
		}

		/*
		 * Atomically claim the token in persistence BEFORE mutating domain state or user password
		 * so concurrent submissions using the same token can succeed at most once.
		 */
		boolean claimed = tokenRepository.markUsedIfActive(resetToken.getId(), now);
		if (!claimed) {
			return INVALID_OR_EXPIRED_LINK_MESSAGE;
		}

		resetToken.markUsed(now);

		/*
		 * Hash và cập nhật mật khẩu trên domain User.
		 * Updating passwordHash rotates SessionCredentialFingerprint, durably revoking
		 * active sessions and Remember-Me cookies across all devices.
		 */
		passwordUpdater.updatePassword(user, newPassword);

		userRepository.save(user);

		/*
		 * Thu hồi tất cả token còn lại của user.
		 *
		 * Token vừa sử dụng đã có usedAt nên query revoke sẽ không thu hồi lại token
		 * này.
		 */
		tokenRepository.revokeAllActiveByUserId(user.getId(), now);

		return null;
	}
}