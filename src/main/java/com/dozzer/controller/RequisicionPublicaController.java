package com.dozzer.controller;

import com.dozzer.service.impl.FotoStorageService;
import com.dozzer.service.impl.RequisicionFirmanteService;
import com.dozzer.service.impl.RequisicionFlujoService;
import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;

import java.util.*;

// Sin usuario: pedir con el QR de la sede y validar con el enlace personal.
// Los enlaces viajan en el cuerpo (no en la dirección) para que no queden en registros.
@RestController
@RequestMapping("/api/publico")
public class RequisicionPublicaController {

    @Autowired private RequisicionFlujoService flujo;
    @Autowired private RequisicionFirmanteService firmantes;
    @Autowired private FotoStorageService fotos;

    private static final long HORA = 3_600_000L;
    private final Map<String, Deque<Long>> usos = new HashMap<>();

    // ---------- Código QR ----------

    @GetMapping("/qr/{codigo}")
    public Map<String, Object> qr(@PathVariable String codigo) { return flujo.datosQr(codigo); }

    @PostMapping("/qr/{codigo}")
    public Map<String, Object> pedir(@PathVariable String codigo, @RequestBody Map<String, Object> datos, HttpServletRequest req) {
        flujo.datosQr(codigo);
        // Freno contra abusos; la oficina completa puede salir por la misma dirección de internet
        limitar("ip " + direccion(req), 20);
        limitar("qr " + codigo, 60);
        String llave = null;
        byte[] foto = foto(datos.get("foto"));
        if (foto != null) llave = fotos.guardar("requisiciones/" + UUID.randomUUID(), foto, "image/jpeg");
        try {
            return flujo.crearDesdeQr(codigo, datos, llave);
        } catch (RuntimeException e) {
            if (llave != null) fotos.borrar(llave);
            throw e;
        }
    }

    @PostMapping("/seguimiento")
    public Map<String, Object> seguimiento(@RequestBody Map<String, Object> datos) { return flujo.seguimiento(String.valueOf(datos.get("token"))); }

    // ---------- Enlace de quien valida ----------

    @PostMapping("/firmas/abrir")
    public Map<String, Object> abrir(@RequestBody Map<String, Object> datos) {
        Map<String, Object> f = firmantes.porEnlace(datos.get("token"));
        boolean listo = RequisicionFirmanteService.registrado(f);
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("nombre", f.get("nombre"));
        r.put("cargo", f.get("cargo"));
        r.put("registrado", listo);
        r.put("bloqueado", RequisicionFirmanteService.bloqueado(f));
        r.put("huellas", firmantes.credenciales(RequisicionFirmanteService.id(f)).size());
        r.put("actual", f.get("id_documento"));
        // Nada de las requisiciones se muestra hasta que la persona se registra con su código
        r.put("pendientes", listo ? flujo.pendientesDe(RequisicionFirmanteService.id(f)) : List.of());
        return r;
    }

    @PostMapping("/firmas/activar")
    public Map<String, Object> activar(@RequestBody Map<String, Object> d) {
        firmantes.activar(firmantes.porEnlace(d.get("token")), d.get("codigo"), d.get("firma"), d.get("pin"));
        return Map.of("ok", true);
    }

    // Registrar la huella siempre pide el PIN: tener el enlace no basta
    @PostMapping("/firmas/huella/reto")
    public Map<String, Object> retoHuella(@RequestBody Map<String, Object> d) {
        Map<String, Object> f = firmantes.porEnlace(d.get("token"));
        firmantes.verificarPin(f, d.get("pin"));
        Map<String, Object> r = new LinkedHashMap<>(firmantes.crearReto(f, Map.of("tipo", "huella")));
        r.put("id", RequisicionFirmanteService.id(f));
        r.put("nombre", f.get("nombre"));
        return r;
    }

    @PostMapping("/firmas/huella")
    public Map<String, Object> huella(@RequestBody Map<String, Object> d) {
        firmantes.registrarHuella(firmantes.porEnlace(d.get("token")), d);
        return Map.of("ok", true);
    }

