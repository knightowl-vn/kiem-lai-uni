package com.universe.identity.infrastructure.email;

import com.universe.identity.application.ports.PasswordResetEmailDeliveryException;
import com.universe.identity.application.ports.PasswordResetEmailFailureCategory;
import com.universe.identity.application.ports.PasswordResetEmailPort;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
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
import java.security.cert.CertPathBuilderException;
import java.security.cert.CertPathValidatorException;
import java.security.cert.CertificateException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.TimeoutException;

@Component
public class SpringMailPasswordResetAdapter
        implements PasswordResetEmailPort {

    private static final int MAX_CAUSE_NODES = 32;
    private static final int MAX_SOURCE_TYPE_CHAIN = 4;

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
        if (!isValidSenderAddress(senderEmail)) {
            throw new PasswordResetEmailDeliveryException(
                    PasswordResetEmailFailureCategory.CONFIGURATION_ERROR,
                    "InvalidSenderConfiguration"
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

    static boolean isValidSenderAddress(String candidate) {
        if (candidate == null || candidate.isBlank()) {
            return false;
        }
        try {
            InternetAddress[] parsed = InternetAddress.parse(candidate.trim(), true);
            if (parsed.length != 1) {
                return false;
            }
            String addr = parsed[0].getAddress();
            if (addr == null) {
                return false;
            }
            int atIdx = addr.indexOf('@');
            if (atIdx <= 0 || atIdx != addr.lastIndexOf('@') || atIdx >= addr.length() - 1) {
                return false;
            }
            String domain = addr.substring(atIdx + 1);
            return domain.contains(".") && !domain.startsWith(".") && !domain.endsWith(".");
        } catch (AddressException exception) {
            return false;
        }
    }

    static PasswordResetEmailDeliveryException translateMailException(MailException exception) {
        PasswordResetEmailFailureCategory category = classifyMailException(exception);
        return new PasswordResetEmailDeliveryException(
                category,
                summarizeSanitizedCauseTypes(exception),
                exception
        );
    }

    static String summarizeSanitizedCauseTypes(Throwable root) {
        if (root == null) {
            return "UnknownMailException";
        }
        Set<Throwable> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> queue = new ArrayDeque<>();
        queue.add(root);
        Set<String> typeNames = new LinkedHashSet<>();

        int inspected = 0;
        while (!queue.isEmpty() && inspected < MAX_CAUSE_NODES && typeNames.size() < MAX_SOURCE_TYPE_CHAIN) {
            Throwable current = queue.poll();
            if (current == null || !visited.add(current)) {
                continue;
            }
            inspected++;

            String simpleName = current.getClass().getSimpleName();
            if (simpleName != null && !simpleName.isBlank()) {
                typeNames.add(simpleName);
            }
            enqueueNestedCauses(current, queue);
        }
        return typeNames.isEmpty() ? "UnknownMailException" : String.join("->", typeNames);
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
        boolean sawTlsFailure = false;
        boolean sawPreConnectFailure = false;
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
            } else if (current instanceof SSLException
                    || current instanceof CertificateException
                    || current instanceof CertPathValidatorException
                    || current instanceof CertPathBuilderException
                    || isAngusTlsTrustIoException(current)) {
                sawTlsFailure = true;
            } else if (current instanceof ConnectException
                    || current instanceof UnknownHostException
                    || current instanceof NoRouteToHostException
                    || "MailConnectException".equals(simpleName)) {
                sawPreConnectFailure = true;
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
            }

            enqueueNestedCauses(current, queue);
        }

        if (sawAuthFailure) {
            return PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED;
        }
        if (sawTimeout) {
            return PasswordResetEmailFailureCategory.TIMEOUT;
        }
        if (sawTlsFailure) {
            return PasswordResetEmailFailureCategory.TLS_HANDSHAKE_FAILED;
        }
        if (sawPreConnectFailure) {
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

    private static boolean isAngusTlsTrustIoException(Throwable candidate) {
        if (!(candidate instanceof IOException)) {
            return false;
        }
        String message = candidate.getMessage();
        if (message == null || message.isBlank()) {
            return false;
        }
        return message.startsWith("Server is not trusted")
                || message.startsWith("Can't verify identity of server");
    }

    private static void enqueueNestedCauses(Throwable current, Deque<Throwable> queue) {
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
}