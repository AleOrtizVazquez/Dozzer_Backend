package com.dozzer.service.impl;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.web.server.ResponseStatusException;

import java.net.URI;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.security.spec.X509EncodedKeySpec;
import java.util.*;

// Identidad de quien firma sin usuario (jefes y dirección): enlace personal, código de activación, PIN y huella (WebAuthn).
// El enlace solo abre; lo que firma es el PIN o la huella.
// IMPORTANTE: estos métodos no llevan @Transactional; el conteo de intentos debe quedar guardado aunque después se responda con error.
@Service
public class RequisicionFirmanteService {

    private static final SecureRandom AZAR = new SecureRandom();
    private static final int MAX_INTENTOS = 5;
    private static final String LETRAS = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    @Autowired private JdbcTemplate jdbc;
    @Autowired private PasswordEncoder encoder;
    @Value("${app.cors.allowed-origin}") private String origenes;
    private final ObjectMapper json = new ObjectMapper();

    // ---------- Enlaces ----------

    public static String aleatorio(int bytes) {
        byte[] b = new byte[bytes];
        AZAR.nextBytes(b);
        return PushService.codificar(b);
    }

    public static String hash(String t) {
        return HexFormat.of().formatHex(sha256((t == null ? "" : t).getBytes(StandardCharsets.UTF_8)));
    }

    private static byte[] sha256(byte[] b) {
        try { return MessageDigest.getInstance("SHA-256").digest(b); }
        catch (NoSuchAlgorithmException e) { throw new IllegalStateException(e); }
    }

    // El enlace completo solo existe al crearlo: en la base queda su hash
    public String crearEnlace(Long idFirmante, Long idDocumento) {
        String token = aleatorio(32);
        jdbc.update("delete from requisicion_enlaces where vence < now()");
        jdbc.update("insert into requisicion_enlaces (token_hash, id_firmante, id_documento, vence) values (?, ?, ?, now() + interval '7 days')",
                hash(token), idFirmante, idDocumento);
        return token;
    }

    public Map<String, Object> porEnlace(Object token) {
        List<Map<String, Object>> r = jdbc.queryForList("select f.*, e.id_documento from requisicion_enlaces e join requisicion_firmantes f on f.id_firmante = e.id_firmante "
                + "where e.token_hash = ? and e.vence > now() and f.activo", hash(token == null ? "" : String.valueOf(token)));
        if (r.isEmpty()) throw error(HttpStatus.NOT_FOUND, "Este enlace ya venció o no es válido. Pide uno nuevo.");
        return r.get(0);
    }

    public static Long id(Map<String, Object> f) { return ((Number) f.get("id_firmante")).longValue(); }

    public static boolean registrado(Map<String, Object> f) { return f.get("pin_hash") != null && f.get("firma") != null; }

    public static boolean bloqueado(Map<String, Object> f) { return ((Number) f.get("pin_intentos")).intValue() >= MAX_INTENTOS; }

    public List<String> credenciales(Long idFirmante) {
        return jdbc.queryForList("select id_credencial from requisicion_llaves where id_firmante = ?", String.class, idFirmante);
    }

    // ---------- Activación ----------

