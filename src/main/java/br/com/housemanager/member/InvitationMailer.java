package br.com.housemanager.member;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.mail.MailException;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.util.UriComponentsBuilder;

@Component
class InvitationMailer {
    private static final String SUBJECT = "Convite do House Manager";
    private RestClient brevo;
    private final JavaMailSenderImpl sender = new JavaMailSenderImpl();
    private final String from;
    private final String publicUrl;

    InvitationMailer(@Value("${app.invitation.smtp-host:}") String host,
            @Value("${app.invitation.smtp-port:587}") int port,
            @Value("${app.invitation.smtp-user:}") String user,
            @Value("${app.invitation.smtp-password:}") String password,
            @Value("${app.invitation.smtp-starttls:true}") boolean startTls,
            @Value("${app.invitation.mail-from:}") String from,
            @Value("${app.invitation.public-url:http://127.0.0.1:8081/}") String publicUrl) {
        this.from = from;
        this.publicUrl = publicUrl;
        sender.setHost(host);
        sender.setPort(port);
        sender.setUsername(user);
        sender.setPassword(password);
        var settings = sender.getJavaMailProperties();
        settings.setProperty("mail.smtp.auth", Boolean.toString(!user.isBlank()));
        settings.setProperty("mail.smtp.starttls.enable", Boolean.toString(startTls));
        settings.setProperty("mail.smtp.starttls.required", Boolean.toString(startTls));
        settings.setProperty("mail.smtp.ssl.checkserveridentity", Boolean.toString(startTls));
        settings.setProperty("mail.smtp.connectiontimeout", "4000");
        settings.setProperty("mail.smtp.timeout", "4000");
        settings.setProperty("mail.smtp.writetimeout", "4000");
    }

    @Value("${APP_INVITATION_BREVO_API_KEY:}")
    void configureBrevo(String apiKey) {
        if (apiKey.isBlank()) {
            return;
        }
        var requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(4000);
        requestFactory.setReadTimeout(4000);
        brevo = RestClient.builder()
                .baseUrl("https://api.brevo.com")
                .requestFactory(requestFactory)
                .defaultHeader("api-key", apiKey)
                .build();
    }

    void send(String recipient, String houseName, UUID id) {
        if (from.isBlank() || (brevo == null && sender.getHost().isBlank())) {
            throw InvitationProblem.delivery();
        }
        String link = UriComponentsBuilder.fromUriString(publicUrl).queryParam("invite", id).build().toUriString();
        String text = "Você recebeu um convite para participar de " + houseName
                + ". Use a conta Google deste e-mail para responder em até sete dias.\n\n" + link;
        try {
            if (brevo != null) {
                sendWithBrevo(recipient, text);
            } else {
                var message = new SimpleMailMessage();
                message.setFrom(from);
                message.setTo(recipient);
                message.setSubject(SUBJECT);
                message.setText(text);
                sender.send(message);
            }
        } catch (MailException | RestClientException failure) {
            throw InvitationProblem.delivery();
        }
    }

    private void sendWithBrevo(String recipient, String text) {
        var response = brevo.post()
                .uri("/v3/smtp/email")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("sender", Map.of("email", from), "to", List.of(Map.of("email", recipient)),
                        "subject", SUBJECT, "textContent", text))
                .retrieve()
                .toBodilessEntity();
        if (!response.getStatusCode().is2xxSuccessful()) {
            throw InvitationProblem.delivery();
        }
    }
}
