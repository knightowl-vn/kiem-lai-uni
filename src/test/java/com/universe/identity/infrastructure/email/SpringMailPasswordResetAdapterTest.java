package com.universe.identity.infrastructure.email;

import com.universe.identity.application.ports.PasswordResetDispatchTask;
import com.universe.identity.application.ports.PasswordResetEmailDeliveryException;
import com.universe.identity.application.ports.PasswordResetEmailFailureCategory;
import jakarta.mail.Address;
import jakarta.mail.AuthenticationFailedException;
import jakarta.mail.MessagingException;
import jakarta.mail.SendFailedException;
import jakarta.mail.internet.InternetAddress;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mail.MailAuthenticationException;
import org.springframework.mail.MailPreparationException;
import org.springframework.mail.MailSendException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSender;

import javax.net.ssl.SSLHandshakeException;
import java.io.EOFException;
import java.io.IOException;
import java.net.ConnectException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.security.cert.CertificateException;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@DisplayName("SpringMailPasswordResetAdapter Classification & Sanitization Tests")
class SpringMailPasswordResetAdapterTest {

    private static final String SENDER = "noreply@kiemlai.test";
    private static final String RECIPIENT = "secret.reader@example.test";
    private static final String RAW_TOKEN = "rawSecretTokenValue1234567890abcdef";
    private static final String RESET_LINK = "https://kiemlai.test/reset-password?token=" + RAW_TOKEN;

    @Test
    @DisplayName("Valid configuration sends formatted password-reset SimpleMailMessage")
    void sendsFormattedMessageWhenHealthy() {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        SpringMailPasswordResetAdapter adapter = new SpringMailPasswordResetAdapter(mailSender, SENDER);

        adapter.sendPasswordResetEmail(RECIPIENT, RESET_LINK);

        ArgumentCaptor<SimpleMailMessage> captor = ArgumentCaptor.forClass(SimpleMailMessage.class);
        verify(mailSender).send(captor.capture());
        SimpleMailMessage sent = captor.getValue();
        assertThat(sent.getFrom()).isEqualTo(SENDER);
        assertThat(sent.getTo()).containsExactly(RECIPIENT);
        assertThat(sent.getSubject()).isEqualTo("Đặt lại mật khẩu - Kiếm Lai Universe");
        assertThat(sent.getText()).contains(RESET_LINK).contains("15 phút");
    }

    @Test
    @DisplayName("Blank sender configuration fails fast with CONFIGURATION_ERROR without invoking JavaMailSender")
    void blankSenderFailsWithConfigurationError() {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        SpringMailPasswordResetAdapter adapter = new SpringMailPasswordResetAdapter(mailSender, "   ");

        assertThatThrownBy(() -> adapter.sendPasswordResetEmail(RECIPIENT, RESET_LINK))
                .isInstanceOf(PasswordResetEmailDeliveryException.class)
                .satisfies(ex -> {
                    PasswordResetEmailDeliveryException deliveryEx = (PasswordResetEmailDeliveryException) ex;
                    assertThat(deliveryEx.getCategory()).isEqualTo(PasswordResetEmailFailureCategory.CONFIGURATION_ERROR);
                    assertThat(deliveryEx.getMessage()).doesNotContain(RECIPIENT).doesNotContain(RAW_TOKEN);
                });

        verify(mailSender, never()).send(any(SimpleMailMessage.class));
    }

    @Test
    @DisplayName("Bare non-email sender such as SMTP username 'resend' fails fast with CONFIGURATION_ERROR")
    void bareUsernameSenderFailsWithConfigurationError() {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        SpringMailPasswordResetAdapter adapter = new SpringMailPasswordResetAdapter(mailSender, "resend");

        assertThatThrownBy(() -> adapter.sendPasswordResetEmail(RECIPIENT, RESET_LINK))
                .isInstanceOf(PasswordResetEmailDeliveryException.class)
                .satisfies(ex -> {
                    PasswordResetEmailDeliveryException deliveryEx = (PasswordResetEmailDeliveryException) ex;
                    assertThat(deliveryEx.getCategory()).isEqualTo(PasswordResetEmailFailureCategory.CONFIGURATION_ERROR);
                    assertThat(deliveryEx.getMessage()).doesNotContain(RECIPIENT).doesNotContain(RAW_TOKEN);
                });

        verify(mailSender, never()).send(any(SimpleMailMessage.class));
    }

