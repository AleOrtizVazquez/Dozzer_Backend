package com.dozzer.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.util.HtmlUtils;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

// Correos automáticos por la API web de Brevo (Render no deja salir correo SMTP en el plan gratis).
// Sin BREVO_API_KEY y CORREO_REMITENTE no se envía nada: los enlaces se copian desde la requisición.
@Service
public class CorreoService {

    private static final Logger log = LoggerFactory.getLogger(CorreoService.class);

    @Value("${app.correo.api-key:}") private String llave;
    @Value("${app.correo.remitente:}") private String remitente;
    @Value("${app.correo.url:https://api.brevo.com/v3/smtp/email}") private String url;

    private final ObjectMapper json = new ObjectMapper();
    private final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
    private final ExecutorService envios = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "correo-envio");
        t.setDaemon(true);
        return t;
    });

    public boolean activo() { return !llave.isBlank() && !remitente.isBlank(); }

    // Se envía solo si la transacción termina bien, en segundo plano
    public boolean enviarDespues(String para, String asunto, String texto, String boton, String enlace) {
        if (!activo() || para == null || para.isBlank()) return false;
        Runnable tarea = () -> envios.submit(() -> enviar(para, asunto, texto, boton, enlace));
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override public void afterCommit() { tarea.run(); }
            });
        } else tarea.run();
        return true;
    }

    private void enviar(String para, String asunto, String texto, String boton, String enlace) {
        try {
            String html = "<div style=\"font-family:Arial,sans-serif;max-width:520px;margin:auto;color:#14243a\"><h2>DOZZER</h2><p style=\"font-size:16px;line-height:1.5\">"
                    + HtmlUtils.htmlEscape(texto).replace("\n", "<br>") + "</p>"
                    + (enlace == null ? "" : "<p><a href=\"" + HtmlUtils.htmlEscape(enlace) + "\" style=\"display:inline-block;background:#244c78;color:#fff;padding:14px 24px;border-radius:10px;text-decoration:none;font-weight:bold\">"
                    + HtmlUtils.htmlEscape(boton) + "</a></p>") + "</div>";
            byte[] cuerpo = json.writeValueAsBytes(Map.of(
                    "sender", Map.of("name", "DOZZER", "email", remitente.trim()),
                    "to", List.of(Map.of("email", para.trim())),
                    "subject", asunto, "htmlContent", html));
            HttpResponse<String> r = http.send(HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(20))
                    .header("api-key", llave.trim()).header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofByteArray(cuerpo)).build(), HttpResponse.BodyHandlers.ofString());
            if (r.statusCode() >= 300) log.warn("Correo no aceptado (HTTP {})", r.statusCode());
        } catch (Exception e) {
            log.warn("No se pudo enviar un correo: {}", e.getMessage());
        }
    }
}