    // Código nuevo: borra firma, PIN, huellas y enlaces anteriores (también sirve para desbloquear o cambiar de celular)
    public String nuevoCodigo(Long idFirmante) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 8; i++) sb.append(LETRAS.charAt(AZAR.nextInt(LETRAS.length())));
        String codigo = sb.toString();
        int n = jdbc.update("update requisicion_firmantes set codigo_hash = ?, codigo_vence = now() + interval '7 days', codigo_intentos = 0, "
                + "pin_hash = null, pin_intentos = 0, firma = null, fecha_registro = null where id_firmante = ? and activo", encoder.encode(codigo), idFirmante);
        if (n == 0) throw error(HttpStatus.NOT_FOUND, "Firmante no encontrado");
        jdbc.update("delete from requisicion_llaves where id_firmante = ?", idFirmante);
        jdbc.update("delete from requisicion_retos where id_firmante = ?", idFirmante);
        jdbc.update("delete from requisicion_enlaces where id_firmante = ?", idFirmante);
        return codigo;
    }

    public void activar(Map<String, Object> f, Object codigo, Object firma, Object pin) {
        if (registrado(f)) throw error(HttpStatus.CONFLICT, "Tu firma ya está registrada");
        String img = RequisicionService.firmaValida(firma);
        if (img == null) throw error(HttpStatus.BAD_REQUEST, "Agrega tu firma");
        String p = pinNuevo(pin);
        Long id = id(f);
        // El intento se cuenta ANTES de comparar: así no se puede adivinar con muchas peticiones a la vez
        int n = jdbc.update("update requisicion_firmantes set codigo_intentos = codigo_intentos + 1 where id_firmante = ? and codigo_hash is not null "
                + "and codigo_vence > now() and codigo_intentos < ?", id, MAX_INTENTOS);
        if (n == 0) throw error(HttpStatus.FORBIDDEN, "El código venció o se agotaron los intentos. Pide uno nuevo al administrador.");
        String hash = jdbc.queryForObject("select codigo_hash from requisicion_firmantes where id_firmante = ?", String.class, id);
        String c = codigo == null ? "" : String.valueOf(codigo).replaceAll("[\\s-]", "").toUpperCase(Locale.ROOT);
        if (hash == null || c.length() > 20 || !encoder.matches(c, hash)) throw error(HttpStatus.FORBIDDEN, "El código de activación no es correcto");
        int ok = jdbc.update("update requisicion_firmantes set firma = ?, pin_hash = ?, pin_intentos = 0, codigo_hash = null, codigo_vence = null, "
                + "fecha_registro = now() where id_firmante = ? and codigo_hash = ?", img, encoder.encode(p), id, hash);
        if (ok == 0) throw error(HttpStatus.CONFLICT, "El código ya se usó");
    }

    private static String pinNuevo(Object v) {
        String p = v == null ? "" : String.valueOf(v);
        if (!p.matches("[0-9]{6}")) throw error(HttpStatus.BAD_REQUEST, "El PIN debe tener 6 números");
        if (p.chars().distinct().count() < 3 || "0123456789".contains(p) || "9876543210".contains(p))
            throw error(HttpStatus.BAD_REQUEST, "Ese PIN es muy fácil de adivinar; elige otro");
        return p;
    }

    // ---------- PIN ----------

    public void verificarPin(Map<String, Object> f, Object pin) {
        if (!registrado(f)) throw error(HttpStatus.CONFLICT, "Primero registra tu firma");
        Long id = id(f);
        int n = jdbc.update("update requisicion_firmantes set pin_intentos = pin_intentos + 1 where id_firmante = ? and pin_intentos < ?", id, MAX_INTENTOS);
        if (n == 0) throw error(HttpStatus.LOCKED, "PIN bloqueado por varios intentos. Pide un código nuevo al administrador.");
        String p = pin == null ? "" : String.valueOf(pin);
        if (!p.matches("[0-9]{6}") || !encoder.matches(p, (String) f.get("pin_hash"))) {
            Integer van = jdbc.queryForObject("select pin_intentos from requisicion_firmantes where id_firmante = ?", Integer.class, id);
            int quedan = Math.max(0, MAX_INTENTOS - (van == null ? MAX_INTENTOS : van));
            throw error(HttpStatus.FORBIDDEN, quedan == 0 ? "PIN incorrecto. Quedó bloqueado: pide un código nuevo al administrador."
                    : "PIN incorrecto. Te quedan " + quedan + (quedan == 1 ? " intento" : " intentos"));
        }
        jdbc.update("update requisicion_firmantes set pin_intentos = 0 where id_firmante = ?", id);
    }

    // ---------- Huella o rostro (WebAuthn) ----------

    // "accion" queda ligada al reto: la huella solo sirve para lo que la persona vio en pantalla
    public Map<String, Object> crearReto(Map<String, Object> f, Map<String, Object> accion) {
        try {
            String idReto = aleatorio(16), reto = aleatorio(32);
            jdbc.update("delete from requisicion_retos where vence < now()");
            jdbc.update("insert into requisicion_retos (id_reto, id_firmante, reto, accion, vence) values (?, ?, ?, ?, now() + interval '5 minutes')",
                    idReto, id(f), reto, json.writeValueAsString(accion));
            return Map.of("idReto", idReto, "reto", reto, "credenciales", credenciales(id(f)));
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    // Cada reto se usa una sola vez
    private JsonNode[] tomarReto(Map<String, Object> f, Object idReto) {
        List<Map<String, Object>> r = jdbc.queryForList("delete from requisicion_retos where id_reto = ? and id_firmante = ? and vence > now() returning reto, accion",
                String.valueOf(idReto), id(f));
        if (r.isEmpty()) throw error(HttpStatus.CONFLICT, "La confirmación tardó demasiado; inténtalo otra vez");
        try {
            return new JsonNode[]{json.getNodeFactory().textNode((String) r.get(0).get("reto")), json.readTree((String) r.get(0).get("accion"))};
        } catch (JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    public void registrarHuella(Map<String, Object> f, Map<String, Object> d) {
        JsonNode[] reto = tomarReto(f, d.get("idReto"));
        String credencial;
        byte[] llave, auth;
        int alg;
        try {
            if (!"huella".equals(reto[1].path("tipo").asText())) throw new GeneralSecurityException("reto de otro tipo");
            auth = PushService.decodificar(String.valueOf(d.get("authData")));
            revisar(PushService.decodificar(String.valueOf(d.get("clientData"))), auth, "webauthn.create", reto[0].asText());
            // La credencial debe venir dentro de los datos del autenticador
            if ((auth[32] & 0x40) == 0 || auth.length < 55) throw new GeneralSecurityException("sin credencial");
            int largo = ((auth[53] & 0xff) << 8) | (auth[54] & 0xff);
            if (largo < 1 || largo > 500 || auth.length < 55 + largo) throw new GeneralSecurityException("credencial incompleta");
            credencial = PushService.codificar(Arrays.copyOfRange(auth, 55, 55 + largo));
            if (!credencial.equals(String.valueOf(d.get("credencial")))) throw new GeneralSecurityException("credencial distinta");
            alg = Integer.parseInt(String.valueOf(d.get("algoritmo")));
            llave = PushService.decodificar(String.valueOf(d.get("llave")));
            if (llave.length > 2000) throw new GeneralSecurityException("llave muy grande");
            leerLlave(llave, alg);
        } catch (Exception e) {
            throw error(HttpStatus.BAD_REQUEST, "No se pudo registrar la huella en este dispositivo");
        }
        if (credenciales(id(f)).size() >= 5) throw error(HttpStatus.CONFLICT, "Ya tienes 5 dispositivos registrados");
        jdbc.update("insert into requisicion_llaves (id_credencial, id_firmante, llave_publica, algoritmo, contador, fecha) values (?, ?, ?, ?, ?, now())",
                credencial, id(f), PushService.codificar(llave), alg, contador(auth));
    }

    // Comprueba la huella y devuelve la acción que se firmó
    public JsonNode verificarHuella(Map<String, Object> f, Map<String, Object> d) {
        if (!registrado(f)) throw error(HttpStatus.CONFLICT, "Primero registra tu firma");
        JsonNode[] reto = tomarReto(f, d.get("idReto"));
        try {
            if (!"decidir".equals(reto[1].path("tipo").asText())) throw new GeneralSecurityException("reto de otro tipo");
            String credencial = String.valueOf(d.get("credencial"));
            List<Map<String, Object>> ll = jdbc.queryForList("select llave_publica, algoritmo, contador from requisicion_llaves where id_credencial = ? and id_firmante = ?",
                    credencial, id(f));
            if (ll.isEmpty()) throw new GeneralSecurityException("credencial desconocida");
            byte[] cliente = PushService.decodificar(String.valueOf(d.get("clientData")));
            byte[] auth = PushService.decodificar(String.valueOf(d.get("authData")));
            revisar(cliente, auth, "webauthn.get", reto[0].asText());
            int alg = ((Number) ll.get(0).get("algoritmo")).intValue();
            Signature s = Signature.getInstance(alg == -7 ? "SHA256withECDSA" : "SHA256withRSA");
            s.initVerify(leerLlave(PushService.decodificar((String) ll.get(0).get("llave_publica")), alg));
            s.update(auth);
            s.update(sha256(cliente));
            if (!s.verify(PushService.decodificar(String.valueOf(d.get("firma"))))) throw new GeneralSecurityException("firma inválida");
            long antes = ((Number) ll.get(0).get("contador")).longValue(), ahora = contador(auth);
            if ((antes != 0 || ahora != 0) && ahora <= antes) throw new GeneralSecurityException("contador repetido");
            jdbc.update("update requisicion_llaves set contador = ? where id_credencial = ?", ahora, credencial);
            return reto[1];
        } catch (Exception e) {
            throw error(HttpStatus.FORBIDDEN, "No se pudo comprobar la huella. Usa tu PIN.");
        }
    }

    private void revisar(byte[] cliente, byte[] auth, String tipo, String reto) throws Exception {
        JsonNode c = json.readTree(cliente);
        String origen = c.path("origin").asText();
        if (!tipo.equals(c.path("type").asText()) || !reto.equals(c.path("challenge").asText())) throw new GeneralSecurityException("reto distinto");
        if (Arrays.stream(origenes.split(",")).map(String::trim).noneMatch(origen::equals)) throw new GeneralSecurityException("origen no permitido");
        if (auth.length < 37) throw new GeneralSecurityException("datos incompletos");
        byte[] sitio = sha256(URI.create(origen).getHost().getBytes(StandardCharsets.UTF_8));
        if (!MessageDigest.isEqual(sitio, Arrays.copyOf(auth, 32))) throw new GeneralSecurityException("otro sitio");
        // 0x01 = la persona estaba presente, 0x04 = se verificó su huella, rostro o bloqueo
        if ((auth[32] & 0x05) != 0x05) throw new GeneralSecurityException("sin verificación de la persona");
    }

    private static long contador(byte[] auth) { return ByteBuffer.wrap(auth, 33, 4).getInt() & 0xffffffffL; }

    private static PublicKey leerLlave(byte[] spki, int alg) throws GeneralSecurityException {
        if (alg != -7 && alg != -257) throw new GeneralSecurityException("algoritmo no admitido");
        return KeyFactory.getInstance(alg == -7 ? "EC" : "RSA").generatePublic(new X509EncodedKeySpec(spki));
    }

    private static ResponseStatusException error(HttpStatus s, String m) { return new ResponseStatusException(s, m); }
}