    @Test
    @DisplayName("MailAuthenticationException maps to AUTHENTICATION_FAILED with sanitized non-PII message")
    void classifiesMailAuthenticationException() {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        doThrow(new MailAuthenticationException(new AuthenticationFailedException("535-5.7.8 Username and Password not accepted for " + SENDER)))
                .when(mailSender).send(any(SimpleMailMessage.class));

        SpringMailPasswordResetAdapter adapter = new SpringMailPasswordResetAdapter(mailSender, SENDER);

        assertThatThrownBy(() -> adapter.sendPasswordResetEmail(RECIPIENT, RESET_LINK))
                .isInstanceOf(PasswordResetEmailDeliveryException.class)
                .satisfies(ex -> {
                    PasswordResetEmailDeliveryException deliveryEx = (PasswordResetEmailDeliveryException) ex;
                    assertThat(deliveryEx.getCategory()).isEqualTo(PasswordResetEmailFailureCategory.AUTHENTICATION_FAILED);
                    assertThat(deliveryEx.getCategory().isProviderWide()).isTrue();
                    assertThat(deliveryEx.getCategory().isImmediateOutageTrigger()).isTrue();
                    assertThat(deliveryEx.getCategory().isSafeToRetryBeforeData()).isFalse();
                    assertThat(deliveryEx.getMessage())
                            .isEqualTo("SMTP authentication failed")
                            .doesNotContain("535")
                            .doesNotContain(SENDER)
                            .doesNotContain(RECIPIENT)
                            .doesNotContain(RAW_TOKEN);
                });
    }

    @Test
    @DisplayName("SocketTimeoutException inside MailSendException (both cause and failedMessages) maps to TIMEOUT")
    void classifiesSocketTimeoutFromCauseAndFailedMessages() {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        MessagingException wrappedTimeout = new MessagingException("Read timed out", new SocketTimeoutException("Read timed out"));
        MailSendException sendException = new MailSendException(Map.of("msg", wrappedTimeout));
        doThrow(sendException).when(mailSender).send(any(SimpleMailMessage.class));

        SpringMailPasswordResetAdapter adapter = new SpringMailPasswordResetAdapter(mailSender, SENDER);

        assertThatThrownBy(() -> adapter.sendPasswordResetEmail(RECIPIENT, RESET_LINK))
                .isInstanceOf(PasswordResetEmailDeliveryException.class)
                .satisfies(ex -> {
                    PasswordResetEmailDeliveryException deliveryEx = (PasswordResetEmailDeliveryException) ex;
                    assertThat(deliveryEx.getCategory()).isEqualTo(PasswordResetEmailFailureCategory.TIMEOUT);
                    assertThat(deliveryEx.getCategory().isProviderWide()).isTrue();
                    assertThat(deliveryEx.getCategory().isSafeToRetryBeforeData()).isFalse();
                    assertThat(deliveryEx.getMessage()).doesNotContain(RECIPIENT).doesNotContain(RAW_TOKEN);
                });
    }

    @Test
    @DisplayName("Strictly pre-connect ConnectException maps to retryable CONNECTION_FAILED with sanitized nested cause type")
    void classifiesPreConnectFailureAsRetryableConnectionFailed() {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        doThrow(new MailSendException("Mail server connection failed", new ConnectException("Connection refused")))
                .when(mailSender).send(any(SimpleMailMessage.class));

        SpringMailPasswordResetAdapter adapter = new SpringMailPasswordResetAdapter(mailSender, SENDER);

        assertThatThrownBy(() -> adapter.sendPasswordResetEmail(RECIPIENT, RESET_LINK))
                .isInstanceOf(PasswordResetEmailDeliveryException.class)
                .satisfies(ex -> {
                    PasswordResetEmailDeliveryException deliveryEx = (PasswordResetEmailDeliveryException) ex;
                    assertThat(deliveryEx.getCategory()).isEqualTo(PasswordResetEmailFailureCategory.CONNECTION_FAILED);
                    assertThat(deliveryEx.getCategory().isSafeToRetryBeforeData()).isTrue();
                    assertThat(deliveryEx.getSourceExceptionType())
                            .contains("MailSendException")
                            .contains("ConnectException")
                            .doesNotContain("Connection refused");
                });
    }

