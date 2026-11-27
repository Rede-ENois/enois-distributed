package internal.data_access;

import jakarta.mail.Message;
import jakarta.mail.MessagingException;
import jakarta.mail.Session;
import jakarta.mail.internet.InternetAddress;
import jakarta.mail.internet.MimeMessage;
import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.SecureRandom;
import java.util.Locale;
import java.util.Properties;
import java.util.concurrent.Semaphore;

/** SMTP transport for the native data owner. Callers decide when delivery is required. */
public final class EnoisSmtp {
    private static final SecureRandom RANDOM = new SecureRandom();
    private final String host;
    private final int port;
    private final String username;
    private final String password;
    private final Session session;
    private final Semaphore inFlight = new Semaphore(4);

    public EnoisSmtp(String host, int port, String username, String passwordFile) {
        this.host = host;
        this.port = port;
        this.username = username;
        if (host.isEmpty() && username.isEmpty() && passwordFile.isEmpty()) {
            password = "";
            session = null;
            return;
        }
        if (!host.matches("[A-Za-z0-9][A-Za-z0-9.-]*") || username.isBlank() || passwordFile.isEmpty()) {
            throw new IllegalArgumentException("DATA_INPUT: configure the SMTP host, username and private password file together");
        }
        password = readPassword(passwordFile);
        var properties = new Properties();
        properties.setProperty("mail.smtp.auth", "true");
        properties.setProperty("mail.smtp.starttls.enable", "true");
        properties.setProperty("mail.smtp.starttls.required", "true");
        properties.setProperty("mail.smtp.ssl.checkserveridentity", "true");
        properties.setProperty("mail.smtp.connectiontimeout", "2000");
        properties.setProperty("mail.smtp.timeout", "2000");
        properties.setProperty("mail.smtp.writetimeout", "2000");
        session = Session.getInstance(properties);
    }

    public static String generateCode() {
        return String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
    }

    public boolean sendSecondFactor(String recipient, String code) {
        return send(recipient, "Código de acesso ao Énóis", "Seu código de acesso ao Énóis é " + code
                + ". Ele é válido por 10 minutos. Se você não solicitou o código, ignore esta mensagem.");
    }

    public boolean configured() { return session != null; }

    public boolean sendVerification(String recipient, String origin, String token) {
        return send(recipient, "Confirme seu e-mail no Énóis", "Confirme seu e-mail no Énóis pelo link: "
                + origin + "/auth/verify?token=" + token + "\n\n"
                + "Ele é válido por 24 horas. Se você não solicitou o link, ignore esta mensagem.");
    }

    public boolean sendSignupNotice(String recipient, String origin) {
        return send(recipient, "Tentativa de cadastro no Énóis", "Alguém tentou criar uma conta no Énóis usando "
                + "seu e-mail. Você já tem uma conta. Se foi você, entre na sua conta em " + origin
                + ". Se não foi você, ignore esta mensagem.");
    }

    public static String frontendOrigin(String value) {
        if (value.isEmpty()) return "";
        var uri = URI.create(value);
        if (!"https".equalsIgnoreCase(uri.getScheme()) || uri.getHost() == null || uri.getRawUserInfo() != null
                || uri.getRawQuery() != null || uri.getRawFragment() != null
                || !(uri.getRawPath().isEmpty() || uri.getRawPath().equals("/"))) {
            throw new IllegalArgumentException("DATA_INPUT: DATA_ENOIS_FRONTEND_ORIGIN requires an HTTPS origin");
        }
        return value.replaceFirst("/$", "");
    }

    private boolean send(String recipient, String subject, String body) {
        if (session == null || !inFlight.tryAcquire()) return false;
        try {
            var from = new InternetAddress(username, true);
            var to = new InternetAddress(recipient, true);
            from.validate();
            to.validate();
            var message = new MimeMessage(session);
            message.setFrom(from);
            message.setRecipient(Message.RecipientType.TO, to);
            message.setSubject(subject, "UTF-8");
            message.setText(body, "UTF-8");
            message.saveChanges();
            var transport = session.getTransport("smtp");
            try {
                transport.connect(host, port, username, password);
                transport.sendMessage(message, message.getAllRecipients());
                return true;
            } finally {
                try { transport.close(); } catch (MessagingException ignored) { }
            }
        } catch (MessagingException failure) {
            return false;
        } finally {
            inFlight.release();
        }
    }

    private static String readPassword(String file) {
        var path = Path.of(file);
        try {
            if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || !Files.getPosixFilePermissions(path,
                    LinkOption.NOFOLLOW_LINKS).equals(PosixFilePermissions.fromString("rw-------"))) throw new IOException();
            try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                byte[] bytes = input.readNBytes(4097);
                var password = new String(bytes, StandardCharsets.UTF_8).replaceFirst("\\r?\\n$", "");
                if (bytes.length > 4096 || password.isEmpty() || password.chars().anyMatch(Character::isISOControl)) {
                    throw new IOException();
                }
                return password;
            }
        } catch (IOException failure) {
            throw new IllegalArgumentException("DATA_INPUT: SMTP requires a private password file");
        }
    }
}
