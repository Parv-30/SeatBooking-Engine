package dev.seatflow.notification;

import static org.assertj.core.api.Assertions.assertThat;

import jakarta.mail.internet.InternetAddress;
import java.util.Map;
import org.eclipse.angus.mail.smtp.SMTPAddressFailedException;
import org.junit.jupiter.api.Test;
import org.springframework.mail.MailSendException;

class SendWorkerTest {

    private static MailSendException refusal(int code, String answer) throws Exception {
        return new MailSendException(Map.of("mail",
                new SMTPAddressFailedException(new InternetAddress("a@b.com"), "RCPT TO", code, answer)));
    }

    @Test
    void aConfirmationOfACancelledShowIsNotWanted() {
        assertThat(SendWorker.wanted(NotificationKind.CONFIRMED, "CONFIRMED", false)).isTrue();
        assertThat(SendWorker.wanted(NotificationKind.CONFIRMED, "CONFIRMED", true)).isFalse();
        assertThat(SendWorker.wanted(NotificationKind.CANCELLED, "CANCELLED", true)).isTrue();
        assertThat(SendWorker.wanted(NotificationKind.REFUND_SETTLED, "CANCELLED", true)).isTrue();
    }

    @Test
    void onlyARefusalOfTheMailboxGivesAMailUp() throws Exception {
        assertThat(SendWorker.recipientRefused(refusal(550, "550 5.1.1 no such user"))).isTrue();
        // Gmail's quota and policy answers are about the sender: the mail waits
        assertThat(SendWorker.recipientRefused(refusal(550, "550-5.4.5 Daily user sending limit exceeded"))).isFalse();
        assertThat(SendWorker.recipientRefused(refusal(550, "550-5.7.1 unsolicited mail"))).isFalse();
    }
}