    // La decisión queda guardada junto al reto: la huella confirma exactamente eso
    @PostMapping("/firmas/decidir/reto")
    public Map<String, Object> retoDecidir(@RequestBody Map<String, Object> d) {
        Map<String, Object> f = firmantes.porEnlace(d.get("token"));
        List<Map<String, Object>> items = items(d.get("items")).stream().map(x -> Map.<String, Object>of("id", x[0], "version", x[1])).toList();
        String motivo = d.get("motivo") == null ? "" : String.valueOf(d.get("motivo"));
        if (motivo.length() > 1000) motivo = motivo.substring(0, 1000);
        return firmantes.crearReto(f, Map.of("tipo", "decidir", "aprobar", Boolean.TRUE.equals(d.get("aprobar")), "motivo", motivo, "items", items));
    }

    @PostMapping("/firmas/decidir")
    public Map<String, Object> decidir(@RequestBody Map<String, Object> d) {
        Map<String, Object> f = firmantes.porEnlace(d.get("token"));
        Long id = RequisicionFirmanteService.id(f);
        if (d.get("idReto") != null) {
            JsonNode a = firmantes.verificarHuella(f, d);
            List<long[]> items = new ArrayList<>();
            a.path("items").forEach(x -> items.add(new long[]{x.path("id").asLong(), x.path("version").asLong()}));
            return flujo.decidir(id, items, a.path("aprobar").asBoolean(), a.path("motivo").asText(), "huella");
        }
        List<long[]> items = items(d.get("items"));
        firmantes.verificarPin(f, d.get("pin"));
        return flujo.decidir(id, items, Boolean.TRUE.equals(d.get("aprobar")), d.get("motivo") == null ? "" : String.valueOf(d.get("motivo")), "PIN");
    }

    // ---------- Utilidades ----------

    private static List<long[]> items(Object v) {
        Map<Long, long[]> r = new LinkedHashMap<>();
        if (v instanceof List<?> l) for (Object o : l) {
            if (!(o instanceof Map<?, ?> m) || !(m.get("id") instanceof Number i) || !(m.get("version") instanceof Number n))
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Vuelve a abrir el enlace");
            r.put(i.longValue(), new long[]{i.longValue(), n.longValue()});
            if (r.size() > 50) break;
        }
        if (r.isEmpty()) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Elige al menos una requisición");
        return new ArrayList<>(r.values());
    }

    // El celular la manda ya reducida, en JPG
    private static byte[] foto(Object v) {
        String s = v == null ? "" : String.valueOf(v);
        if (s.isBlank()) return null;
        try {
            if (!s.startsWith("data:image/jpeg;base64,") || s.length() > 1_000_000) throw new IllegalArgumentException();
            byte[] b = Base64.getDecoder().decode(s.substring(23));
            if (b.length < 4 || (b[0] & 0xff) != 0xff || (b[1] & 0xff) != 0xd8) throw new IllegalArgumentException();
            return b;
        } catch (IllegalArgumentException e) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "La foto no es válida; toma otra");
        }
    }

    private static String direccion(HttpServletRequest req) {
        String x = req.getHeader("X-Forwarded-For");
        return x == null || x.isBlank() ? req.getRemoteAddr() : x.split(",")[0].trim();
    }

    private synchronized void limitar(String clave, int maximo) {
        long ahora = System.currentTimeMillis();
        if (usos.size() > 2000) usos.values().removeIf(q -> q.isEmpty() || q.peekLast() < ahora - HORA);
        Deque<Long> q = usos.computeIfAbsent(clave, k -> new ArrayDeque<>());
        while (!q.isEmpty() && q.peekFirst() < ahora - HORA) q.pollFirst();
        if (q.size() >= maximo) throw new ResponseStatusException(HttpStatus.TOO_MANY_REQUESTS, "Se hicieron muchas solicitudes seguidas. Inténtalo más tarde.");
        q.addLast(ahora);
    }
}