    @Test
    @DisplayName("TLS/STARTTLS handshake, certificate, and Angus trust errors map to non-retryable TLS_HANDSHAKE_FAILED")
    void classifiesTlsHandshakeAndTrustFailuresWithoutAutoRetry() {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        SpringMailPasswordResetAdapter adapter = new SpringMailPasswordResetAdapter(mailSender, SENDER);

        doThrow(new MailSendException(Map.of("msg", new MessagingException("TLS failed", new SSLHandshakeException("bad cert")))))
                .when(mailSender).send(any(SimpleMailMessage.class));

        assertThatThrownBy(() -> adapter.sendPasswordResetEmail(RECIPIENT, RESET_LINK))
                .isInstanceOf(PasswordResetEmailDeliveryException.class)
                .satisfies(ex -> {
                    PasswordResetEmailDeliveryException deliveryEx = (PasswordResetEmailDeliveryException) ex;
                    assertThat(deliveryEx.getCategory()).isEqualTo(PasswordResetEmailFailureCategory.TLS_HANDSHAKE_FAILED);
                    assertThat(deliveryEx.getCategory().isProviderWide()).isTrue();
                    assertThat(deliveryEx.getCategory().isSafeToRetryBeforeData()).isFalse();
                    assertThat(deliveryEx.getSourceExceptionType())
                            .contains("MailSendException")
                            .contains("SSLHandshakeException")
                            .doesNotContain("bad cert");
                });

        doThrow(new MailSendException(Map.of("msg", new MessagingException("Could not convert socket to TLS",
                new IOException("Server is not trusted: smtp.resend.com")))))
                .when(mailSender).send(any(SimpleMailMessage.class));

        assertThatThrownBy(() -> adapter.sendPasswordResetEmail(RECIPIENT, RESET_LINK))
                .isInstanceOf(PasswordResetEmailDeliveryException.class)
                .satisfies(ex -> {
                    PasswordResetEmailDeliveryException deliveryEx = (PasswordResetEmailDeliveryException) ex;
                    assertThat(deliveryEx.getCategory()).isEqualTo(PasswordResetEmailFailureCategory.TLS_HANDSHAKE_FAILED);
                    assertThat(deliveryEx.getCategory().isSafeToRetryBeforeData()).isFalse();
                    assertThat(deliveryEx.getMessage()).doesNotContain("smtp.resend.com").doesNotContain(RECIPIENT);
                    assertThat(deliveryEx.getSourceExceptionType())
                            .contains("MailSendException")
                            .contains("IOException")
                            .doesNotContain("smtp.resend.com");
                });

        doThrow(new MailSendException(Map.of("msg", new MessagingException("cert", new CertificateException("untrusted")))))
                .when(mailSender).send(any(SimpleMailMessage.class));

        assertThatThrownBy(() -> adapter.sendPasswordResetEmail(RECIPIENT, RESET_LINK))
                .isInstanceOf(PasswordResetEmailDeliveryException.class)
                .satisfies(ex -> {
                    PasswordResetEmailDeliveryException deliveryEx = (PasswordResetEmailDeliveryException) ex;
                    assertThat(deliveryEx.getCategory()).isEqualTo(PasswordResetEmailFailureCategory.TLS_HANDSHAKE_FAILED);
                    assertThat(deliveryEx.getCategory().isSafeToRetryBeforeData()).isFalse();
                });
    }

    @Test
    @DisplayName("Ambiguous generic IOException (SocketException / EOFException after DATA) maps to non-retryable UNEXPECTED_TRANSPORT_ERROR")
    void classifiesAmbiguousPostDataIoFailureWithoutRetry() {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        SpringMailPasswordResetAdapter adapter = new SpringMailPasswordResetAdapter(mailSender, SENDER);

        for (IOException ambiguousIo : new IOException[]{
                new SocketException("Connection reset while reading post-DATA 250 OK"),
                new EOFException("Unexpected EOF after DATA")
        }) {
            doThrow(new MailSendException(Map.of("msg", new MessagingException("I/O error", ambiguousIo))))
                    .when(mailSender).send(any(SimpleMailMessage.class));

            assertThatThrownBy(() -> adapter.sendPasswordResetEmail(RECIPIENT, RESET_LINK))
                    .isInstanceOf(PasswordResetEmailDeliveryException.class)
                    .satisfies(ex -> {
                        PasswordResetEmailDeliveryException deliveryEx = (PasswordResetEmailDeliveryException) ex;
                        assertThat(deliveryEx.getCategory())
                                .isEqualTo(PasswordResetEmailFailureCategory.UNEXPECTED_TRANSPORT_ERROR);
                        assertThat(deliveryEx.getCategory().isProviderWide()).isTrue();
                        assertThat(deliveryEx.getCategory().isSafeToRetryBeforeData()).isFalse();
                        assertThat(deliveryEx.getSourceExceptionType())
                                .contains("MailSendException")
                                .contains(ambiguousIo.getClass().getSimpleName())
                                .doesNotContain("post-DATA");
                    });
        }
    }

