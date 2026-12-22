package com.universe.identity.application.password;

import com.universe.identity.application.ports.PasswordResetDispatchSubmission;
import com.universe.identity.application.ports.PasswordResetDispatchTask;
import com.universe.identity.application.ports.PasswordResetEmailDispatcherPort;
import com.universe.identity.application.ports.PasswordResetEmailDispatcherPort.DispatchReservation;
import com.universe.identity.application.ports.PasswordResetMailHealthPort;
import com.universe.identity.application.ports.PasswordResetThrottleDecision;
import com.universe.identity.application.ports.PasswordResetThrottlePort;
import com.universe.identity.domain.Email;
import com.universe.shared.time.ClockPort;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;

/**
 * Non-transactional orchestration service for Password Recovery requests.
 *
 * <p>Execution order preserves strict non-enumeration, atomic dispatch capacity, and transaction boundaries:
 * <ol>
 *   <li>Account-agnostic per-IP burst check (before user lookup).</li>
 *   <li>Email normalization and syntax validation.</li>
 *   <li>Account-agnostic provider health gate check (may claim a fenced single-flight probe generation).</li>
 *   <li>Account-agnostic atomic dispatch-capacity reservation (strictly BEFORE per-email cooldown and
 *       BEFORE token revocation/issuance so queue saturation never invalidates an existing usable token).</li>
 *   <li>Account-agnostic per-email cooldown and rolling window check (before user lookup).</li>
 *   <li>Short isolated {@code REQUIRES_NEW} transaction via {@link PasswordResetTokenIssuer}
 *       that commits and releases DB resources strictly before any mail dispatch.</li>
 *   <li>Post-commit submission onto the pre-reserved slot in bounded asynchronous
 *       {@link PasswordResetEmailDispatcherPort}, with deterministic cleanup in {@code finally}.</li>
 * </ol>
 */
@Service
public class ForgotPasswordService {

	private static final Logger log = LoggerFactory.getLogger(ForgotPasswordService.class);

	private final PasswordResetTokenIssuer tokenIssuer;
	private final PasswordResetEmailDispatcherPort emailDispatcher;
	private final PasswordResetMailHealthPort mailHealthPort;
	private final PasswordResetThrottlePort throttlePort;
	private final ClockPort clockPort;

	public ForgotPasswordService(
			PasswordResetTokenIssuer tokenIssuer,
			PasswordResetEmailDispatcherPort emailDispatcher,
			PasswordResetMailHealthPort mailHealthPort,
			PasswordResetThrottlePort throttlePort,
			ClockPort clockPort
	) {
		this.tokenIssuer = Objects.requireNonNull(tokenIssuer, "tokenIssuer must not be null");
		this.emailDispatcher = Objects.requireNonNull(emailDispatcher, "emailDispatcher must not be null");
		this.mailHealthPort = Objects.requireNonNull(mailHealthPort, "mailHealthPort must not be null");
		this.throttlePort = Objects.requireNonNull(throttlePort, "throttlePort must not be null");
		this.clockPort = Objects.requireNonNull(clockPort, "clockPort must not be null");
	}

	public ForgotPasswordRequestOutcome requestPasswordReset(String email, String requestedIp, String userAgent) {
		Instant now = clockPort.now();

		// 1. Account-agnostic per-IP burst cap (strictly BEFORE user lookup)
		PasswordResetThrottleDecision ipDecision = throttlePort.checkClientIp(requestedIp, now);
		if (!ipDecision.allowed()) {
			log.warn(
					"Password reset request rejected by client IP burst limit: reason={} retryAfterSec={}",
					ipDecision.reason(),
					ipDecision.retryAfterSeconds()
			);
			throw new PasswordResetRateLimitedException(
					"Bạn đã gửi quá nhiều yêu cầu trong thời gian ngắn. Vui lòng thử lại sau ít phút.",
					ipDecision.retryAfterSeconds()
			);
		}

		// 2. Normalize and validate email syntax
		String normalizedEmail = normalizeEmail(email);
		if (normalizedEmail.isEmpty()) {
			log.info("Password reset request ignored because normalized email is empty.");
			return ForgotPasswordRequestOutcome.ACCEPTED_NO_ACCOUNT;
		}
		Email validEmail = new Email(normalizedEmail);

		// 3. Account-agnostic provider health gate (strictly BEFORE user lookup)
		PasswordResetMailHealthPort.AvailabilityPermit availability = mailHealthPort.tryAcquireAvailability(now);
		if (!availability.available()) {
			log.warn("Password reset request deferred pre-lookup because SMTP provider health gate is UNAVAILABLE.");
			throw new PasswordResetDeliveryUnavailableException(
					"Hệ thống gửi email khôi phục mật khẩu hiện tạm thời gián đoạn. Vui lòng thử lại sau ít phút."
			);
		}

		// 4. Account-agnostic atomic dispatch-capacity reservation (strictly BEFORE cooldown & token revocation)
		Optional<DispatchReservation> maybeReservation = emailDispatcher.tryReserve();
		if (maybeReservation.isEmpty()) {
			if (availability.probeClaimed()) {
				mailHealthPort.releaseUnusedProbe(availability.probeGeneration(), clockPort.now());
			}
			log.warn("Password reset request deferred pre-lookup because bounded dispatch capacity is saturated.");
			throw new PasswordResetDeliveryUnavailableException(
					"Hệ thống gửi email khôi phục mật khẩu hiện tạm thời gián đoạn. Vui lòng thử lại sau ít phút."
			);
		}

		DispatchReservation reservation = maybeReservation.get();
		boolean dispatchSubmitted = false;
		try {
			// 5. Account-agnostic per-email cooldown & rolling window (strictly BEFORE user lookup;
			// suppressed requests never revoke active tokens or enqueue mail, and return neutral acceptance)
			PasswordResetThrottleDecision emailDecision = throttlePort.checkAndRecordEmail(validEmail.value(), now);
			if (!emailDecision.allowed()) {
				log.info(
						"Password reset request suppressed by per-email throttle: reason={} retryAfterSec={}",
						emailDecision.reason(),
						emailDecision.retryAfterSeconds()
				);
				return ForgotPasswordRequestOutcome.ACCEPTED_EMAIL_THROTTLED;
			}

			// 6. Short isolated REQUIRES_NEW DB transaction — commits & releases DB connection BEFORE dispatch
			Optional<PasswordResetDispatchTask> maybeTask = tokenIssuer.issueResetToken(
					validEmail,
					requestedIp,
					userAgent,
					now
			);

			if (maybeTask.isEmpty()) {
				return ForgotPasswordRequestOutcome.ACCEPTED_NO_ACCOUNT;
			}

			// 7. Post-commit bounded async mail submission using the pre-reserved capacity slot
			PasswordResetDispatchTask task = maybeTask.get().withProbeGeneration(availability.probeGeneration());
			PasswordResetDispatchSubmission submission = emailDispatcher.dispatch(reservation, task);
			if (submission == PasswordResetDispatchSubmission.QUEUED) {
				dispatchSubmitted = true;
				return ForgotPasswordRequestOutcome.ACCEPTED_QUEUED;
			}

			return ForgotPasswordRequestOutcome.ACCEPTED_QUEUE_SATURATED;
		} finally {
			reservation.release();
			if (availability.probeClaimed() && !dispatchSubmitted) {
				mailHealthPort.releaseUnusedProbe(availability.probeGeneration(), clockPort.now());
			}
		}
	}

	private String normalizeEmail(String email) {
		if (email == null || email.isBlank()) {
			return "";
		}
		return email.trim().toLowerCase(Locale.ROOT);
	}
}
