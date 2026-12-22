package com.universe.identity.infrastructure.email;

import com.universe.identity.application.ports.PasswordResetEmailDeliveryException;
import com.universe.identity.application.ports.PasswordResetEmailFailureCategory;
import com.universe.identity.application.ports.PasswordResetEmailPort;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailException;
import org.springframework.mail.MailParseException;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;
import org.springframework.stereotype.Component;

import javax.net.ssl.SSLException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;

@Component
public class SpringMailPasswordResetAdapter
        implements PasswordResetEmailPort {

    private static final int MAX_CAUSE_NODES = 32;

    private final JavaMailSender mailSender;
    private final String senderEmail;

    @Autowired
    public SpringMailPasswordResetAdapter(
            JavaMailSender mailSender,
            @Value("${app.mail.from:${spring.mail.username:}}")
            String senderEmail
    ) {
        this.mailSender = Objects.requireNonNull(mailSender, "mailSender must not be null");
        this.senderEmail = senderEmail == null ? "" : senderEmail.trim();
    }

    @Override
    public void sendPasswordResetEmail(
            String recipientEmail,
            String resetLink
    ) {
        if (senderEmail.isBlank()) {
            throw new PasswordResetEmailDeliveryException(
                    PasswordResetEmailFailureCategory.CONFIGURATION_ERROR,
                    "BlankSenderConfiguration"
            );
        }

        if (recipientEmail == null || recipientEmail.isBlank()) {
            throw new PasswordResetEmailDeliveryException(
                    PasswordResetEmailFailureCategory.RECIPIENT_REJECTED,
                    "BlankRecipient"
            );
        }

        if (resetLink == null || resetLink.isBlank()) {
            throw new PasswordResetEmailDeliveryException(
                    PasswordResetEmailFailureCategory.CONFIGURATION_ERROR,
                    "BlankResetLink"
            );
        }

        SimpleMailMessage message =
                new SimpleMailMessage();

        message.setFrom(senderEmail);
        message.setTo(recipientEmail);

        message.setSubject(
                "Đặt lại mật khẩu - Kiếm Lai Universe"
        );

        message.setText(
                "Bạn đã yêu cầu đặt lại mật khẩu.\n\n"
                + "Nhấn vào liên kết sau để tiếp tục:\n"
                + resetLink
                + "\n\n"
                + "Liên kết sẽ hết hạn sau 15 phút.\n\n"
                + "Nếu bạn không thực hiện yêu cầu này, "
                + "hãy bỏ qua email."
        );

        try {
            mailSender.send(message);
        } catch (MailException exception) {
            throw translateMailException(exception);
        } catch (RuntimeException exception) {
            throw new PasswordResetEmailDeliveryException(
                    PasswordResetEmailFailureCategory.UNEXPECTED_TRANSPORT_ERROR,
                    exception.getClass().getSimpleName(),
                    exception
            );
        }
    }

    static PasswordResetEmailDeliveryException translateMailException(MailException exception) {
        PasswordResetEmailFailureCategory category = classifyMailException(exception);
        return new PasswordResetEmailDeliveryException(
                category,
                exception.getClass().getSimpleName(),
                exception
        );
    }

    static PasswordResetEmailFailureCategory classifyMailException(Throwable root) {
        if (root == null) {
            return PasswordResetEmailFailureCategory.UNEXPECTED_TRANSPORT_ERROR;
        }

        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> queue = new ArrayDeque<>();
        queue.add(root);

        boolean sawAuthFailure = false;
        boolean sawTimeout = false;
        boolean sawConnectionFailure = false;
        boolean sawRecipientRejected = false;
        boolean sawConfigFailure = false;

        int inspected = 0;
        while (!queue.isEmpty() && inspected < MAX_CAUSE_NODES) {
            Throwable current = queue.poll();
            if (current == null || !visited.add(current)) {
                continue;
            }
            inspected++;

            String simpleName = current.getClass().getSimpleName();

            if (current instanceof MailAuthenticationException
                    || current instanceof AuthenticationFailedException) {
                sawAuthFailure = true;
            } else if (current instanceof SocketTimeoutException
                    || current instanceof TimeoutException) {
                sawTimeout = true;
            } else if (current instanceof ConnectException
                    || current instanceof UnknownHostException
                    || current instanceof NoRouteToHostException
                    || current instanceof SSLException
                    || "MailConnectException".equals(simpleName)) {
                sawConnectionFailure = true;
            } else if ("SMTPAddressFailedException".equals(simpleName)) {
                sawRecipientRejected = true;
            } else if (current instanceof SendFailedException sendFailed) {
                if (sendFailed.getInvalidAddresses() != null
                        && sendFailed.getInvalidAddresses().length > 0) {
                    sawRecipientRejected = true;
                }
            } else if (current instanceof MailPreparationException
                    || current instanceof MailParseException) {
                sawConfigFailure = true;
            } else if (current instanceof IOException) {
                sawConnectionFailure = true;
            }

            if (current.getCause() != null) {
                queue.add(current.getCause());
            }
            if (current instanceof MessagingException messagingException
                    && messagingException.getNextException() != null) {
                queue.add(messagingException.getNextException());
            }
            if (current instanceof MailSendException mailSendException) {
                Map<Object, Exception> failedMessages = mailSendException.getFailedMessages();
                if (failedMessages != null) {
                    for (Exception nested : failedMessages.values()) {
                        if (nested != null) {
                            queue.add(nested);
                        }
                    }
                }
                Exception[] messageExceptions = mailSendException.getMessageExceptions();
                if (messageExceptions != null) {
                    for (Exception nested : messageExceptions) {
                        if (nested != null) {
                            queue.add(nested);
                        }
                    }
                }
            }
        }

        if (sawAuthFailure) {
            return PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED;
        }
        if (sawTimeout) {
            return PasswordResetEmailFailureCategory.TIMEOUT;
        }
        if (sawConnectionFailure) {
            return PasswordResetEmailFailureCategory.CONNECTION_FAILED;
        }
        if (sawRecipientRejected) {
            return PasswordResetEmailFailureCategory.RECIPIENT_REJECTED;
        }
        if (sawConfigFailure) {
            return PasswordResetEmailFailureCategory.CONFIGURATION_ERROR;
        }
        return PasswordResetEmailFailureCategory.UNEXPECTED_TRANSPORT_ERROR;
    }
}