    @Test
    @DisplayName("SendFailedException with invalid recipient addresses maps to RECIPIENT_REJECTED without leaking email")
    void classifiesRecipientRejectionWithoutLeakingRecipientEmail() throws Exception {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        Address[] invalid = new Address[]{new InternetAddress(RECIPIENT)};
        SendFailedException sfe = new SendFailedException(
                "Invalid Addresses; 550 5.1.1 <" + RECIPIENT + "> user unknown",
                null,
                new Address[0],
                new Address[0],
                invalid
        );
        doThrow(new MailSendException(Map.of("msg", sfe))).when(mailSender).send(any(SimpleMailMessage.class));

        SpringMailPasswordResetAdapter adapter = new SpringMailPasswordResetAdapter(mailSender, SENDER);

        assertThatThrownBy(() -> adapter.sendPasswordResetEmail(RECIPIENT, RESET_LINK))
                .isInstanceOf(PasswordResetEmailDeliveryException.class)
                .satisfies(ex -> {
                    PasswordResetEmailDeliveryException deliveryEx = (PasswordResetEmailDeliveryException) ex;
                    assertThat(deliveryEx.getCategory()).isEqualTo(PasswordResetEmailFailureCategory.RECIPIENT_REJECTED);
                    assertThat(deliveryEx.getCategory().isProviderWide()).isFalse();
                    assertThat(deliveryEx.getMessage())
                            .isEqualTo("SMTP server rejected recipient")
                            .doesNotContain(RECIPIENT)
                            .doesNotContain(RAW_TOKEN);
                });
    }

    @Test
    @DisplayName("Generic provider SendFailedException without invalidAddresses maps to UNEXPECTED_TRANSPORT_ERROR and MailPreparationException maps to CONFIGURATION_ERROR")
    void classifiesGenericProviderErrorAndPreparationError() {
        JavaMailSender mailSender = mock(JavaMailSender.class);
        SendFailedException quotaReject = new SendFailedException("421 4.7.0 Temporary rate limit exceeded");
        doThrow(new MailSendException(Map.of("msg", quotaReject))).when(mailSender).send(any(SimpleMailMessage.class));

        SpringMailPasswordResetAdapter adapter = new SpringMailPasswordResetAdapter(mailSender, SENDER);

        assertThatThrownBy(() -> adapter.sendPasswordResetEmail(RECIPIENT, RESET_LINK))
                .isInstanceOf(PasswordResetEmailDeliveryException.class)
                .satisfies(ex -> assertThat(((PasswordResetEmailDeliveryException) ex).getCategory())
                        .isEqualTo(PasswordResetEmailFailureCategory.UNEXPECTED_TRANSPORT_ERROR));

        doThrow(new MailPreparationException("Bad header")).when(mailSender).send(any(SimpleMailMessage.class));

        assertThatThrownBy(() -> adapter.sendPasswordResetEmail(RECIPIENT, RESET_LINK))
                .isInstanceOf(PasswordResetEmailDeliveryException.class)
                .satisfies(ex -> assertThat(((PasswordResetEmailDeliveryException) ex).getCategory())
                        .isEqualTo(PasswordResetEmailFailureCategory.CONFIGURATION_ERROR));
    }

    @Test
    @DisplayName("PasswordResetDispatchTask.toString() strictly redacts recipientEmail and resetLink")
    void dispatchTaskToStringRedactsSensitiveFields() {
        Instant now = Instant.parse("2026-12-21T10:00:00Z");
        PasswordResetDispatchTask task = new PasswordResetDispatchTask(
                UUID.randomUUID(),
                UUID.randomUUID(),
                RECIPIENT,
                RESET_LINK,
                now,
                now.plusSeconds(900)
        );

        assertThat(task.toString())
                .doesNotContain(RECIPIENT)
                .doesNotContain(RAW_TOKEN)
                .doesNotContain("reset-password")
                .contains(task.tokenId().toString())
                .contains(task.userId().toString());
    }
}
