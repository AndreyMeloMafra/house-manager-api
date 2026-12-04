package br.com.housemanager.member;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.mail.SimpleMailMessage;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.stereotype.Component;
import org.springframework.web.util.UriComponentsBuilder;

@Component
class InvitationMailer {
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

    void send(String recipient, String houseName, java.util.UUID id) {
        if (sender.getHost().isBlank() || from.isBlank()) {
            throw InvitationProblem.delivery();
        }
        String link = UriComponentsBuilder.fromUriString(publicUrl).queryParam("invite", id).build().toUriString();
        var message = new SimpleMailMessage();
        message.setFrom(from);
        message.setTo(recipient);
        message.setSubject("Convite do House Manager");
        message.setText("Você recebeu um convite para participar de " + houseName
                + ". Use a conta Google deste e-mail para responder em até sete dias.\n\n" + link);
        try {
            sender.send(message);
        } catch (org.springframework.mail.MailException failure) {
            throw InvitationProblem.delivery();
        }
    }
}
